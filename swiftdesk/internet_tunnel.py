"""Zero-config built-in Internet Wireless tunnel using Windows OpenSSH (Pinggy / localhost.run)."""

from __future__ import annotations

import os
import re
import shutil
import subprocess
import threading
import time
from pathlib import Path
from typing import Callable

from .config import get_default_data_dir

_PINGGY_URL_RE = re.compile(
    r"https://[a-zA-Z0-9.-]+\.(?:run\.pinggy-free\.link|free\.pinggy\.net|pinggy\.link)"
)


def parse_internet_invite(raw: str) -> tuple[str | None, str]:
    """Parse 'swiftdesk://wss://host|123456789' or 'wss://host|123456789' -> (wss_url, desk_id)."""
    s = raw.strip()
    if s.lower().startswith("swiftdesk://"):
        s = s[len("swiftdesk://") :]
    if "|" in s:
        relay_part, target_part = s.split("|", 1)
        relay_part = relay_part.strip().rstrip("/")
        target_part = target_part.strip().replace(" ", "").replace("-", "")
        if relay_part.startswith(("ws://", "wss://")) and target_part:
            return relay_part, target_part
    return None, raw.strip()


def _ensure_empty_askpass() -> Path:
    bin_dir = get_default_data_dir() / "bin"
    bin_dir.mkdir(parents=True, exist_ok=True)
    bat = bin_dir / "empty_askpass.bat"
    if not bat.exists():
        bat.write_text("@echo.\n", encoding="ascii")
    return bat


class InternetTunnelManager:
    """Exposes the local SwiftDesk Relay Hub publicly over wss:// via Windows built-in SSH."""

    def __init__(self, on_status: Callable[[dict], None]) -> None:
        self.on_status = on_status
        self._proc: subprocess.Popen[str] | None = None
        self._thread: threading.Thread | None = None
        self._stop = False
        self._port = 8765
        self.public_wss_url: str = ""
        self.state: str = "off"  # off | starting | ready | error

    def start(self, local_relay_port: int = 8765) -> None:
        if self.state in ("starting", "ready") and self._port == local_relay_port:
            return
        self.stop_quiet()
        self._port = local_relay_port
        self._stop = False
        self.public_wss_url = ""
        self._thread = threading.Thread(
            target=self._run_loop,
            args=(local_relay_port,),
            daemon=True,
            name="internet-tunnel",
        )
        self._thread.start()

    def _emit(self, state: str, detail: str = "", url: str = "") -> None:
        self.state = state
        self.public_wss_url = url
        self.on_status(
            {
                "type": "internet_tunnel_status",
                "state": state,
                "detail": detail,
                "wss_url": url,
            }
        )

    def _run_loop(self, local_relay_port: int) -> None:
        ssh_exe = shutil.which("ssh")
        if not ssh_exe:
            self._emit("error", "OpenSSH client (ssh.exe) not found on Windows.")
            return

        askpass = _ensure_empty_askpass()
        env = os.environ.copy()
        env["SSH_ASKPASS"] = str(askpass)
        env["SSH_ASKPASS_REQUIRE"] = "force"
        env["DISPLAY"] = ":0"
        creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)

        while not self._stop:
            self._emit("starting", "Connecting Internet Wireless gateway...")
            try:
                self._proc = subprocess.Popen(
                    [
                        ssh_exe,
                        "-T",
                        "-p",
                        "443",
                        "-o",
                        "StrictHostKeyChecking=no",
                        "-o",
                        "UserKnownHostsFile=NUL",
                        "-o",
                        "ConnectTimeout=8",
                        "-o",
                        "ServerAliveInterval=15",
                        "-o",
                        "ServerAliveCountMax=3",
                        "-R",
                        f"0:127.0.0.1:{local_relay_port}",
                        "qr@a.pinggy.io",
                    ],
                    stdout=subprocess.PIPE,
                    stderr=subprocess.STDOUT,
                    stdin=subprocess.DEVNULL,
                    bufsize=1,
                    text=True,
                    encoding="utf-8",
                    errors="replace",
                    env=env,
                    creationflags=creationflags,
                )
                assert self._proc.stdout is not None
                got_url = False
                while not self._stop:
                    line = self._proc.stdout.readline()
                    if not line:
                        break
                    m = _PINGGY_URL_RE.search(line)
                    if m and not got_url:
                        got_url = True
                        https_url = m.group(0)
                        wss_url = "wss://" + https_url[len("https://") :]
                        self._emit("ready", "Online over Internet Wireless", wss_url)
                self._proc.wait()
            except Exception as exc:
                if not self._stop:
                    self._emit("error", f"Internet Wireless error: {exc}")
            finally:
                self.stop_process_only()

            if self._stop:
                break
            # Brief backoff before seamless auto-reconnect (e.g. after 60m free session renewal)
            for _ in range(30):
                if self._stop:
                    break
                time.sleep(0.1)

    def stop_process_only(self) -> None:
        proc = self._proc
        self._proc = None
        if proc is not None:
            try:
                proc.terminate()
                proc.wait(timeout=1.5)
            except Exception:
                try:
                    proc.kill()
                except Exception:
                    pass

    def stop_quiet(self) -> None:
        self._stop = True
        self.public_wss_url = ""
        self.stop_process_only()

    def stop(self) -> None:
        self.stop_quiet()
        self._emit("off", "LAN Only mode", "")
