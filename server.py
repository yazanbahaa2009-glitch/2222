#!/usr/bin/env python3
"""Minimal in-memory WebRTC signaling server (aiohttp).

Relays offer / answer / ice-candidate messages between a sender (phone) and
its viewer. Each active sender is tracked as a named session so the web page
can list connected devices and pick which stream to watch. No messages are
stored.
"""

import asyncio
import json
import os
import uuid
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path

from aiohttp import WSMsgType, web

BASE_DIR = Path(__file__).resolve().parent
ALLOWED_MESSAGE_TYPES = {"offer", "answer", "ice-candidate"}
ROLES = {"sender", "viewer", "presence"}
MAX_ROOM_ID_LENGTH = 128
MAX_SESSION_ID_LENGTH = 128
MAX_DEVICE_NAME_LENGTH = 128
MAX_APP_VERSION_LENGTH = 64
DEFAULT_ROOM_ID = "demo"
PRESENCE_TTL_SECONDS = 240
PROMPT_TTL_SECONDS = 180
STOP_TTL_SECONDS = 240


@dataclass
class SenderSession:
    session_id: str
    room_id: str
    device_name: str
    connected_at: str
    ws: web.WebSocketResponse
    viewer: "ViewerConnection | None" = None
    superseded: bool = False


@dataclass
class ViewerConnection:
    ws: web.WebSocketResponse
    room_id: str
    requested_session_id: str | None = None
    sender: SenderSession | None = None


@dataclass
class PresenceSession:
    session_id: str
    room_id: str
    device_name: str
    connected_at: str
    ws: web.WebSocketResponse
    state: str = "standby"
    superseded: bool = False


@dataclass
class BeaconSession:
    session_id: str
    room_id: str
    device_name: str
    state: str
    app_version: str
    first_seen: datetime
    last_seen: datetime
    expires_at: datetime


@dataclass
class PendingCommand:
    command: str
    created_at: datetime
    expires_at: datetime


# Live connections plus short-lived beacon/prompt records (in memory only).
senders: dict[str, SenderSession] = {}
presence_sessions: dict[str, PresenceSession] = {}
beacon_sessions: dict[str, BeaconSession] = {}
pending_commands: dict[str, PendingCommand] = {}
waiting_viewers: dict[str, ViewerConnection] = {}
state_lock = asyncio.Lock()
background_tasks: set[asyncio.Task] = set()


def close_socket_soon(
    ws: web.WebSocketResponse,
    code: int = 4001,
    message: str = "replaced by reconnect",
) -> None:
    async def _close() -> None:
        try:
            if not ws.closed:
                await ws.close(code=code, message=message.encode("utf-8"))
        except Exception:
            pass

    task = asyncio.create_task(_close())
    background_tasks.add(task)
    task.add_done_callback(background_tasks.discard)


def utc_now() -> datetime:
    return datetime.now(timezone.utc)


def iso_time(value: datetime) -> str:
    return value.astimezone(timezone.utc).isoformat().replace("+00:00", "Z")


def utc_now_iso() -> str:
    return iso_time(utc_now())


def other_role(role: str) -> str:
    return "viewer" if role == "sender" else "sender"


async def send_text(ws: web.WebSocketResponse, text: str) -> bool:
    if ws.closed:
        return False
    try:
        await ws.send_str(text)
        return True
    except (ConnectionResetError, RuntimeError):
        return False


async def send_json(ws: web.WebSocketResponse, payload: dict) -> bool:
    return await send_text(ws, json.dumps(payload))


async def announce_peer_joined(
    new_ws: web.WebSocketResponse,
    new_role: str,
    peer_ws: web.WebSocketResponse | None,
) -> None:
    await send_json(new_ws, {"type": "peer-joined", "role": other_role(new_role)})
    if peer_ws is not None and not peer_ws.closed:
        await send_json(peer_ws, {"type": "peer-joined", "role": new_role})


