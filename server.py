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
from datetime import datetime, timezone
from pathlib import Path

from aiohttp import WSMsgType, web

BASE_DIR = Path(__file__).resolve().parent
ALLOWED_MESSAGE_TYPES = {"offer", "answer", "ice-candidate"}
ROLES = {"sender", "viewer"}
MAX_ROOM_ID_LENGTH = 128
MAX_SESSION_ID_LENGTH = 128
MAX_DEVICE_NAME_LENGTH = 128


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


# Only live connection references; nothing is persisted or buffered.
senders: dict[str, SenderSession] = {}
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


def utc_now_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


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

    async with state_lock:
        sender = senders.get(session_id)
        if sender is None or sender.ws.closed:
            raise web.HTTPNotFound(text="session not found")
        target_ws = sender.ws

    payload = {"type": "prompt_start", "sessionId": session_id}
    sent = await send_json(target_ws, payload)
    if not sent:
        raise web.HTTPNotFound(text="session not connected")
    return web.json_response(
        {"sent": True, "sessionId": session_id, "type": "prompt_start"},
        headers={"Cache-Control": "no-store"},
    )


async def index(request: web.Request) -> web.FileResponse:
    return web.FileResponse(BASE_DIR / "index.html")


async def health(request: web.Request) -> web.Response:
    return web.json_response({"status": "ok", "service": "signaling-server"})


async def sessions_api(request: web.Request) -> web.Response:
    async with state_lock:
        live = [sender for sender in senders.values() if not sender.ws.closed]

    # Keep only the newest live sender for each session/device pair so a
    # reconnecting phone never appears twice while stale sockets time out.
    deduped: dict[tuple[str, str], SenderSession] = {}
    for sender in sorted(live, key=lambda item: item.connected_at, reverse=True):
        key = (sender.room_id.strip().casefold(), sender.device_name.strip().casefold())
        deduped.setdefault(key, sender)

    active = [
        {
            "sessionId": sender.session_id,
            "roomId": sender.room_id,
            "deviceName": sender.device_name,
            "connectedAt": sender.connected_at,
        }
        for sender in deduped.values()
    ]
    active.sort(key=lambda item: item["connectedAt"])
    return web.json_response(active, headers={"Cache-Control": "no-store"})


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

    if not room_id:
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
                    await send_json(ws, {"type": "error", "message": "message must be an object"})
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
    return app


if __name__ == "__main__":
    port = int(os.environ.get("PORT", "8080"))
    web.run_app(create_app(), host="0.0.0.0", port=port)
