"""Low-overhead Windows clipboard watcher and synchronized setter."""

from __future__ import annotations

import ctypes
import threading
import time
from typing import Callable

import pyperclip

user32 = ctypes.windll.user32


class ClipboardSync:
    """Watches local clipboard sequence changes with near-zero CPU overhead."""

    def __init__(self, on_local_change: Callable[[str], None]) -> None:
        self.on_local_change = on_local_change
        self.enabled = True
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._last_seq = -1
        self._last_text = ""
        self._ignore_until = 0.0

    def start(self) -> None:
        self._stop.clear()
        try:
            self._last_seq = int(user32.GetClipboardSequenceNumber())
        except Exception:
            self._last_seq = -1
        self._thread = threading.Thread(target=self._loop, daemon=True, name="clipboard-watch")
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._thread and self._thread.is_alive():
            self._thread.join(timeout=0.8)
        self._thread = None

    def set_remote_text(self, text: str) -> None:
        if not self.enabled:
            return
        if text == self._last_text:
            return
        try:
            self._ignore_until = time.monotonic() + 0.6
            self._last_text = text
            pyperclip.copy(text)
            self._last_seq = int(user32.GetClipboardSequenceNumber())
        except Exception:
            pass

    def _loop(self) -> None:
        while not self._stop.is_set():
            if self.enabled and time.monotonic() > self._ignore_until:
                try:
                    seq = int(user32.GetClipboardSequenceNumber())
                    if seq != self._last_seq:
                        self._last_seq = seq
                        txt = pyperclip.paste()
                        if isinstance(txt, str) and txt and txt != self._last_text and len(txt) <= 256_000:
                            self._last_text = txt
                            self.on_local_change(txt)
                except Exception:
                    pass
            self._stop.wait(0.25)