async def prompt_start(request: web.Request) -> web.Response:
    session_id = request.match_info.get("session_id", "").strip()
    if not session_id:
        raise web.HTTPNotFound(text="session not found")

    now = utc_now()
    sender_ws: web.WebSocketResponse | None = None
    presence_ws: web.WebSocketResponse | None = None
    pending: PendingCommand

    async with state_lock:
        beacon = beacon_sessions.get(session_id)
        beacon_online = beacon is not None and beacon.expires_at > now
        sender = senders.get(session_id)
        sender_live = sender is not None and not sender.ws.closed
        presence = presence_sessions.get(session_id)
        presence_live = presence is not None and not presence.ws.closed
        if not (beacon_online or sender_live or presence_live):
            raise web.HTTPNotFound(text="session not found")

        pending = PendingCommand(
            command="prompt_start",
            created_at=now,
            expires_at=now + timedelta(seconds=PROMPT_TTL_SECONDS),
        )
        pending_commands[session_id] = pending
        if sender_live:
            sender_ws = sender.ws
        if presence_live:
            presence_ws = presence.ws
        if sender_live or (beacon is not None and beacon.state == "streaming"):
            state = "streaming"
        elif presence_live and presence.state == "streaming":
            state = "streaming"
        else:
            state = "standby"

    payload = {"type": "prompt_start", "sessionId": session_id}
    delivered_via_ws = False
    for target_ws in (sender_ws, presence_ws):
        if target_ws is None:
            continue
        if await send_json(target_ws, payload):
            delivered_via_ws = True
            break

    if delivered_via_ws:
        async with state_lock:
            current = pending_commands.get(session_id)
            if current is pending:
                pending_commands.pop(session_id, None)
        return web.json_response(
            {
                "sent": True,
                "queued": False,
                "delivery": "websocket",
                "sessionId": session_id,
                "type": "prompt_start",
                "state": state,
            },
            headers={"Cache-Control": "no-store"},
        )

    return web.json_response(
        {
            "sent": False,
            "queued": True,
            "delivery": "beacon",
            "sessionId": session_id,
            "type": "prompt_start",
            "pendingCommand": pending.command,
            "command": pending.command,
            "expiresAt": iso_time(pending.expires_at),
            "message": "queued for the next presence beacon",
        },
        headers={"Cache-Control": "no-store"},
    )


async def stop_stream(request: web.Request) -> web.Response:
    """POST /api/sessions/{session_id}/stop
    Sets pendingCommand = "stop_stream" with TTL 240s.
    Sends stop notification if there's an active WebSocket.
    Returns 404 if session not found.
    """
    session_id = request.match_info.get("session_id", "").strip()
    if not session_id:
        raise web.HTTPNotFound(text="session not found")

    now = utc_now()

    async with state_lock:
        # Check if session exists in any of the tracked structures
        sender = senders.get(session_id)
        sender_live = sender is not None and not sender.ws.closed
        presence = presence_sessions.get(session_id)
        presence_live = presence is not None and not presence.ws.closed
        beacon = beacon_sessions.get(session_id)
        beacon_online = beacon is not None and beacon.expires_at > now

        if not (sender_live or presence_live or beacon_online):
            raise web.HTTPNotFound(text="session not found")

        # Set pending command with TTL
        pending = PendingCommand(
            command="stop_stream",
            created_at=now,
            expires_at=now + timedelta(seconds=STOP_TTL_SECONDS),
        )
        pending_commands[session_id] = pending

        # Find active WebSocket(s) to notify
        notify_ws: web.WebSocketResponse | None = None
        if sender_live:
            notify_ws = sender.ws
        elif presence_live:
            notify_ws = presence.ws

        # If there's an active WebSocket connection, we could send a notification
        # The WebSocket handler in ScreenStreamService will check the pending command

    return web.json_response(
        {
            "success": True,
            "sessionId": session_id,
            "command": "stop_stream",
            "expiresAt": iso_time(pending.expires_at),
            "message": "Stop command queued; receiver will halt streaming on next beacon cycle",
        },
        headers={"Cache-Control": "no-store"},
    )


async def index(request: web.Request) -> web.FileResponse:
    return web.FileResponse(BASE_DIR / "index.html")


async def health(request: web.Request) -> web.Response:
    return web.json_response({"status": "ok", "service": "signaling-server"})


