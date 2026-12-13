"""Encrypted zero-config global signaling via ntfy.sh WebSocket/HTTPS (port 443)."""

from __future__ import annotations

import asyncio
import base64
import contextlib
import hashlib
import json
import os
import time
import urllib.request
from typing import Any, Callable, Awaitable

from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from websockets.asyncio.client import connect as ws_connect


def signaling_topic(desk_id: str) -> str:
    clean = desk_id.strip().replace(" ", "").replace("-", "")
    digest = hashlib.sha256(f"SwiftDesk-Sig-v1:{clean}".encode("utf-8")).hexdigest()[:24]
    return f"sd_sig_{digest}"


def _sig_cipher(desk_id: str) -> AESGCM:
    clean = desk_id.strip().replace(" ", "").replace("-", "")
    key = hashlib.sha256(f"SwiftDesk-SigKey-v1:{clean}".encode("utf-8")).digest()
    return AESGCM(key)


def encrypt_signal(target_desk_id: str, payload: dict[str, Any]) -> str:
    nonce = os.urandom(12)
    pt = json.dumps(payload, separators=(",", ":")).encode("utf-8")
    ct = _sig_cipher(target_desk_id).encrypt(nonce, pt, None)
    return base64.urlsafe_b64encode(nonce + ct).decode("ascii")


def decrypt_signal(my_desk_id: str, encoded: str) -> dict[str, Any] | None:
    try:
        raw = base64.urlsafe_b64decode(encoded.strip().encode("ascii"))
        if len(raw) < 28:
            return None
        nonce, ct = raw[:12], raw[12:]
        pt = _sig_cipher(my_desk_id).decrypt(nonce, ct, None)
        return json.loads(pt.decode("utf-8"))
    except Exception:
        return None


async def post_global_signal(target_desk_id: str, payload: dict[str, Any]) -> None:
    """Encrypt and publish a tiny signaling payload to target_desk_id's public signaling topic."""
    topic = signaling_topic(target_desk_id)
    body = encrypt_signal(target_desk_id, payload).encode("utf-8")
    url = f"https://ntfy.sh/{topic}"

    def _do_post() -> None:
        req = urllib.request.Request(
            url,
            data=body,
            method="POST",
            headers={"User-Agent": "SwiftDesk/1.0", "Content-Type": "text/plain"},
        )
        with urllib.request.urlopen(req, timeout=6.0) as resp:
            resp.read()

    loop = asyncio.get_running_loop()
    await loop.run_in_executor(None, _do_post)


class GlobalSignalingClient:
    """Maintains an auto-reconnecting WSS listener on ntfy.sh for 9-digit ID signaling."""

    def __init__(
        self,
        my_desk_id: str,
        on_signal: Callable[[dict[str, Any]], Awaitable[None]],
        on_status: Callable[[bool], None] | None = None,
    ) -> None:
        self.my_desk_id = my_desk_id
        self.on_signal = on_signal
        self.on_status = on_status
        self.connected = False
        self._stop = False
        self._task: asyncio.Task[None] | None = None
        self._seen_ids: set[str] = set()

    def start(self) -> None:
        self._stop = False
        self._task = asyncio.create_task(self._run())

    async def stop(self) -> None:
        self._stop = True
        if self._task:
            self._task.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await self._task

    async def _run(self) -> None:
        topic = signaling_topic(self.my_desk_id)
        ws_url = f"wss://ntfy.sh/{topic}/ws"
        while not self._stop:
            try:
                async with ws_connect(ws_url, open_timeout=8.0, ping_interval=20, ping_timeout=10) as ws:
                    self.connected = True
                    if self.on_status:
                        self.on_status(True)
                    async for raw in ws:
                        try:
                            env = json.loads(raw)
                        except Exception:
                            continue
                        if env.get("event") != "message":
                            continue
                        msg_id = str(env.get("id", ""))
                        if msg_id in self._seen_ids:
                            continue
                        if msg_id:
                            self._seen_ids.add(msg_id)
                            if len(self._seen_ids) > 200:
                                self._seen_ids.clear()
                        # Ignore stale messages older than 25 seconds
                        ts = float(env.get("time", 0))
                        if ts > 0 and (time.time() - ts) > 25.0:
                            continue
                        decoded = decrypt_signal(self.my_desk_id, str(env.get("message", "")))
                        if decoded:
                            await self.on_signal(decoded)
            except asyncio.CancelledError:
                break
            except Exception:
                self.connected = False
                if self.on_status:
                    self.on_status(False)
                try:
                    await asyncio.sleep(1.5)
                except asyncio.CancelledError:
                    break
