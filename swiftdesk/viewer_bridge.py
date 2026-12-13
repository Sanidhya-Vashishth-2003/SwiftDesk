"""Central SwiftDesk Engine, FastAPI UI bridge, and ViewerSession orchestration."""

from __future__ import annotations

import asyncio
import base64
import contextlib
import json
import os
import socket
import threading
import time
from pathlib import Path
from typing import Any

import uvicorn
from fastapi import FastAPI, File, Form, Request, UploadFile, WebSocket, WebSocketDisconnect
from fastapi.responses import FileResponse, JSONResponse, Response
from fastapi.staticfiles import StaticFiles

from .clipboard_sync import ClipboardSync
from .config import ConfigStore, format_desk_id, normalize_desk_target
from .crypto_utils import E2EECipher
from .file_transfer import CHUNK_SIZE, FileTransferManager, get_default_receive_dir, list_directory
from .host_session import HostSession, IncomingRequestInfo
from .internet_tunnel import InternetTunnelManager
from .network import LanDiscoveryService, NearbyDesk, NetworkNode, TransportChannel, get_local_lan_ips
from .protocol import (
    MsgType,
    decode_frame,
    decode_json_payload,
    encode_frame,
    encode_json_frame,
)
from .relay_server import run_relay_server

UI_DIR = Path(__file__).parent / "ui"


def _is_port_open(host: str, port: int) -> bool:
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.settimeout(0.25)
    try:
        return s.connect_ex((host, port)) == 0
    finally:
        s.close()


def bind_free_socket(preferred: int = 19830, host: str = "127.0.0.1") -> tuple[socket.socket, int]:
    so_exclusive = getattr(socket, "SO_EXCLUSIVEADDRUSE", None)
    for offset in range(50):
        p = preferred + offset
        if _is_port_open("127.0.0.1", p):
            continue
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            if so_exclusive is not None:
                s.setsockopt(socket.SOL_SOCKET, so_exclusive, 1)
            s.bind((host, p))
            s.listen(128)
            return s, p
        except OSError:
            s.close()
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.bind((host, 0))
    s.listen(128)
    return s, int(s.getsockname()[1])


def find_free_port(preferred: int = 19830, host: str = "127.0.0.1") -> int:
    s, p = bind_free_socket(preferred, host=host)
    s.close()
    return p


