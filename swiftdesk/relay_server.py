"""Lightweight Rendezvous & Encrypted Binary Relay Server with 35s Disconnect-Resume Grace."""

from __future__ import annotations

import asyncio
import json
import secrets
import time
from dataclasses import dataclass, field
from typing import Any

import uvicorn
from fastapi import FastAPI, WebSocket, WebSocketDisconnect
from fastapi.responses import JSONResponse

RECONNECT_GRACE_SEC = 35.0


@dataclass
class RegisteredDesk:
    desk_id: str
    ws: WebSocket
    device_name: str = ""
    lan_ips: list[str] = field(default_factory=list)
    public_ipv6s: list[str] = field(default_factory=list)
    listen_port: int = 19820
    stun_addr: list[Any] | None = None
    last_seen: float = field(default_factory=time.time)


@dataclass
class RelaySession:
    session_id: str
    token: str
    host_id: str = ""
    client_id: str = ""
    created_at: float = field(default_factory=time.time)
    last_activity: float = field(default_factory=time.time)
    host_ws: WebSocket | None = None
    client_ws: WebSocket | None = None


def create_relay_app() -> FastAPI:
    app = FastAPI(title="SwiftDesk Relay Hub", version="1.1.0")
    desks: dict[str, RegisteredDesk] = {}
    sessions: dict[str, RelaySession] = {}
    lock = asyncio.Lock()

    async def cleanup_stale_sessions() -> None:
        now = time.time()
        expired = [
            sid
            for sid, s in sessions.items()
            if s.host_ws is None and s.client_ws is None and (now - s.last_activity > 120.0)
        ]
        for sid in expired:
            sessions.pop(sid, None)

    @app.get("/health")
    async def health() -> JSONResponse:
        return JSONResponse(
            {
                "status": "ok",
                "service": "SwiftDesk Relay",
                "online_desks": len(desks),
                "active_relays": sum(1 for s in sessions.values() if s.host_ws and s.client_ws),
            }
        )

    @app.websocket("/signal/{desk_id}")
    async def signal_endpoint(ws: WebSocket, desk_id: str) -> None:
        await ws.accept()
        clean_id = desk_id.strip().replace(" ", "")
        try:
            while True:
                raw = await ws.receive_text()
                msg = json.loads(raw)
                mtype = msg.get("type")

                if mtype == "register":
                    async with lock:
                        desks[clean_id] = RegisteredDesk(
                            desk_id=clean_id,
                            ws=ws,
                            device_name=str(msg.get("device_name", "")),
                            lan_ips=list(msg.get("lan_ips", [])),
                            public_ipv6s=list(msg.get("public_ipv6s", [])),
                            listen_port=int(msg.get("listen_port", 19820)),
                            stun_addr=msg.get("stun_addr"),
                            last_seen=time.time(),
                        )
                    await ws.send_text(json.dumps({"type": "registered", "desk_id": clean_id}))

                elif mtype == "heartbeat":
                    async with lock:
                        d = desks.get(clean_id)
                        if d:
                            d.last_seen = time.time()
                            if "stun_addr" in msg:
                                d.stun_addr = msg.get("stun_addr")
                    await ws.send_text(json.dumps({"type": "heartbeat_ack"}))

                elif mtype == "connect_request":
                    target_id = str(msg.get("target_id", "")).strip().replace(" ", "")
                    req_id = str(msg.get("request_id", ""))
                    await cleanup_stale_sessions()
                    async with lock:
                        target = desks.get(target_id)
                        if target is None:
                            await ws.send_text(
                                json.dumps(
                                    {
                                        "type": "connect_error",
                                        "request_id": req_id,
                                        "error": f"Desk {target_id} is offline on this relay.",
                                    }
                                )
                            )
                            continue
                        session_id = str(msg.get("session_id") or secrets.token_urlsafe(12))
                        token = str(msg.get("token") or secrets.token_urlsafe(24))
                        sessions[session_id] = RelaySession(
                            session_id=session_id,
                            token=token,
                            host_id=target_id,
                            client_id=clean_id,
                        )
                        host_ws = target.ws
                        host_info = {
                            "type": "incoming_signal",
                            "session_id": session_id,
                            "token": token,
                            "client_id": clean_id,
                            "client_name": str(msg.get("device_name", clean_id)),
                            "client_lan_ips": list(msg.get("lan_ips", [])),
                            "client_ipv6s": list(msg.get("public_ipv6s", [])),
                            "client_stun": msg.get("stun_addr"),
                        }
                    try:
                        await host_ws.send_text(json.dumps(host_info))
                    except Exception:
                        await ws.send_text(
                            json.dumps(
                                {
                                    "type": "connect_error",
                                    "request_id": req_id,
                                    "error": f"Desk {target_id} lost relay connection.",
                                }
                            )
                        )

                elif mtype == "signal_offer":
                    session_id = str(msg.get("session_id", ""))
                    async with lock:
                        sess = sessions.get(session_id)
                        client = desks.get(sess.client_id) if sess else None
                    if sess and client:
                        offer_payload = {
                            "type": "signal_offer",
                            "session_id": session_id,
                            "token": sess.token,
                            "host_id": sess.host_id,
                            "host_name": str(msg.get("device_name", sess.host_id)),
                            "host_lan_ips": list(msg.get("lan_ips", [])),
                            "host_ipv6s": list(msg.get("public_ipv6s", [])),
                            "host_port": int(msg.get("listen_port", 19820)),
                            "host_stun": msg.get("stun_addr"),
                        }
                        await client.ws.send_text(json.dumps(offer_payload))

                elif mtype == "signal_reject":
                    session_id = str(msg.get("session_id", ""))
                    async with lock:
                        sess = sessions.pop(session_id, None)
                        client = desks.get(sess.client_id) if sess else None
                    if client:
                        await client.ws.send_text(
                            json.dumps(
                                {
                                    "type": "connect_error",
                                    "error": str(msg.get("reason", "Connection declined by remote desk.")),
                                }
                            )
                        )

        except WebSocketDisconnect:
            pass
        except Exception:
            pass
        finally:
            async with lock:
                cur = desks.get(clean_id)
                if cur and cur.ws is ws:
                    desks.pop(clean_id, None)

    @app.websocket("/tunnel/{session_id}/{role}")
    async def tunnel_endpoint(ws: WebSocket, session_id: str, role: str, token: str = "") -> None:
        if role not in ("host", "client"):
            await ws.close(code=4403)
            return

        async with lock:
            sess = sessions.get(session_id)
            # Support dynamic E2EE global-signaling peers bringing shared session_id + strong token
            if sess is None and len(session_id) >= 10 and len(token) >= 16:
                sess = RelaySession(session_id=session_id, token=token)
                sessions[session_id] = sess

        if not sess or token != sess.token:
            await ws.close(code=4403)
            return

        await ws.accept()
        sess.last_activity = time.time()
        if role == "host":
            old = sess.host_ws
            sess.host_ws = ws
            if old and old is not ws:
                try:
                    await old.close()
                except Exception:
                    pass
        else:
            old = sess.client_ws
            sess.client_ws = ws
            if old and old is not ws:
                try:
                    await old.close()
                except Exception:
                    pass

        try:
            while True:
                data = await ws.receive_bytes()
                sess.last_activity = time.time()
                peer_ws = sess.client_ws if role == "host" else sess.host_ws
                # Wait briefly up to 15s if peer is momentarily reconnecting from a 1s drop
                if peer_ws is None:
                    wait_until = time.time() + 15.0
                    while peer_ws is None and time.time() < wait_until:
                        await asyncio.sleep(0.05)
                        peer_ws = sess.client_ws if role == "host" else sess.host_ws
                if peer_ws is not None:
                    try:
                        await peer_ws.send_bytes(data)
                    except Exception:
                        # Peer socket dropped momentarily; keep our side open during grace window
                        pass
        except WebSocketDisconnect:
            pass
        except Exception:
            pass
        finally:
            if role == "host" and sess.host_ws is ws:
                sess.host_ws = None
            elif role == "client" and sess.client_ws is ws:
                sess.client_ws = None
            sess.last_activity = time.time()

            # Keep RelaySession alive for RECONNECT_GRACE_SEC so a 1-second break can reattach cleanly
            await asyncio.sleep(RECONNECT_GRACE_SEC)
            if sess.host_ws is None and sess.client_ws is None and (time.time() - sess.last_activity >= RECONNECT_GRACE_SEC - 1.0):
                sessions.pop(session_id, None)

    return app


def run_relay_server(host: str = "0.0.0.0", port: int = 8765) -> None:
    app = create_relay_app()
    uvicorn.run(app, host=host, port=port, log_level="warning", ws="wsproto")