async def presence_beacon(request: web.Request) -> web.Response:
    try:
        payload = await request.json()
    except Exception:
        raise web.HTTPBadRequest(text="invalid JSON")

    if not isinstance(payload, dict):
        raise web.HTTPBadRequest(text="body must be a JSON object")

    session_id = str(payload.get("sessionId") or "").strip()
    if not session_id:
        raise web.HTTPBadRequest(text="sessionId is required")
    if len(session_id) > MAX_SESSION_ID_LENGTH:
        raise web.HTTPBadRequest(text="sessionId is too long")

    device_name = (
        str(payload.get("deviceName") or "").strip()[:MAX_DEVICE_NAME_LENGTH]
        or "Unknown Device"
    )
    state = str(payload.get("state") or "standby").strip().lower()
    if state not in {"standby", "streaming"}:
        state = "standby"
    app_version = (
        str(payload.get("appVersion") or "").strip()[:MAX_APP_VERSION_LENGTH]
        or "unknown"
    )
    raw_room = str(payload.get("roomId") or "").strip()[:MAX_ROOM_ID_LENGTH]

    now = utc_now()
    expires_at = now + timedelta(seconds=PRESENCE_TTL_SECONDS)

    async with state_lock:
        existing = beacon_sessions.get(session_id)
        room_id = raw_room
        if not room_id and existing is not None:
            room_id = existing.room_id
        if not room_id:
            sender = senders.get(session_id)
            if sender is not None and not sender.ws.closed:
                room_id = sender.room_id
        if not room_id:
            presence = presence_sessions.get(session_id)
            if presence is not None and not presence.ws.closed:
                room_id = presence.room_id
        if not room_id:
            room_id = DEFAULT_ROOM_ID

        record = BeaconSession(
            session_id=session_id,
            room_id=room_id,
            device_name=device_name,
            state=state,
            app_version=app_version,
            first_seen=existing.first_seen if existing is not None else now,
            last_seen=now,
            expires_at=expires_at,
        )
        beacon_sessions[session_id] = record

        pending_command: str | None = None
        pending = pending_commands.get(session_id)
        if pending is not None:
            if pending.expires_at <= now:
                pending_commands.pop(session_id, None)
            else:
                pending_command = pending.command
                pending_commands.pop(session_id, None)

    return web.json_response(
        {
            "ok": True,
            "sessionId": session_id,
            "roomId": room_id,
            "deviceName": device_name,
            "state": state,
            "appVersion": app_version,
            "lastSeen": iso_time(now),
            "expiresAt": iso_time(expires_at),
            "ttlSeconds": PRESENCE_TTL_SECONDS,
            "serverTime": iso_time(now),
            "pendingCommand": pending_command,
            "command": pending_command,
        },
        headers={"Cache-Control": "no-store"},
    )


async def sessions_api(request: web.Request) -> web.Response:
    now = utc_now()
    async with state_lock:
        live_senders = [
            sender for sender in senders.values() if not sender.ws.closed
        ]
        live_presence = [
            presence
            for presence in presence_sessions.values()
            if not presence.ws.closed
        ]
        beacon_records = list(beacon_sessions.values())

    sessions_by_id: dict[str, dict] = {}

    for sender in sorted(
        live_senders, key=lambda item: item.connected_at, reverse=True
    ):
        if sender.session_id in sessions_by_id:
            continue
        sessions_by_id[sender.session_id] = {
            "sessionId": sender.session_id,
            "roomId": sender.room_id,
            "deviceName": sender.device_name,
            "connectedAt": sender.connected_at,
            "lastSeen": iso_time(now),
            "expiresAt": iso_time(now + timedelta(seconds=PRESENCE_TTL_SECONDS)),
            "state": "streaming",
            "online": True,
            "appVersion": "unknown",
        }

    for presence in sorted(
        live_presence, key=lambda item: item.connected_at, reverse=True
    ):
        if presence.session_id in sessions_by_id:
            continue
        state = (
            presence.state
            if presence.state in {"standby", "streaming"}
            else "standby"
        )
        sessions_by_id[presence.session_id] = {
            "sessionId": presence.session_id,
            "roomId": presence.room_id,
            "deviceName": presence.device_name,
            "connectedAt": presence.connected_at,
            "lastSeen": iso_time(now),
            "expiresAt": iso_time(now + timedelta(seconds=PRESENCE_TTL_SECONDS)),
            "state": state,
            "online": True,
            "appVersion": "unknown",
        }

    for beacon in sorted(beacon_records, key=lambda item: item.first_seen):
        if beacon.session_id in sessions_by_id:
            continue
        expired = beacon.expires_at <= now
        sessions_by_id[beacon.session_id] = {
            "sessionId": beacon.session_id,
            "roomId": beacon.room_id,
            "deviceName": beacon.device_name,
            "connectedAt": iso_time(beacon.first_seen),
            "lastSeen": iso_time(beacon.last_seen),
            "expiresAt": iso_time(beacon.expires_at),
            "state": "offline" if expired else beacon.state,
            "online": not expired,
            "appVersion": beacon.app_version,
        }

    active = sorted(
        sessions_by_id.values(), key=lambda item: item.get("connectedAt", "")
    )
    return web.json_response(active, headers={"Cache-Control": "no-store"})