class ViewerSession:
    """Outbound remote-control session connecting local UI to a remote HostSession."""

    def __init__(
        self,
        target: str,
        transport: TransportChannel,
        engine: "SwiftDeskEngine",
        preset: str,
        view_only: bool,
    ) -> None:
        self.target = target
        self.transport = transport
        self.engine = engine
        self.preset = preset
        self.view_only = view_only
        self.cipher = E2EECipher()
        self.remote_name = target
        self.remote_id = target
        self.session_id = ""
        self.resume_token = ""
        self.fingerprint = ""
        self.permissions: dict[str, bool] = {}
        self.monitors: list[dict[str, Any]] = []
        self._stop = False
        self._send_queue: asyncio.Queue[bytes] = asyncio.Queue(maxsize=256)
        self._clipboard: ClipboardSync | None = None
        self._files = FileTransferManager()
        self._auth_fut: asyncio.Future[str] | None = None
        self._ping_ts: dict[bytes, float] = {}
        self._loop: asyncio.AbstractEventLoop | None = None
        self._tasks: list[asyncio.Task[None]] = []
        self._drop_ui_until_key = False
        self._last_ui_key_req = 0.0

    def _diag(self, text: str) -> None:
        with contextlib.suppress(Exception):
            log_file = self.engine.config_store.data_dir / "swiftdesk_session.log"
            stamp = time.strftime("%H:%M:%S")
            with open(log_file, "a", encoding="utf-8") as fh:
                fh.write(f"[{stamp}] {text}\n")

    async def start(self) -> None:
        self._loop = asyncio.get_running_loop()
        cfg = self.engine.config_store.config

        # Step 1: E2EE HELLO
        hello = encode_json_frame(
            MsgType.HELLO,
            {
                "client_id": cfg.desk_id,
                "device_name": cfg.device_name,
                "pubkey": base64.b64encode(self.cipher.public_bytes).decode("ascii"),
                "preset": self.preset,
                "view_only": self.view_only,
            },
        )
        await self.transport.send(hello)

        raw_ack = await asyncio.wait_for(self.transport.recv(), timeout=6.0)
        mtype, payload = decode_frame(raw_ack)
        if mtype != MsgType.HELLO_ACK:
            raise ConnectionError("Invalid handshake response from remote desk")
        ack = decode_json_payload(payload)
        self.remote_id = str(ack.get("desk_id", self.target))
        self.remote_name = str(ack.get("device_name", self.remote_id))
        peer_pub = base64.b64decode(ack["pubkey"])
        self.fingerprint = self.cipher.derive_session_keys(peer_pub, is_initiator=True)

        # Step 2: Auth (password if unattended enabled & no interactive approval forced, else try blank or prompt)
        password = ""
        unattended = bool(ack.get("unattended_available", False))
        require_approval = bool(ack.get("require_approval", True))
        if unattended and not require_approval:
            password = await self._request_password_from_ui()
        elif unattended:
            # Offer optional password prompt or direct request
            password = await self._request_password_from_ui(allow_skip=True)

        await self._send_encrypted(encode_json_frame(MsgType.AUTH_RESPONSE, {"password": password}))

        # Wait for AUTH_RESULT (could take up to 35s while remote user clicks Accept)
        self.engine.emit_ui(
            {
                "type": "session_connecting",
                "target": self.target,
                "remote_name": self.remote_name,
                "status": "Waiting for remote desk acceptance...",
            }
        )
        raw_res = await asyncio.wait_for(self._recv_decrypted(), timeout=85.0)
        mtype, payload = decode_frame(raw_res)
        if mtype != MsgType.AUTH_RESULT:
            raise ConnectionError("Unexpected authentication reply")
        res = decode_json_payload(payload)
        if not res.get("ok"):
            raise PermissionError(str(res.get("error", "Connection declined")))

        self.permissions = dict(res.get("permissions", {}))
        self.monitors = list(res.get("monitors", []))
        self.remote_platform = str(res.get("platform", "windows"))
        self.remote_accessibility_enabled = bool(res.get("accessibility_enabled", True))
        self.session_id = str(res.get("session_id", ""))
        self.resume_token = str(res.get("resume_token", ""))

        cfg.record_recent_desk(self.remote_id or self.target, alias=self.remote_name, preset=self.preset)
        self.engine.config_store.save()
        self.engine.emit_ui({"type": "saved_desks", "items": self.engine.serialize_saved_desks()})

        self.engine.emit_ui(
            {
                "type": "session_started",
                "remote_id": self.remote_id,
                "remote_name": self.remote_name,
                "transport": self.transport.kind,
                "fingerprint": self.fingerprint,
                "permissions": self.permissions,
                "monitors": self.monitors,
                "platform": getattr(self, "remote_platform", "windows"),
                "accessibility_enabled": getattr(self, "remote_accessibility_enabled", True),
                "preset": self.preset,
                "view_only": self.view_only or not self.permissions.get("allow_input", True),
            }
        )

        if self.permissions.get("allow_clipboard", True):
            self._clipboard = ClipboardSync(self._on_local_clipboard)
            self._clipboard.start()

        while not self._stop:
            self._tasks = [
                asyncio.create_task(self._sender_loop()),
                asyncio.create_task(self._receiver_loop()),
                asyncio.create_task(self._ping_loop()),
            ]
            explicit_close = False
            done, pending = await asyncio.wait(self._tasks, return_when=asyncio.FIRST_COMPLETED)
            for t in pending:
                t.cancel()
                with contextlib.suppress(asyncio.CancelledError, Exception):
                    await t
            for t in done:
                if t.cancelled():
                    continue
                exc = t.exception()
                if t is self._tasks[1] and exc is None:
                    # Clean SESSION_CLOSE received from receiver
                    explicit_close = True
                self._diag(f"session loop ended task={t.get_name()} explicit={explicit_close} exc={exc!r}")

            if explicit_close or self._stop or not self.session_id or not self.resume_token:
                break

            resumed = await self._attempt_resume()
            if not resumed:
                self._diag("resume failed after 35s")
                raise ConnectionError("Connection lost and could not reconnect within 35s.")

    async def _attempt_resume(self) -> bool:
        self.engine.emit_ui({"type": "session_reconnecting", "status": "Connection interrupted — reconnecting..."})
        with contextlib.suppress(Exception):
            await self.transport.close()
        deadline = time.monotonic() + 35.0
        reconnect_target = self.remote_id if (self.remote_id.isdigit() and len(self.remote_id) == 9) else self.target
        while not self._stop and time.monotonic() < deadline:
            await asyncio.sleep(0.75)
            if self._stop:
                return False
            try:
                assert self.engine.network is not None
                new_tr = await self.engine.network.connect_to_target(reconnect_target)
                resume_req = encode_json_frame(
                    MsgType.HELLO_RESUME,
                    {"session_id": self.session_id, "resume_token": self.resume_token},
                )
                await new_tr.send(resume_req)
                raw_ack = await asyncio.wait_for(new_tr.recv(), timeout=6.0)
                dec = self.cipher.decrypt(raw_ack)
                mtype, payload = decode_frame(dec)
                if mtype == MsgType.HELLO_RESUME_ACK and decode_json_payload(payload).get("ok"):
                    self.transport = new_tr
                    self.enqueue(encode_frame(MsgType.REQUEST_KEYFRAME))
                    self.engine.emit_ui({"type": "session_resumed", "transport": new_tr.kind})
                    return True
                await new_tr.close()
            except Exception:
                continue
        return False

    async def _request_password_from_ui(self, allow_skip: bool = False) -> str:
        assert self._loop is not None
        self._auth_fut = self._loop.create_future()
        self.engine.emit_ui(
            {
                "type": "password_required",
                "remote_id": self.remote_id,
                "remote_name": self.remote_name,
                "allow_skip": allow_skip,
            }
        )
        try:
            return await asyncio.wait_for(self._auth_fut, timeout=45.0)
        finally:
            self._auth_fut = None

    def provide_password(self, password: str) -> None:
        if self._auth_fut and not self._auth_fut.done():
            self._auth_fut.set_result(password)

    def _on_local_clipboard(self, text: str) -> None:
        if not self._stop:
            self.enqueue(encode_json_frame(MsgType.CLIPBOARD_TEXT, {"text": text}))

    async def _send_encrypted(self, raw_frame: bytes) -> None:
        data = self.cipher.encrypt(raw_frame) if self.cipher.active else raw_frame
        await self.transport.send(data)

    async def _recv_decrypted(self) -> bytes:
        raw = await self.transport.recv()
        if self.cipher.active:
            raw = self.cipher.decrypt(raw)
        return raw

    def enqueue(self, raw_frame: bytes) -> None:
        if self._loop is None or self._stop:
            return

        def _put() -> None:
            if self._stop:
                return
            if self._send_queue.full():
                with contextlib.suppress(asyncio.QueueEmpty):
                    self._send_queue.get_nowait()
            with contextlib.suppress(asyncio.QueueFull):
                self._send_queue.put_nowait(raw_frame)

        with contextlib.suppress(RuntimeError):
            self._loop.call_soon_threadsafe(_put)

    async def _sender_loop(self) -> None:
        while not self._stop:
            frame = await self._send_queue.get()
            await self._send_encrypted(frame)

    async def _ping_loop(self) -> None:
        await asyncio.sleep(0.4)
        while not self._stop:
            token = os.urandom(8)
            self._ping_ts[token] = time.perf_counter()
            self.enqueue(encode_frame(MsgType.PING, token))
            await asyncio.sleep(1.5)

    async def _receiver_loop(self) -> None:
        while not self._stop:
            raw = await self._recv_decrypted()
            mtype, payload = decode_frame(raw)

            if mtype == MsgType.VIDEO_FRAME:
                is_key = len(raw) > 1 and (raw[1] & 1) == 1
                q = self.engine._ui_queue
                if self._drop_ui_until_key:
                    if not is_key:
                        continue
                    self._drop_ui_until_key = False
                elif not is_key and q is not None and q.qsize() >= 18:
                    self._drop_ui_until_key = True
                    now = time.monotonic()
                    if now - self._last_ui_key_req > 0.25:
                        self._last_ui_key_req = now
                        self.enqueue(encode_frame(MsgType.REQUEST_KEYFRAME))
                    continue
                self.engine.emit_ui_binary(raw)
            elif mtype == MsgType.IMAGE_FRAME:
                q = self.engine._ui_queue
                if q is not None and q.qsize() >= 3:
                    continue
                self.engine.emit_ui_binary(raw)
            elif mtype in (MsgType.AUDIO_FRAME, MsgType.CURSOR_UPDATE):
                # Hot path: forward raw binary frame straight to local WebView2 WS
                self.engine.emit_ui_binary(raw)
            elif mtype == MsgType.PONG:
                t0 = self._ping_ts.pop(payload, None)
                if t0 is not None:
                    rtt_ms = round((time.perf_counter() - t0) * 1000.0, 1)
                    self.engine.emit_ui({"type": "rtt_update", "rtt_ms": rtt_ms})
            elif mtype == MsgType.VIDEO_CONFIG:
                cfg = decode_json_payload(payload)
                self.engine.emit_ui({"type": "video_config", **cfg})
            elif mtype == MsgType.AUDIO_CONFIG:
                cfg = decode_json_payload(payload)
                self.engine.emit_ui({"type": "audio_config", **cfg})
            elif mtype == MsgType.HOST_STATS:
                stats = decode_json_payload(payload)
                self.engine.emit_ui({"type": "host_stats", **stats})
            elif mtype == MsgType.CLIPBOARD_TEXT:
                data = decode_json_payload(payload)
                txt = str(data.get("text", ""))
                if self._clipboard:
                    self._clipboard.set_remote_text(txt)
                self.engine.emit_ui({"type": "clipboard_remote", "text": txt})
            elif mtype == MsgType.CHAT_MESSAGE:
                data = decode_json_payload(payload)
                self.engine.emit_ui(
                    {
                        "type": "chat_message",
                        "sender": self.remote_name,
                        "from_self": False,
                        "text": str(data.get("text", "")),
                        "ts": time.time(),
                    }
                )
            elif mtype == MsgType.FILE_LIST_RESP:
                data = decode_json_payload(payload)
                self.engine.emit_ui({"type": "file_list_remote", **data})
            elif mtype == MsgType.FILE_UPLOAD_START:
                data = decode_json_payload(payload)
                tid = str(data["transfer_id"])
                dest = self._files.start_receive(tid, str(data["filename"]), int(data.get("size", 0)))
                self.engine.emit_ui(
                    {
                        "type": "file_progress",
                        "direction": "download",
                        "transfer_id": tid,
                        "filename": dest.name,
                        "received": 0,
                        "total": int(data.get("size", 0)),
                        "done": False,
                        "path": str(dest),
                    }
                )
            elif mtype == MsgType.FILE_CHUNK:
                tid, chunk = self._files.unpack_chunk(payload)
                tr = self._files.write_chunk(tid, chunk)
                if tr:
                    self.engine.emit_ui(
                        {
                            "type": "file_progress",
                            "direction": "download",
                            "transfer_id": tid,
                            "filename": tr.filename,
                            "received": tr.received,
                            "total": tr.total_size,
                            "done": False,
                            "path": str(tr.dest_path),
                        }
                    )
            elif mtype == MsgType.FILE_DONE:
                data = decode_json_payload(payload)
                tid = str(data["transfer_id"])
                tr = self._files.finish_receive(tid)
                self.engine.emit_ui(
                    {
                        "type": "file_progress",
                        "direction": "download",
                        "transfer_id": tid,
                        "filename": tr.filename if tr else str(data.get("filename", "")),
                        "received": tr.received if tr else int(data.get("size", 0)),
                        "total": tr.total_size if tr else int(data.get("size", 0)),
                        "done": True,
                        "path": str(tr.dest_path) if tr else str(get_default_receive_dir()),
                    }
                )
            elif mtype == MsgType.FILE_ERROR:
                data = decode_json_payload(payload)
                self.engine.emit_ui({"type": "file_error", **data})
            elif mtype == MsgType.SESSION_CLOSE:
                break

    async def upload_bytes(self, filename: str, content: bytes, dest_dir: str = "") -> str:
        tid = FileTransferManager.new_transfer_id()
        total = len(content)
        self.enqueue(
            encode_json_frame(
                MsgType.FILE_UPLOAD_START,
                {"transfer_id": tid, "filename": filename, "size": total, "dest_dir": dest_dir},
            )
        )
        sent = 0
        for off in range(0, total, CHUNK_SIZE):
            if self._stop:
                break
            chunk = content[off : off + CHUNK_SIZE]
            self.enqueue(encode_frame(MsgType.FILE_CHUNK, FileTransferManager.pack_chunk(tid, chunk)))
            sent += len(chunk)
            self.engine.emit_ui(
                {
                    "type": "file_progress",
                    "direction": "upload",
                    "transfer_id": tid,
                    "filename": filename,
                    "received": sent,
                    "total": total,
                    "done": False,
                }
            )
            await asyncio.sleep(0.001)
        self.enqueue(encode_json_frame(MsgType.FILE_DONE, {"transfer_id": tid, "filename": filename, "size": total}))
        self.engine.emit_ui(
            {
                "type": "file_progress",
                "direction": "upload",
                "transfer_id": tid,
                "filename": filename,
                "received": sent,
                "total": total,
                "done": True,
            }
        )
        return tid

    async def upload_local_file(self, local_path: str, dest_dir: str = "") -> str:
        p = Path(local_path)
        if not p.exists() or not p.is_file():
            raise FileNotFoundError(f"Local file not found: {local_path}")
        tid = FileTransferManager.new_transfer_id()
        total = p.stat().st_size
        self.enqueue(
            encode_json_frame(
                MsgType.FILE_UPLOAD_START,
                {"transfer_id": tid, "filename": p.name, "size": total, "dest_dir": dest_dir},
            )
        )
        sent = 0
        with open(p, "rb") as fh:
            while not self._stop:
                chunk = fh.read(CHUNK_SIZE)
                if not chunk:
                    break
                self.enqueue(encode_frame(MsgType.FILE_CHUNK, FileTransferManager.pack_chunk(tid, chunk)))
                sent += len(chunk)
                self.engine.emit_ui(
                    {
                        "type": "file_progress",
                        "direction": "upload",
                        "transfer_id": tid,
                        "filename": p.name,
                        "received": sent,
                        "total": total,
                        "done": False,
                    }
                )
                await asyncio.sleep(0.001)
        self.enqueue(encode_json_frame(MsgType.FILE_DONE, {"transfer_id": tid, "filename": p.name, "size": total}))
        self.engine.emit_ui(
            {
                "type": "file_progress",
                "direction": "upload",
                "transfer_id": tid,
                "filename": p.name,
                "received": sent,
                "total": total,
                "done": True,
            }
        )
        return tid

    async def close(self) -> None:
        if self._stop:
            return
        self._stop = True
        if self._auth_fut and not self._auth_fut.done():
            self._auth_fut.set_exception(ConnectionError("Session cancelled"))
        with contextlib.suppress(Exception):
            await self._send_encrypted(encode_frame(MsgType.SESSION_CLOSE))
        for t in self._tasks:
            t.cancel()
        if self._clipboard:
            self._clipboard.stop()
        self._files.close_all()
        await self.transport.close()
        self.engine.emit_ui({"type": "session_closed"})


