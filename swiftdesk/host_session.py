"""Host-side remote desktop session controller with 35s disconnect-resume survival."""

from __future__ import annotations

import asyncio
import base64
import contextlib
import hmac
import secrets
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Awaitable, Callable

from .audio import WasapiLoopbackCapturer
from .capture import ScreenCapturer, enumerate_monitors, get_cursor_state
from .clipboard_sync import ClipboardSync
from .config import ConfigStore, PermissionsConfig
from .crypto_utils import E2EECipher
from .encoder import H264Encoder
from .file_transfer import CHUNK_SIZE, FileTransferManager, list_directory
from .input_injector import InputInjector
from .network import TransportChannel
from .protocol import (
    MsgType,
    decode_frame,
    decode_json_payload,
    encode_frame,
    encode_json_frame,
    pack_audio_frame,
    pack_cursor_update,
    pack_video_frame,
    unpack_frame_ack,
    unpack_key_event,
    unpack_mouse_button,
    unpack_mouse_move,
    unpack_mouse_wheel,
)

RESUME_GRACE_SEC = 35.0


@dataclass
class IncomingRequestInfo:
    request_id: str
    client_id: str
    client_name: str
    transport_kind: str
    fingerprint: str
    default_permissions: PermissionsConfig


class HostSession:
    """Serves a remote viewer over an E2EE TransportChannel and survives 1-35s network breaks."""

    def __init__(
        self,
        transport: TransportChannel,
        config_store: ConfigStore,
        on_approval_needed: Callable[[IncomingRequestInfo], Awaitable[dict[str, Any]]],
        on_event: Callable[[dict[str, Any]], None],
        session_registry: dict[str, "HostSession"] | None = None,
    ) -> None:
        self.transport = transport
        self.config_store = config_store
        self.on_approval_needed = on_approval_needed
        self.on_event = on_event
        self.session_registry = session_registry

        self.cipher = E2EECipher()
        self.session_id = secrets.token_hex(8)
        self.resume_token = secrets.token_urlsafe(24)
        self.client_name = "Remote User"
        self.client_id = ""
        self.view_only = False
        self.perms = PermissionsConfig(
            allow_input=config_store.config.permissions.allow_input,
            allow_clipboard=config_store.config.permissions.allow_clipboard,
            allow_audio=config_store.config.permissions.allow_audio,
            allow_files=config_store.config.permissions.allow_files,
        )

        self._loop: asyncio.AbstractEventLoop | None = None
        self._send_queue: asyncio.Queue[bytes] = asyncio.Queue(maxsize=128)
        self._stop = False
        self._paused = False
        self._resume_event: asyncio.Event | None = None
        self._active_release_event: asyncio.Event | None = None
        self._force_keyframe = True
        self._preset_name = config_store.config.default_preset
        self._monitor_index = 0
        self._audio_enabled = False

        self._capturer: ScreenCapturer | None = None
        self._encoder: H264Encoder | None = None
        self._injector: InputInjector | None = None
        self._audio: WasapiLoopbackCapturer | None = None
        self._clipboard: ClipboardSync | None = None
        self._files = FileTransferManager()
        self._media_thread: threading.Thread | None = None
        self._media_lock = threading.Lock()
        self._fps_counter = 0
        self._last_fps_ts = time.perf_counter()
        self._peer_cap_fps = 60
        self._peer_rendered_fps = 60
        self._peer_queue_depth = 0

    async def run(self) -> None:
        self._loop = asyncio.get_running_loop()
        self._resume_event = asyncio.Event()
        handed_over = False
        release_event: asyncio.Event | None = None
        try:
            kind, release_event = await self._perform_handshake()
            if kind == "resumed":
                handed_over = True
                if release_event is not None:
                    await release_event.wait()
                return
            if kind != "started":
                return
            if self.session_registry is not None:
                self.session_registry[self.session_id] = self
            await self._run_session_with_resume()
        except Exception:
            pass
        finally:
            if not handed_over:
                if self.session_registry is not None and self.session_registry.get(self.session_id) is self:
                    self.session_registry.pop(self.session_id, None)
                await self.close()

    async def attach_resumed_transport(
        self, new_transport: TransportChannel, release_event: asyncio.Event
    ) -> None:
        old = self.transport
        old_rel = self._active_release_event
        self.transport = new_transport
        self._active_release_event = release_event
        with contextlib.suppress(Exception):
            await old.close()
        if old_rel is not None:
            old_rel.set()
        self._force_keyframe = True
        if self._resume_event:
            self._resume_event.set()
        self.on_event(
            {
                "type": "host_session_resumed",
                "session_id": self.session_id,
                "client_name": self.client_name,
                "transport": new_transport.kind,
            }
        )

    async def _send_raw(self, raw_frame: bytes) -> None:
        data = self.cipher.encrypt(raw_frame) if self.cipher.active else raw_frame
        await self.transport.send(data)

    async def _recv_raw(self) -> tuple[int, bytes]:
        raw = await self.transport.recv()
        if self.cipher.active:
            raw = self.cipher.decrypt(raw)
        return decode_frame(raw)

    def _enqueue(self, raw_frame: bytes, droppable: bool = False) -> None:
        if self._loop is None or self._stop or self._paused:
            return

        def _put() -> None:
            if self._stop or self._paused:
                return
            if droppable and self._send_queue.qsize() > 24:
                return
            if self._send_queue.full():
                with contextlib.suppress(asyncio.QueueEmpty):
                    self._send_queue.get_nowait()
            with contextlib.suppress(asyncio.QueueFull):
                self._send_queue.put_nowait(raw_frame)

        with contextlib.suppress(RuntimeError):
            self._loop.call_soon_threadsafe(_put)

    async def _perform_handshake(self) -> tuple[str, asyncio.Event | None]:
        try:
            mtype, payload = await asyncio.wait_for(self._recv_raw(), timeout=8.0)
        except Exception:
            return "failed", None

        if mtype == MsgType.HELLO_RESUME:
            info = decode_json_payload(payload)
            sid = str(info.get("session_id", ""))
            rtok = str(info.get("resume_token", ""))
            existing = self.session_registry.get(sid) if self.session_registry is not None else None
            if existing is not None and hmac.compare_digest(existing.resume_token, rtok):
                # Reply encrypted using existing session's E2EE keys
                ack = encode_json_frame(MsgType.HELLO_RESUME_ACK, {"ok": True, "transport": self.transport.kind})
                await self.transport.send(existing.cipher.encrypt(ack))
                rel_ev = asyncio.Event()
                await existing.attach_resumed_transport(self.transport, rel_ev)
                return "resumed", rel_ev
            await self.transport.send(encode_json_frame(MsgType.HELLO_RESUME_ACK, {"ok": False}))
            return "failed", None

        if mtype != MsgType.HELLO:
            return "failed", None

        hello = decode_json_payload(payload)
        self.client_id = str(hello.get("client_id", ""))
        self.client_name = str(hello.get("device_name", self.client_id or "Remote Desk"))
        self.view_only = bool(hello.get("view_only", False))
        self._preset_name = str(hello.get("preset", self.config_store.config.default_preset))
        peer_pub = base64.b64decode(hello["pubkey"])

        fingerprint = self.cipher.derive_session_keys(peer_pub, is_initiator=False)

        cfg = self.config_store.config
        ack_frame = encode_json_frame(
            MsgType.HELLO_ACK,
            {
                "desk_id": cfg.desk_id,
                "device_name": cfg.device_name,
                "pubkey": base64.b64encode(self.cipher.public_bytes).decode("ascii"),
                "unattended_available": bool(cfg.unattended_enabled and cfg.unattended_password_hash),
                "require_approval": cfg.require_approval,
                "transport": self.transport.kind,
            },
        )
        await self.transport.send(ack_frame)

        mtype, payload = await asyncio.wait_for(self._recv_raw(), timeout=20.0)
        if mtype != MsgType.AUTH_RESPONSE:
            return "failed", None
        auth = decode_json_payload(payload)
        password = str(auth.get("password", ""))

        approved = False
        if password and cfg.check_unattended_password(password):
            approved = True
        elif not cfg.require_approval and not cfg.unattended_enabled:
            approved = True
        else:
            req = IncomingRequestInfo(
                request_id=self.session_id,
                client_id=self.client_id,
                client_name=self.client_name,
                transport_kind=self.transport.kind,
                fingerprint=fingerprint,
                default_permissions=self.perms,
            )
            decision = await self.on_approval_needed(req)
            approved = bool(decision.get("accepted", False))
            if approved:
                self.perms.allow_input = bool(decision.get("allow_input", self.perms.allow_input))
                self.perms.allow_clipboard = bool(decision.get("allow_clipboard", self.perms.allow_clipboard))
                self.perms.allow_audio = bool(decision.get("allow_audio", self.perms.allow_audio))
                self.perms.allow_files = bool(decision.get("allow_files", self.perms.allow_files))

        if self.view_only:
            self.perms.allow_input = False

        if not approved:
            await self._send_raw(
                encode_json_frame(
                    MsgType.AUTH_RESULT,
                    {"ok": False, "error": "Connection declined or invalid password."},
                )
            )
            return "failed", None

        monitors = enumerate_monitors()
        await self._send_raw(
            encode_json_frame(
                MsgType.AUTH_RESULT,
                {
                    "ok": True,
                    "session_id": self.session_id,
                    "resume_token": self.resume_token,
                    "fingerprint": fingerprint,
                    "transport": self.transport.kind,
                    "permissions": {
                        "allow_input": self.perms.allow_input,
                        "allow_clipboard": self.perms.allow_clipboard,
                        "allow_audio": self.perms.allow_audio,
                        "allow_files": self.perms.allow_files,
                    },
                    "monitors": [
                        {
                            "index": m.index,
                            "name": m.name,
                            "width": m.width,
                            "height": m.height,
                            "is_primary": m.is_primary,
                        }
                        for m in monitors
                    ],
                },
            )
        )
        self.on_event(
            {
                "type": "host_session_started",
                "session_id": self.session_id,
                "client_name": self.client_name,
                "client_id": self.client_id,
                "transport": self.transport.kind,
                "fingerprint": fingerprint,
                "permissions": {
                    "allow_input": self.perms.allow_input,
                    "allow_clipboard": self.perms.allow_clipboard,
                    "allow_audio": self.perms.allow_audio,
                    "allow_files": self.perms.allow_files,
                },
            }
        )
        return "started", None

    async def _run_session_with_resume(self) -> None:
        self._capturer = ScreenCapturer(self._monitor_index)
        mon = self._capturer.active_monitor
        self._injector = InputInjector(mon)
        self._encoder = H264Encoder(
            mon.width,
            mon.height,
            preset_name=self._preset_name,
            prefer_hardware=self.config_store.config.hardware_encoder,
        )

        self._send_video_config()

        if self.perms.allow_clipboard:
            self._clipboard = ClipboardSync(self._on_local_clipboard)
            self._clipboard.start()

        if self.perms.allow_audio:
            self._audio = WasapiLoopbackCapturer(self._on_audio_chunk)

        self._media_thread = threading.Thread(target=self._capture_encode_loop, daemon=True, name="host-media")
        self._media_thread.start()

        while not self._stop:
            cur_tr = self.transport
            sender = asyncio.create_task(self._sender_loop())
            receiver = asyncio.create_task(self._receiver_loop())
            explicit_close = False
            try:
                done, pending = await asyncio.wait({sender, receiver}, return_when=asyncio.FIRST_COMPLETED)
                for t in pending:
                    t.cancel()
                    with contextlib.suppress(asyncio.CancelledError, Exception):
                        await t
                for t in done:
                    if not t.cancelled():
                        exc = t.exception()
                        if t is receiver and exc is None:
                            explicit_close = True
            except asyncio.CancelledError:
                break

            if explicit_close or self._stop:
                break

            with contextlib.suppress(Exception):
                await cur_tr.close()

            if self.transport is cur_tr:
                # Peer hasn't reconnected yet: pause capture & wait up to RESUME_GRACE_SEC
                self._paused = True
                if self._injector:
                    self._injector.release_all()
                if self._resume_event:
                    self._resume_event.clear()
                self.on_event({"type": "host_session_paused", "session_id": self.session_id, "client_name": self.client_name})
                try:
                    assert self._resume_event is not None
                    await asyncio.wait_for(self._resume_event.wait(), timeout=RESUME_GRACE_SEC)
                except asyncio.TimeoutError:
                    break

            # Flush stale queued frames BEFORE unpausing capture/enqueue!
            while not self._send_queue.empty():
                with contextlib.suppress(asyncio.QueueEmpty):
                    self._send_queue.get_nowait()
            self._paused = False
            self._force_keyframe = True
            self._send_video_config()

    def _send_video_config(self) -> None:
        if not self._capturer or not self._encoder:
            return
        mon = self._capturer.active_monitor
        self._enqueue(
            encode_json_frame(
                MsgType.VIDEO_CONFIG,
                {
                    "codec": self._encoder.avc_codec_string,
                    "encoder_name": self._encoder.codec_name,
                    "capture_backend": self._capturer.backend_name,
                    "width": self._encoder.out_width,
                    "height": self._encoder.out_height,
                    "src_width": mon.width,
                    "src_height": mon.height,
                    "fps": self._encoder.preset.fps,
                    "preset": self._encoder.preset.name,
                    "monitor_index": self._monitor_index,
                },
            )
        )

    def _capture_encode_loop(self) -> None:
        last_cursor: tuple[float, float, int, bool] | None = None
        while not self._stop:
            if self._paused:
                time.sleep(0.05)
                continue
            with self._media_lock:
                capturer = self._capturer
                encoder = self._encoder
                if capturer is None or encoder is None:
                    break
                target_fps = min(encoder.preset.fps, self._peer_cap_fps)
                if self._peer_queue_depth >= 2:
                    target_fps = max(12, min(target_fps - 8, self._peer_rendered_fps or 24))
                elif self._send_queue.qsize() >= 10:
                    target_fps = max(12, target_fps // 2)
                frame_interval = 1.0 / max(10, target_fps)
                t_start = time.perf_counter()

                force = self._force_keyframe
                self._force_keyframe = False
                bgra = capturer.grab(force=force)
                if bgra is not None:
                    pkts = encoder.encode_bgra(bgra, force_keyframe=force)
                    ts_us = int(time.monotonic() * 1_000_000)
                    for is_key, nal, enc_us in pkts:
                        payload = pack_video_frame(
                            is_key,
                            ts_us,
                            encoder.out_width,
                            encoder.out_height,
                            enc_us,
                            nal,
                        )
                        self._enqueue(encode_frame(MsgType.VIDEO_FRAME, payload), droppable=not is_key)
                    self._fps_counter += 1

                cur = get_cursor_state(capturer.active_monitor)
                if cur != last_cursor:
                    last_cursor = cur
                    nx, ny, shape_id, visible = cur
                    if visible:
                        self._enqueue(
                            encode_frame(MsgType.CURSOR_UPDATE, pack_cursor_update(nx, ny, shape_id)),
                            droppable=True,
                        )

                now = time.perf_counter()
                if now - self._last_fps_ts >= 1.0:
                    fps = self._fps_counter / max(0.001, now - self._last_fps_ts)
                    self._fps_counter = 0
                    self._last_fps_ts = now
                    self._enqueue(
                        encode_json_frame(
                            MsgType.HOST_STATS,
                            {
                                "fps": round(fps, 1),
                                "encoder": encoder.codec_name,
                                "capture": capturer.backend_name,
                            },
                        ),
                        droppable=True,
                    )

            elapsed = time.perf_counter() - t_start
            sleep_for = frame_interval - elapsed
            if sleep_for > 0.001:
                time.sleep(sleep_for)

    def _on_local_clipboard(self, text: str) -> None:
        if self.perms.allow_clipboard and not self._stop:
            self._enqueue(encode_json_frame(MsgType.CLIPBOARD_TEXT, {"text": text}))

    def _on_audio_chunk(self, sr: int, ch: int, pcm: bytes) -> None:
        if self.perms.allow_audio and self._audio_enabled and not self._stop:
            ts_us = int(time.monotonic() * 1_000_000)
            self._enqueue(encode_frame(MsgType.AUDIO_FRAME, pack_audio_frame(ts_us, sr, ch, pcm)), droppable=True)

    async def _sender_loop(self) -> None:
        while not self._stop and not self._paused:
            frame = await self._send_queue.get()
            await self._send_raw(frame)

    async def _receiver_loop(self) -> None:
        while not self._stop and not self._paused:
            mtype, payload = await self._recv_raw()
            if mtype == MsgType.SESSION_CLOSE:
                return
            elif mtype == MsgType.PING:
                self._enqueue(encode_frame(MsgType.PONG, payload))
            elif mtype == MsgType.FRAME_ACK and len(payload) >= 5:
                rfps, cfps, qd, _ = unpack_frame_ack(payload)
                self._peer_rendered_fps = rfps
                self._peer_cap_fps = max(12, min(60, cfps))
                self._peer_queue_depth = qd
            elif mtype == MsgType.REQUEST_KEYFRAME:
                self._force_keyframe = True
            elif mtype == MsgType.MOUSE_MOVE and self.perms.allow_input and self._injector:
                nx, ny = unpack_mouse_move(payload)
                self._injector.move_mouse(nx, ny)
            elif mtype == MsgType.MOUSE_BUTTON and self.perms.allow_input and self._injector:
                btn, down, nx, ny = unpack_mouse_button(payload)
                self._injector.mouse_button(btn, down, nx, ny)
            elif mtype == MsgType.MOUSE_WHEEL and self.perms.allow_input and self._injector:
                dx, dy, nx, ny = unpack_mouse_wheel(payload)
                self._injector.mouse_wheel(dx, dy, nx, ny)
            elif mtype == MsgType.KEY_EVENT and self.perms.allow_input and self._injector:
                vk, down, _mods = unpack_key_event(payload)
                self._injector.key_event(vk, down)
            elif mtype == MsgType.TEXT_INPUT and self.perms.allow_input and self._injector:
                data = decode_json_payload(payload)
                self._injector.send_unicode_text(str(data.get("text", "")))
            elif mtype == MsgType.SPECIAL_ACTION and self.perms.allow_input and self._injector:
                data = decode_json_payload(payload)
                self._injector.trigger_special_action(str(data.get("action", "")))
            elif mtype == MsgType.SET_QUALITY:
                data = decode_json_payload(payload)
                preset = str(data.get("preset", "ultra"))
                with self._media_lock:
                    if self._capturer and self._encoder:
                        mon = self._capturer.active_monitor
                        self._encoder.reconfigure(mon.width, mon.height, preset)
                        self._force_keyframe = True
                        self._send_video_config()
            elif mtype == MsgType.SET_MONITOR:
                data = decode_json_payload(payload)
                idx = int(data.get("monitor_index", 0))
                with self._media_lock:
                    if self._capturer and self._encoder:
                        mon = self._capturer.switch_monitor(idx)
                        self._monitor_index = idx
                        if self._injector:
                            self._injector.set_monitor(mon)
                        self._encoder.reconfigure(mon.width, mon.height, self._encoder.preset.name)
                        self._force_keyframe = True
                        self._send_video_config()
            elif mtype == MsgType.TOGGLE_AUDIO and self.perms.allow_audio:
                data = decode_json_payload(payload)
                enable = bool(data.get("enabled", False))
                self._toggle_audio(enable)
            elif mtype == MsgType.CLIPBOARD_TEXT and self.perms.allow_clipboard and self._clipboard:
                data = decode_json_payload(payload)
                self._clipboard.set_remote_text(str(data.get("text", "")))
            elif mtype == MsgType.CHAT_MESSAGE:
                data = decode_json_payload(payload)
                self.on_event(
                    {
                        "type": "host_chat_received",
                        "sender": self.client_name,
                        "text": str(data.get("text", "")),
                        "ts": time.time(),
                    }
                )
            elif mtype == MsgType.FILE_LIST_REQ and self.perms.allow_files:
                data = decode_json_payload(payload)
                req_id = str(data.get("req_id", ""))
                path_str = str(data.get("path", ""))
                try:
                    listing = list_directory(path_str)
                    listing["req_id"] = req_id
                    self._enqueue(encode_json_frame(MsgType.FILE_LIST_RESP, listing))
                except Exception as exc:
                    self._enqueue(
                        encode_json_frame(
                            MsgType.FILE_ERROR,
                            {"req_id": req_id, "error": str(exc)},
                        )
                    )
            elif mtype == MsgType.FILE_UPLOAD_START and self.perms.allow_files:
                data = decode_json_payload(payload)
                tid = str(data["transfer_id"])
                dest_path = self._files.start_receive(
                    tid,
                    str(data["filename"]),
                    int(data.get("size", 0)),
                    str(data.get("dest_dir", "")),
                )
                self.on_event({"type": "host_file_receiving", "filename": dest_path.name, "path": str(dest_path)})
            elif mtype == MsgType.FILE_CHUNK and self.perms.allow_files:
                tid, chunk = self._files.unpack_chunk(payload)
                self._files.write_chunk(tid, chunk)
            elif mtype == MsgType.FILE_DONE and self.perms.allow_files:
                data = decode_json_payload(payload)
                tid = str(data["transfer_id"])
                tr = self._files.finish_receive(tid)
                if tr:
                    self.on_event({"type": "host_file_received", "filename": tr.filename, "path": str(tr.dest_path)})
            elif mtype == MsgType.FILE_DOWNLOAD_REQ and self.perms.allow_files:
                data = decode_json_payload(payload)
                asyncio.create_task(self._send_requested_file(data))

    def _toggle_audio(self, enable: bool) -> None:
        if not self._audio:
            return
        if enable and not self._audio_enabled:
            res = self._audio.start()
            if res:
                sr, ch = res
                self._audio_enabled = True
                self._enqueue(encode_json_frame(MsgType.AUDIO_CONFIG, {"sample_rate": sr, "channels": ch}))
            else:
                self._enqueue(encode_json_frame(MsgType.AUDIO_CONFIG, {"error": "No WASAPI audio output found"}))
        elif not enable and self._audio_enabled:
            self._audio.stop()
            self._audio_enabled = False

    async def _send_requested_file(self, req: dict[str, Any]) -> None:
        tid = str(req["transfer_id"])
        fpath = Path(str(req["path"]))
        if not fpath.exists() or not fpath.is_file():
            self._enqueue(encode_json_frame(MsgType.FILE_ERROR, {"transfer_id": tid, "error": f"File not found: {fpath}"}))
            return
        size = fpath.stat().st_size
        self._enqueue(
            encode_json_frame(
                MsgType.FILE_UPLOAD_START,
                {"transfer_id": tid, "filename": fpath.name, "size": size},
            )
        )
        with open(fpath, "rb") as fh:
            while not self._stop:
                chunk = fh.read(CHUNK_SIZE)
                if not chunk:
                    break
                self._enqueue(encode_frame(MsgType.FILE_CHUNK, FileTransferManager.pack_chunk(tid, chunk)))
                await asyncio.sleep(0.001)
        self._enqueue(encode_json_frame(MsgType.FILE_DONE, {"transfer_id": tid, "filename": fpath.name, "size": size}))

    def send_chat(self, text: str) -> None:
        self._enqueue(encode_json_frame(MsgType.CHAT_MESSAGE, {"text": text}))

    def update_permissions(self, perms: dict[str, bool]) -> None:
        self.perms.allow_input = bool(perms.get("allow_input", self.perms.allow_input))
        self.perms.allow_clipboard = bool(perms.get("allow_clipboard", self.perms.allow_clipboard))
        self.perms.allow_audio = bool(perms.get("allow_audio", self.perms.allow_audio))
        self.perms.allow_files = bool(perms.get("allow_files", self.perms.allow_files))
        if not self.perms.allow_audio:
            self._toggle_audio(False)

    async def close(self) -> None:
        if self._stop:
            return
        self._stop = True
        self._paused = False
        if self._resume_event:
            self._resume_event.set()
        with contextlib.suppress(Exception):
            await self._send_raw(encode_frame(MsgType.SESSION_CLOSE))
        if self._media_thread and self._media_thread.is_alive():
            self._media_thread.join(timeout=1.0)
        if self._injector:
            self._injector.release_all()
        if self._audio:
            self._audio.stop()
        if self._clipboard:
            self._clipboard.stop()
        if self._encoder:
            self._encoder.close()
        if self._capturer:
            self._capturer.close()
        self._files.close_all()
        await self.transport.close()
        if self._active_release_event is not None:
            self._active_release_event.set()
            self._active_release_event = None
        self.on_event({"type": "host_session_ended", "session_id": self.session_id})