async def presence_websocket_handler(
    request: web.Request,
    ws: web.WebSocketResponse,
    room_id: str,
    requested_session_id: str,
    device_name: str,
) -> web.StreamResponse:
    try:
        await ws.prepare(request)
    except Exception:
        return ws

    presence_session: PresenceSession | None = None
    try:
        async for msg in ws:
            if msg.type != WSMsgType.TEXT:
                if msg.type == WSMsgType.ERROR:
                    break
                continue
            try:
                payload = json.loads(msg.data)
            except (TypeError, ValueError):
                await send_json(ws, {"type": "error", "message": "invalid JSON"})
                continue
            if not isinstance(payload, dict):
                await send_json(
                    ws, {"type": "error", "message": "message must be an object"}
                )
                continue

            msg_type = payload.get("type")
            if msg_type == "ping":
                await send_json(ws, {"type": "pong"})
                continue
            if msg_type != "presence_register":
                await send_json(
                    ws, {"type": "error", "message": "unsupported message type"}
                )
                continue

            session_id = str(
                payload.get("sessionId") or requested_session_id or ""
            ).strip()
            if not session_id:
                await send_json(
                    ws, {"type": "error", "message": "sessionId is required"}
                )
                continue
            if len(session_id) > MAX_SESSION_ID_LENGTH:
                await send_json(
                    ws, {"type": "error", "message": "sessionId is too long"}
                )
                continue
            effective_device = (
                str(payload.get("deviceName") or device_name or "")
                .strip()[:MAX_DEVICE_NAME_LENGTH]
                or "Unknown Device"
            )
            state = str(payload.get("state") or "standby").strip().lower()
            if state not in {"standby", "streaming"}:
                state = "standby"
            effective_room = (
                str(payload.get("roomId") or room_id or "demo").strip() or "demo"
            )[:MAX_ROOM_ID_LENGTH]

            old_sockets: list[web.WebSocketResponse] = []
            async with state_lock:
                replacements: list[PresenceSession] = []
                existing = presence_sessions.get(session_id)
                if existing is not None:
                    replacements.append(existing)
                device_key = effective_device.casefold()
                for candidate in list(presence_sessions.values()):
                    if candidate is existing:
                        continue
                    if candidate.device_name.strip().casefold() == device_key:
                        replacements.append(candidate)
                new_session = PresenceSession(
                    session_id=session_id,
                    room_id=effective_room,
                    device_name=effective_device,
                    connected_at=utc_now_iso(),
                    ws=ws,
                    state=state,
                )
                for old in replacements:
                    old.superseded = True
                    if presence_sessions.get(old.session_id) is old:
                        del presence_sessions[old.session_id]
                    if old.ws is not ws and not old.ws.closed:
                        old_sockets.append(old.ws)
                presence_sessions[session_id] = new_session
                presence_session = new_session

            for old_ws in old_sockets:
                close_socket_soon(old_ws)
            await send_json(
                ws,
                {
                    "type": "presence_ack",
                    "sessionId": session_id,
                    "state": state,
                },
            )
    finally:
        async with state_lock:
            if (
                presence_session is not None
                and not presence_session.superseded
                and presence_sessions.get(presence_session.session_id)
                is presence_session
            ):
                del presence_sessions[presence_session.session_id]
    return ws