class SwiftDeskEngine:
    """Top-level desktop engine coordinating host sessions, viewer sessions, discovery, and UI bridge."""

    def __init__(self, data_dir: Path | None = None, headless: bool = False) -> None:
        self.config_store = ConfigStore(data_dir=data_dir)
        self.headless = headless
        self._ui_sock, self.ui_port = bind_free_socket(19830)
        self._uvicorn_server: uvicorn.Server | None = None
        self.loop: asyncio.AbstractEventLoop | None = None
        self._loop_thread: threading.Thread | None = None
        self._ready = threading.Event()

        self.discovery: LanDiscoveryService | None = None
        self.network: NetworkNode | None = None
        self.relay_thread: threading.Thread | None = None
        self.local_relay_running = False
        self.local_relay_port = 8765
        self._effective_relay_url = self.config_store.config.relay_url
        self.internet_tunnel = InternetTunnelManager(on_status=self._on_internet_tunnel_status)
        self._internet_status: dict[str, Any] = {"state": "off", "detail": "", "wss_url": ""}

        self.active_viewer: ViewerSession | None = None
        self._connect_task: asyncio.Task[None] | None = None
        self.active_hosts: dict[str, HostSession] = {}
        self._pending_approvals: dict[str, asyncio.Future[dict[str, Any]]] = {}
        self._ui_sockets: set[WebSocket] = set()
        self._ui_queue: asyncio.Queue[tuple[bool, bytes | str]] | None = None
        self._nearby_cache: list[dict[str, Any]] = []
        self._relay_status: tuple[bool, str] = (False, "Connecting...")
        self.window: Any = None  # PyWebView window reference if running in desktop mode

    def start(self) -> int:
        """Start embedded relay (if needed), asyncio engine, and FastAPI UI server."""
        self._maybe_start_embedded_relay()
        self._loop_thread = threading.Thread(target=self._run_loop, daemon=True, name="swiftdesk-engine")
        self._loop_thread.start()
        self._ready.wait(timeout=10.0)
        return self.ui_port

    def _maybe_start_embedded_relay(self) -> None:
        cfg = self.config_store.config
        url = (cfg.relay_url or "").strip()
        lower_url = url.lower()
        self._effective_relay_url = url
        is_local_target = (not lower_url) or ("127.0.0.1" in lower_url) or ("localhost" in lower_url)
        needs_local = cfg.auto_start_local_relay and (is_local_target or cfg.internet_wireless_enabled)
        if not needs_local:
            return
        preferred_port = 8765
        if is_local_target and ":" in lower_url.rsplit("/", 1)[-1]:
            port_str = lower_url.rsplit(":", 1)[-1].split("/", 1)[0]
            if port_str.isdigit():
                preferred_port = int(port_str)
        free_port = find_free_port(preferred_port, host="0.0.0.0")
        self.local_relay_port = free_port
        self.local_relay_running = True
        if is_local_target:
            self._effective_relay_url = f"ws://127.0.0.1:{free_port}"
        self.relay_thread = threading.Thread(
            target=run_relay_server,
            kwargs={"host": "0.0.0.0", "port": free_port},
            daemon=True,
            name="embedded-relay",
        )
        self.relay_thread.start()
        # Wait up to 3s for local relay socket to accept connections before NetworkNode connects
        deadline = time.monotonic() + 3.0
        while time.monotonic() < deadline:
            if _is_port_open("127.0.0.1", free_port):
                break
            time.sleep(0.05)

    def _run_loop(self) -> None:
        self.loop = asyncio.new_event_loop()
        asyncio.set_event_loop(self.loop)
        self._ui_queue = asyncio.Queue(maxsize=512)
        self.loop.run_until_complete(self._async_main())

    async def _async_main(self) -> None:
        cfg = self.config_store.config
        self.network = NetworkNode(
            desk_id=cfg.desk_id,
            device_name=cfg.device_name,
            preferred_port=cfg.listen_port,
            relay_url=self._effective_relay_url,
            on_incoming_transport=self._handle_incoming_transport,
            on_relay_status=self._on_relay_status,
        )
        bound_port = await self.network.start()

        self.discovery = LanDiscoveryService(
            desk_id=cfg.desk_id,
            device_name=cfg.device_name,
            listen_port=bound_port,
            discovery_port=cfg.discovery_port,
        )
        self.discovery.start(on_change=self._on_nearby_change)
        if cfg.internet_wireless_enabled and not self.headless:
            self.internet_tunnel.start(self.local_relay_port)

        broadcaster = asyncio.create_task(self._ui_broadcast_loop())
        app = self._build_fastapi_app()
        config = uvicorn.Config(app, host="127.0.0.1", port=self.ui_port, log_level="warning", ws="wsproto")
        server = uvicorn.Server(config)
        self._uvicorn_server = server
        self._ready.set()
        try:
            await server.serve(sockets=[self._ui_sock])
        finally:
            broadcaster.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await broadcaster
            await self.shutdown()

    def stop(self) -> None:
        if self._uvicorn_server:
            self._uvicorn_server.should_exit = True
        if self.loop and self.loop.is_running():
            # Ensure shutdown runs cleanly before thread exit
            pass
        if self._loop_thread and self._loop_thread.is_alive():
            self._loop_thread.join(timeout=2.5)
        with contextlib.suppress(Exception):
            self._ui_sock.close()

    async def shutdown(self) -> None:
        self.internet_tunnel.stop_quiet()
        if self.discovery:
            self.discovery.stop()
        if self.active_viewer:
            await self.active_viewer.close()
        for hs in list(self.active_hosts.values()):
            await hs.close()
        if self.network:
            await self.network.stop()

    def _on_relay_status(self, connected: bool, detail: str) -> None:
        self._relay_status = (connected, detail)
        self.emit_ui({"type": "relay_status", "connected": connected, "detail": detail})

    def _on_internet_tunnel_status(self, info: dict[str, Any]) -> None:
        self._internet_status = info
        wss = info.get("wss_url", "")
        if info.get("state") == "ready" and wss and self.network:
            if self.loop and self.loop.is_running():
                self.loop.call_soon_threadsafe(self.network.set_public_relay_wss, wss)
        elif info.get("state") == "off" and self.network:
            if self.loop and self.loop.is_running():
                self.loop.call_soon_threadsafe(self.network.set_public_relay_wss, "")
        self.emit_ui(info)

    def _on_nearby_change(self, items: list[NearbyDesk]) -> None:
        self._nearby_cache = [
            {
                "desk_id": item.desk_id,
                "formatted_id": format_desk_id(item.desk_id),
                "device_name": item.device_name,
                "ip": item.ip,
                "port": item.port,
            }
            for item in items
        ]
        self.emit_ui({"type": "nearby_desks", "items": self._nearby_cache})

    async def _handle_incoming_transport(self, transport: TransportChannel) -> None:
        hs = HostSession(
            transport=transport,
            config_store=self.config_store,
            on_approval_needed=self._await_user_approval,
            on_event=self._on_host_event,
            session_registry=self.active_hosts,
        )
        sid = hs.session_id
        self.active_hosts[sid] = hs
        try:
            await hs.run()
        finally:
            if self.active_hosts.get(sid) is hs:
                self.active_hosts.pop(sid, None)

    async def _await_user_approval(self, req: IncomingRequestInfo) -> dict[str, Any]:
        assert self.loop is not None
        fut = self.loop.create_future()
        self._pending_approvals[req.request_id] = fut
        self.emit_ui(
            {
                "type": "incoming_request",
                "request_id": req.request_id,
                "client_id": req.client_id,
                "formatted_id": format_desk_id(req.client_id),
                "client_name": req.client_name,
                "transport": req.transport_kind,
                "fingerprint": req.fingerprint,
                "permissions": {
                    "allow_input": req.default_permissions.allow_input,
                    "allow_clipboard": req.default_permissions.allow_clipboard,
                    "allow_audio": req.default_permissions.allow_audio,
                    "allow_files": req.default_permissions.allow_files,
                },
            }
        )
        # Bring window to front if minimized
        if self.window is not None:
            with contextlib.suppress(Exception):
                self.window.restore()
        try:
            return await asyncio.wait_for(fut, timeout=35.0)
        except asyncio.TimeoutError:
            self.emit_ui({"type": "incoming_request_expired", "request_id": req.request_id})
            return {"accepted": False}
        finally:
            self._pending_approvals.pop(req.request_id, None)

    def _on_host_event(self, ev: dict[str, Any]) -> None:
        self.emit_ui(ev)

    def emit_ui(self, payload: dict[str, Any]) -> None:
        self._enqueue_ui(False, json.dumps(payload, separators=(",", ":")))

    def emit_ui_binary(self, data: bytes) -> None:
        self._enqueue_ui(True, data)

    def _enqueue_ui(self, is_bin: bool, data: bytes | str) -> None:
        if self.loop is None or self._ui_queue is None:
            return

        def _put() -> None:
            assert self._ui_queue is not None
            if self._ui_queue.full():
                with contextlib.suppress(asyncio.QueueEmpty):
                    self._ui_queue.get_nowait()
            with contextlib.suppress(asyncio.QueueFull):
                self._ui_queue.put_nowait((is_bin, data))

        with contextlib.suppress(RuntimeError):
            self.loop.call_soon_threadsafe(_put)

    async def _ui_broadcast_loop(self) -> None:
        assert self._ui_queue is not None
        while True:
            is_bin, data = await self._ui_queue.get()
            dead: list[WebSocket] = []
            for ws in list(self._ui_sockets):
                try:
                    if is_bin:
                        await ws.send_bytes(data)  # type: ignore[arg-type]
                    else:
                        await ws.send_text(data)  # type: ignore[arg-type]
                except Exception:
                    dead.append(ws)
            for ws in dead:
                self._ui_sockets.discard(ws)

    def serialize_saved_desks(self) -> list[dict[str, Any]]:
        return [
            {
                "target": d.target,
                "formatted_target": format_desk_id(d.target),
                "alias": d.alias or format_desk_id(d.target),
                "favorite": d.favorite,
                "last_connected": d.last_connected,
                "preset": d.preset,
            }
            for d in self.config_store.config.saved_desks
        ]

    def serialize_state(self) -> dict[str, Any]:
        cfg = self.config_store.config
        return {
            "type": "state_snapshot",
            "desk_id": cfg.desk_id,
            "formatted_id": format_desk_id(cfg.desk_id),
            "device_name": cfg.device_name,
            "lan_ips": get_local_lan_ips(),
            "listen_port": self.network.bound_port if self.network else cfg.listen_port,
            "relay_url": cfg.relay_url,
            "relay_connected": self._relay_status[0],
            "relay_detail": self._relay_status[1],
            "local_relay_running": self.local_relay_running,
            "auto_start_local_relay": cfg.auto_start_local_relay,
            "internet_wireless_enabled": cfg.internet_wireless_enabled,
            "internet_tunnel_status": self._internet_status,
            "unattended_enabled": cfg.unattended_enabled,
            "require_approval": cfg.require_approval,
            "default_preset": cfg.default_preset,
            "theme": cfg.theme,
            "hardware_encoder": cfg.hardware_encoder,
            "permissions": {
                "allow_input": cfg.permissions.allow_input,
                "allow_clipboard": cfg.permissions.allow_clipboard,
                "allow_audio": cfg.permissions.allow_audio,
                "allow_files": cfg.permissions.allow_files,
            },
            "saved_desks": self.serialize_saved_desks(),
            "nearby_desks": self._nearby_cache,
            "active_hosts": [
                {
                    "session_id": hs.session_id,
                    "client_name": hs.client_name,
                    "client_id": hs.client_id,
                    "transport": hs.transport.kind,
                    "fingerprint": hs.cipher.fingerprint,
                }
                for hs in self.active_hosts.values()
                if hs.cipher.active
            ],
        }

    def _build_fastapi_app(self) -> FastAPI:
        app = FastAPI(title="SwiftDesk Local UI Bridge")

        @app.middleware("http")
        async def disable_static_cache(request: Request, call_next: Any) -> Response:
            resp = await call_next(request)
            if request.url.path == "/" or request.url.path.startswith("/static"):
                resp.headers["Cache-Control"] = "no-store, no-cache, must-revalidate, max-age=0"
                resp.headers["Pragma"] = "no-cache"
            return resp

        app.mount("/static", StaticFiles(directory=str(UI_DIR)), name="static")

        @app.get("/")
        async def root() -> FileResponse:
            return FileResponse(str(UI_DIR / "index.html"))

        @app.get("/favicon.ico")
        async def favicon() -> Response:
            return Response(status_code=204)

        @app.get("/api/state")
        async def api_state() -> JSONResponse:
            return JSONResponse(self.serialize_state())

        @app.get("/api/local-files")
        async def api_local_files(path: str = "") -> JSONResponse:
            try:
                return JSONResponse(list_directory(path))
            except Exception as exc:
                return JSONResponse({"error": str(exc)}, status_code=400)

        @app.post("/api/upload-file")
        async def api_upload_file(file: UploadFile = File(...), dest_dir: str = Form("")) -> JSONResponse:
            if not self.active_viewer:
                return JSONResponse({"error": "No active remote session"}, status_code=400)
            content = await file.read()
            tid = await self.active_viewer.upload_bytes(file.filename or "upload.bin", content, dest_dir)
            return JSONResponse({"ok": True, "transfer_id": tid})

        @app.websocket("/local-ws")
        async def local_ws(ws: WebSocket) -> None:
            await ws.accept()
            self._ui_sockets.add(ws)
            await ws.send_text(json.dumps(self.serialize_state()))
            try:
                while True:
                    msg = await ws.receive()
                    if msg["type"] == "websocket.disconnect":
                        break
                    if msg.get("bytes") is not None:
                        # Direct binary input forwarding (mouse move, button, wheel, key)
                        if self.active_viewer:
                            self.active_viewer.enqueue(bytes(msg["bytes"]))
                    elif msg.get("text") is not None:
                        cmd = json.loads(msg["text"])
                        await self._handle_ui_command(cmd)
            except WebSocketDisconnect:
                pass
            except Exception:
                pass
            finally:
                self._ui_sockets.discard(ws)

        return app

    async def _handle_ui_command(self, cmd: dict[str, Any]) -> None:
        action = cmd.get("action")

        if action == "connect":
            target = normalize_desk_target(str(cmd.get("target", "")))
            preset = str(cmd.get("preset", self.config_store.config.default_preset))
            view_only = bool(cmd.get("view_only", False))
            if self._connect_task and not self._connect_task.done():
                self._connect_task.cancel()
            self._connect_task = asyncio.create_task(self._start_viewer_session(target, preset, view_only))

        elif action == "submit_password":
            if self.active_viewer:
                self.active_viewer.provide_password(str(cmd.get("password", "")))

        elif action == "disconnect":
            if self._connect_task and not self._connect_task.done():
                self._connect_task.cancel()
            if self.active_viewer:
                await self.active_viewer.close()
                self.active_viewer = None

        elif action == "respond_incoming":
            req_id = str(cmd.get("request_id", ""))
            fut = self._pending_approvals.get(req_id)
            if fut and not fut.done():
                fut.set_result(
                    {
                        "accepted": bool(cmd.get("accepted", False)),
                        "allow_input": bool(cmd.get("allow_input", True)),
                        "allow_clipboard": bool(cmd.get("allow_clipboard", True)),
                        "allow_audio": bool(cmd.get("allow_audio", True)),
                        "allow_files": bool(cmd.get("allow_files", True)),
                    }
                )

        elif action == "end_host_session":
            sid = str(cmd.get("session_id", ""))
            hs = self.active_hosts.get(sid)
            if hs:
                await hs.close()

        elif action == "set_quality":
            if self.active_viewer:
                self.active_viewer.enqueue(
                    encode_json_frame(MsgType.SET_QUALITY, {"preset": str(cmd.get("preset", "ultra"))})
                )

        elif action == "set_monitor":
            if self.active_viewer:
                self.active_viewer.enqueue(
                    encode_json_frame(MsgType.SET_MONITOR, {"monitor_index": int(cmd.get("monitor_index", 0))})
                )

        elif action == "toggle_audio":
            if self.active_viewer:
                self.active_viewer.enqueue(
                    encode_json_frame(MsgType.TOGGLE_AUDIO, {"enabled": bool(cmd.get("enabled", False))})
                )

        elif action == "special_action":
            if self.active_viewer:
                self.active_viewer.enqueue(
                    encode_json_frame(MsgType.SPECIAL_ACTION, {"action": str(cmd.get("name", ""))})
                )

        elif action == "request_keyframe":
            if self.active_viewer:
                self.active_viewer.enqueue(encode_frame(MsgType.REQUEST_KEYFRAME))

        elif action == "chat_send":
            text = str(cmd.get("text", "")).strip()
            if not text:
                return
            if self.active_viewer:
                self.active_viewer.enqueue(encode_json_frame(MsgType.CHAT_MESSAGE, {"text": text}))
                self.emit_ui(
                    {
                        "type": "chat_message",
                        "sender": self.config_store.config.device_name,
                        "from_self": True,
                        "text": text,
                        "ts": time.time(),
                    }
                )
            elif self.active_hosts:
                for hs in self.active_hosts.values():
                    hs.send_chat(text)
                self.emit_ui(
                    {
                        "type": "chat_message",
                        "sender": self.config_store.config.device_name,
                        "from_self": True,
                        "text": text,
                        "ts": time.time(),
                    }
                )

        elif action == "clipboard_send":
            if self.active_viewer:
                self.active_viewer.enqueue(
                    encode_json_frame(MsgType.CLIPBOARD_TEXT, {"text": str(cmd.get("text", ""))})
                )

        elif action == "file_list_remote":
            if self.active_viewer:
                self.active_viewer.enqueue(
                    encode_json_frame(
                        MsgType.FILE_LIST_REQ,
                        {"req_id": str(cmd.get("req_id", "1")), "path": str(cmd.get("path", ""))},
                    )
                )

        elif action == "file_download_remote":
            if self.active_viewer:
                tid = FileTransferManager.new_transfer_id()
                self.active_viewer.enqueue(
                    encode_json_frame(
                        MsgType.FILE_DOWNLOAD_REQ,
                        {"transfer_id": tid, "path": str(cmd.get("path", ""))},
                    )
                )

        elif action == "file_upload_local":
            if self.active_viewer:
                try:
                    await self.active_viewer.upload_local_file(
                        str(cmd.get("local_path", "")),
                        str(cmd.get("dest_dir", "")),
                    )
                except Exception as exc:
                    self.emit_ui({"type": "file_error", "error": str(exc)})

        elif action == "toggle_internet_wireless":
            enable = bool(cmd.get("enabled", True))
            self.config_store.config.internet_wireless_enabled = enable
            self.config_store.save()
            if enable:
                self._maybe_start_embedded_relay()
                self.internet_tunnel.start(self.local_relay_port)
            else:
                self.internet_tunnel.stop()

        elif action == "save_settings":
            cfg = self.config_store.config
            if "device_name" in cmd and str(cmd["device_name"]).strip():
                cfg.device_name = str(cmd["device_name"]).strip()
            if "relay_url" in cmd:
                cfg.relay_url = str(cmd["relay_url"]).strip()
                if self.network:
                    self.network.set_relay_url(cfg.relay_url)
            if "auto_start_local_relay" in cmd:
                cfg.auto_start_local_relay = bool(cmd["auto_start_local_relay"])
            if "require_approval" in cmd:
                cfg.require_approval = bool(cmd["require_approval"])
            if "default_preset" in cmd:
                cfg.default_preset = str(cmd["default_preset"])
            if "theme" in cmd:
                cfg.theme = str(cmd["theme"])
            if "hardware_encoder" in cmd:
                cfg.hardware_encoder = bool(cmd["hardware_encoder"])
            if "unattended_password" in cmd:
                pwd = str(cmd["unattended_password"])
                if pwd == "__CLEAR__":
                    cfg.set_unattended_password("")
                elif pwd:
                    cfg.set_unattended_password(pwd)
            if "permissions" in cmd and isinstance(cmd["permissions"], dict):
                p = cmd["permissions"]
                cfg.permissions.allow_input = bool(p.get("allow_input", cfg.permissions.allow_input))
                cfg.permissions.allow_clipboard = bool(p.get("allow_clipboard", cfg.permissions.allow_clipboard))
                cfg.permissions.allow_audio = bool(p.get("allow_audio", cfg.permissions.allow_audio))
                cfg.permissions.allow_files = bool(p.get("allow_files", cfg.permissions.allow_files))
            self.config_store.save()
            self.emit_ui(self.serialize_state())

        elif action == "toggle_favorite":
            self.config_store.config.toggle_favorite(str(cmd.get("target", "")))
            self.config_store.save()
            self.emit_ui({"type": "saved_desks", "items": self.serialize_saved_desks()})

        elif action == "remove_saved":
            self.config_store.config.remove_saved_desk(str(cmd.get("target", "")))
            self.config_store.save()
            self.emit_ui({"type": "saved_desks", "items": self.serialize_saved_desks()})

    async def _start_viewer_session(self, target: str, preset: str, view_only: bool) -> None:
        if not target:
            self.emit_ui({"type": "session_error", "error": "Please enter a 9-digit Desk ID or IP address."})
            return
        if self.active_viewer:
            await self.active_viewer.close()
            self.active_viewer = None

        self.emit_ui(
            {
                "type": "session_connecting",
                "target": target,
                "remote_name": format_desk_id(target),
                "status": "Probing direct LAN, P2P, and relay routes...",
            }
        )
        try:
            assert self.network is not None
            transport = await self.network.connect_to_target(target)
            vs = ViewerSession(target, transport, self, preset=preset, view_only=view_only)
            self.active_viewer = vs
            await vs.start()
        except asyncio.CancelledError:
            self.emit_ui({"type": "session_closed"})
        except Exception as exc:
            self.emit_ui({"type": "session_error", "error": str(exc)})
        finally:
            if self.active_viewer:
                await self.active_viewer.close()
                self.active_viewer = None
