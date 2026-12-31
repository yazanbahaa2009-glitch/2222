#!/usr/bin/env python3
"""Minimal in-memory WebRTC signaling server (aiohttp).

Relays offer / answer / ice-candidate messages between the two clients
(sender and viewer) that share the same roomId. No messages are stored.
"""

import asyncio
import json
import os
from pathlib import Path

from aiohttp import WSMsgType, web

BASE_DIR = Path(__file__).resolve().parent
ALLOWED_MESSAGE_TYPES = {"offer", "answer", "ice-candidate"}
ROLES = {"sender", "viewer"}

# Only live connection references; nothing is persisted or buffered.
rooms: dict[str, dict[str, web.WebSocketResponse]] = {}
rooms_lock = asyncio.Lock()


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


async def index(request: web.Request) -> web.FileResponse:
    return web.FileResponse(BASE_DIR / "index.html")


async def health(request: web.Request) -> web.Response:
    return web.json_response({"status": "ok", "service": "signaling-server"})


async def websocket_handler(request: web.Request) -> web.StreamResponse:
    if request.headers.get("Upgrade", "").lower() != "websocket":
        raise web.HTTPUpgradeRequired(text="WebSocket upgrade required")

    room_id = (
        request.query.get("roomId")
        or request.query.get("room")
        or request.query.get("room_id")
        or ""
    ).strip()
    role = (request.query.get("role") or "").strip().lower()

    if not room_id:
        raise web.HTTPBadRequest(text="roomId is required")
    if len(room_id) > 128:
        raise web.HTTPBadRequest(text="roomId is too long")
    if role and role not in ROLES:
        raise web.HTTPBadRequest(text="role must be sender or viewer")

    ws = web.WebSocketResponse(heartbeat=30.0, max_msg_size=1024 * 1024)

    async with rooms_lock:
        room = rooms.setdefault(room_id, {})
        if role:
            if role in room:
                raise web.HTTPConflict(text=f"{role} already connected to this room")
        else:
            if "sender" not in room:
                role = "sender"
            elif "viewer" not in room:
                role = "viewer"
            else:
                raise web.HTTPConflict(text="Room is full")
        room[role] = ws

    try:
        await ws.prepare(request)
    except Exception:
        async with rooms_lock:
            room = rooms.get(room_id)
            if room and room.get(role) is ws:
                del room[role]
                if not room:
                    rooms.pop(room_id, None)
        raise

    peer_role = other_role(role)
    peer = room.get(peer_role)
    if peer is not None and not peer.closed:
        await send_json(ws, {"type": "peer-joined", "role": peer_role})
        await send_json(peer, {"type": "peer-joined", "role": role})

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

                current_peer = room.get(peer_role)
                if current_peer is None or current_peer.closed:
                    await send_json(ws, {"type": "error", "message": "peer not connected"})
                    continue

                # Forward the original message unchanged; never store it.
                await send_text(current_peer, msg.data)
            elif msg.type == WSMsgType.ERROR:
                break
    finally:
        current_peer = None
        async with rooms_lock:
            active_room = rooms.get(room_id)
            if active_room is not None and active_room.get(role) is ws:
                del active_room[role]
                current_peer = active_room.get(peer_role)
                if not active_room:
                    rooms.pop(room_id, None)

        if current_peer is not None and not current_peer.closed:
            await send_json(current_peer, {"type": "peer-left", "role": role})

    return ws


def create_app() -> web.Application:
    app = web.Application()
    app.router.add_get("/", index)
    app.router.add_get("/index.html", index)
    app.router.add_get("/ws", websocket_handler)
    app.router.add_get("/ws/", websocket_handler)
    app.router.add_get("/health", health)
    app.router.add_get("/healthz", health)
    return app


if __name__ == "__main__":
    port = int(os.environ.get("PORT", "8080"))
    web.run_app(create_app(), host="0.0.0.0", port=port)