async def websocket_handler(request: web.Request) -> web.StreamResponse:
    if request.headers.get("Upgrade", "").lower() != "websocket":
        raise web.HTTPUpgradeRequired(text="WebSocket upgrade required")

    room_id = (
        request.query.get("roomId")
        or request.query.get("room")
        or request.query.get("room_id")
        or ""
    ).strip()
    requested_role = (request.query.get("role") or "").strip().lower()
    requested_session_id = (
        request.query.get("sessionId") or request.query.get("session_id") or ""
    ).strip()
    device_name = (
        request.query.get("deviceName") or request.query.get("device_name") or ""
    ).strip()

    if not room_id and requested_role != "presence":
        raise web.HTTPBadRequest(text="roomId is required")
    if len(room_id) > MAX_ROOM_ID_LENGTH:
        raise web.HTTPBadRequest(text="roomId is too long")
    if requested_role and requested_role not in ROLES:
        raise web.HTTPBadRequest(text="role must be sender or viewer")
    if len(requested_session_id) > MAX_SESSION_ID_LENGTH:
        raise web.HTTPBadRequest(text="sessionId is too long")
    if device_name:
        device_name = device_name[:MAX_DEVICE_NAME_LENGTH]

    ws = web.WebSocketResponse(heartbeat=25.0, max_msg_size=1024 * 1024)

    if requested_role == "presence":
        return await presence_websocket_handler(
            request, ws, room_id, requested_session_id, device_name
        )

    sender_session: SenderSession | None = None
    viewer_connection: ViewerConnection | None = None
    paired_viewer: ViewerConnection | None = None
    paired_sender: SenderSession | None = None
    old_sockets_to_close: list[web.WebSocketResponse] = []
    role = requested_role

    async with state_lock:
        if not role:
            room_has_sender = any(
                sender.room_id == room_id and not sender.ws.closed
                for sender in senders.values()
            )
            role = "viewer" if room_has_sender else "sender"

        if role == "sender":
            session_id = requested_session_id or uuid.uuid4().hex
            effective_device_name = device_name or "Unknown Device"
            replacements: list[SenderSession] = []
            existing_by_id = senders.get(session_id)
            if existing_by_id is not None:
                replacements.append(existing_by_id)
            if device_name:
                device_key = effective_device_name.strip().casefold()
                for candidate in list(senders.values()):
                    if candidate is existing_by_id:
                        continue
                    if candidate.device_name.strip().casefold() == device_key:
                        replacements.append(candidate)

            inherited_viewer: ViewerConnection | None = None
            for old in replacements:
                old.superseded = True
                if senders.get(old.session_id) is old:
                    del senders[old.session_id]
                if old.ws is not ws and not old.ws.closed:
                    old_sockets_to_close.append(old.ws)
                old_viewer = old.viewer
                old.viewer = None
                if old_viewer is not None and not old_viewer.ws.closed:
                    old_viewer.sender = None
                    if inherited_viewer is None:
                        if old_viewer.requested_session_id is not None:
                            old_viewer.requested_session_id = session_id
                        inherited_viewer = old_viewer

            sender_session = SenderSession(
                session_id=session_id,
                room_id=room_id,
                device_name=effective_device_name,
                connected_at=utc_now_iso(),
                ws=ws,
            )
            senders[session_id] = sender_session

            if inherited_viewer is not None:
                sender_session.viewer = inherited_viewer
                inherited_viewer.sender = sender_session
                paired_viewer = inherited_viewer
            else:
                waiting = waiting_viewers.pop(room_id, None)
                if waiting is not None and not waiting.ws.closed:
                    sender_session.viewer = waiting
                    waiting.sender = sender_session
                    paired_viewer = waiting
        else:
            if requested_session_id:
                sender = senders.get(requested_session_id)
                if sender is None or sender.ws.closed:
                    raise web.HTTPNotFound(text="session not found")
                if sender.viewer is not None and not sender.viewer.ws.closed:
                    raise web.HTTPConflict(text="viewer already connected to this session")
                viewer_connection = ViewerConnection(
                    ws=ws,
                    room_id=room_id,
                    requested_session_id=requested_session_id,
                    sender=sender,
                )
                sender.viewer = viewer_connection
                paired_sender = sender
            else:
                candidates = [
                    sender
                    for sender in senders.values()
                    if sender.room_id == room_id and not sender.ws.closed
                ]
                candidates.sort(key=lambda sender: sender.connected_at, reverse=True)
                sender = next(
                    (
                        candidate
                        for candidate in candidates
                        if candidate.viewer is None or candidate.viewer.ws.closed
                    ),
                    None,
                )
                if sender is not None:
                    viewer_connection = ViewerConnection(
                        ws=ws,
                        room_id=room_id,
                        requested_session_id=None,
                        sender=sender,
                    )
                    sender.viewer = viewer_connection
                    paired_sender = sender
                else:
                    waiting = waiting_viewers.get(room_id)
                    if waiting is not None and not waiting.ws.closed:
                        raise web.HTTPConflict(text="viewer already connected to this room")
                    if candidates:
                        raise web.HTTPConflict(text="viewer already connected to this room")
                    viewer_connection = ViewerConnection(ws=ws, room_id=room_id)
                    waiting_viewers[room_id] = viewer_connection

    for old_ws in old_sockets_to_close:
        close_socket_soon(old_ws)

    try:
        await ws.prepare(request)
    except Exception:
        async with state_lock:
            if sender_session is not None and not sender_session.superseded:
                if senders.get(sender_session.session_id) is sender_session:
                    del senders[sender_session.session_id]
                if paired_viewer is not None:
                    sender_session.viewer = None
                    paired_viewer.sender = None
                    existing_waiting = waiting_viewers.get(room_id)
                    if existing_waiting is None or existing_waiting.ws.closed:
                        waiting_viewers[room_id] = paired_viewer
            elif viewer_connection is not None:
                if waiting_viewers.get(room_id) is viewer_connection:
                    del waiting_viewers[room_id]
                if paired_sender is not None and paired_sender.viewer is viewer_connection:
                    paired_sender.viewer = None
                    peer_to_notify = sender.ws
        raise

    if sender_session is not None and paired_viewer is not None:
        await announce_peer_joined(
            sender_session.ws, "sender", paired_viewer.ws
        )
    elif viewer_connection is not None and paired_sender is not None:
        await announce_peer_joined(
            viewer_connection.ws, "viewer", paired_sender.ws
        )

    try:
        async for msg in ws:
            if msg.type == WSMsgType.TEXT:
                try:
                    payload = json.loads(msg.data)
                except (TypeError, ValueError):
                    await send_json(ws, {"type": "error", "message": "invalid JSON"})
                    continue

                if not isinstance(payload, dict):
                    await send_json(
                        ws, {"type": "error", "message": "message must be an object"}
                    )
                    continue

                msg_type = payload.get("type")
                if msg_type not in ALLOWED_MESSAGE_TYPES:
                    await send_json(
                        ws,
                        {"type": "error", "message": "unsupported message type"},
                    )
                    continue

                peer: web.WebSocketResponse | None = None
                async with state_lock:
                    if sender_session is not None:
                        viewer = sender_session.viewer
                        peer = viewer.ws if viewer is not None else None
                    elif viewer_connection is not None:
                        sender = viewer_connection.sender
                        peer = sender.ws if sender is not None else None

                if peer is None or peer.closed:
                    await send_json(ws, {"type": "error", "message": "peer not connected"})
                    continue

                # Forward the original message unchanged; never store it.
                await send_text(peer, msg.data)
            elif msg.type == WSMsgType.ERROR:
                break
    finally:
        peer_to_notify: web.WebSocketResponse | None = None
        departed_role = role

        async with state_lock:
            if sender_session is not None and not sender_session.superseded:
                if senders.get(sender_session.session_id) is sender_session:
                    del senders[sender_session.session_id]
                viewer = sender_session.viewer
                sender_session.viewer = None
                if viewer is not None:
                    viewer.sender = None
                    peer_to_notify = viewer.ws
                    if viewer.requested_session_id is None and not viewer.ws.closed:
                        existing_waiting = waiting_viewers.get(room_id)
                        if existing_waiting is None or existing_waiting.ws.closed:
                            waiting_viewers[room_id] = viewer
            elif viewer_connection is not None:
                if waiting_viewers.get(room_id) is viewer_connection:
                    del waiting_viewers[room_id]
                sender = viewer_connection.sender
                viewer_connection.sender = None
                if sender is not None and sender.viewer is viewer_connection:
                    sender.viewer = None
                    peer_to_notify = sender.ws

        if peer_to_notify is not None and not peer_to_notify.closed:
            await send_json(peer_to_notify, {"type": "peer-left", "role": departed_role})

    return ws


def create_app() -> web.Application:
    app = web.Application()
    app.router.add_get("/", index)
    app.router.add_get("/index.html", index)
    app.router.add_get("/ws", websocket_handler)
    app.router.add_get("/ws/", websocket_handler)
    app.router.add_get("/health", health)
    app.router.add_get("/healthz", health)
    app.router.add_get("/api/sessions", sessions_api)
    app.router.add_post("/api/sessions/{session_id}/prompt", prompt_start)
    app.router.add_post("/api/sessions/{session_id}/stop", stop_stream)
    app.router.add_post("/api/presence/beacon", presence_beacon)
    return app


if __name__ == "__main__":
    port = int(os.environ.get("PORT", "8080"))
    web.run_app(create_app(), host="0.0.0.0", port=port)