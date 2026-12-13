"""Chunked bidirectional remote file browser and transfer manager."""

from __future__ import annotations

import os
import secrets
import string
import struct
from dataclasses import dataclass
from pathlib import Path
from typing import Any

CHUNK_SIZE = 64 * 1024  # 64 KB chunks


def get_quick_locations() -> list[dict[str, str]]:
    """Return user quick-access folders and available Windows drives."""
    home = Path.home()
    locs: list[dict[str, str]] = []
    for label, sub in [
        ("Desktop", home / "Desktop"),
        ("Downloads", home / "Downloads"),
        ("Documents", home / "Documents"),
        ("Home", home),
    ]:
        if sub.exists():
            locs.append({"name": label, "path": str(sub)})
    for letter in string.ascii_uppercase:
        drive = f"{letter}:\\"
        if os.path.exists(drive):
            locs.append({"name": f"Drive ({letter}:)", "path": drive})
    return locs


def list_directory(path_str: str = "") -> dict[str, Any]:
    """List directory contents safely with metadata."""
    if not path_str:
        target = Path.home() / "Desktop"
        if not target.exists():
            target = Path.home()
    else:
        target = Path(path_str).expanduser()

    if not target.exists() or not target.is_dir():
        raise FileNotFoundError(f"Directory not found: {target}")

    entries: list[dict[str, Any]] = []
    with os.scandir(target) as it:
        for entry in it:
            try:
                st = entry.stat(follow_symlinks=False)
                entries.append(
                    {
                        "name": entry.name,
                        "path": str(Path(target) / entry.name),
                        "is_dir": entry.is_dir(),
                        "size": 0 if entry.is_dir() else int(st.st_size),
                        "mtime": float(st.st_mtime),
                    }
                )
            except PermissionError:
                continue
            except OSError:
                continue

    entries.sort(key=lambda e: (not e["is_dir"], e["name"].lower()))
    parent = str(target.parent) if target.parent != target else ""
    return {
        "path": str(target),
        "parent": parent,
        "quick": get_quick_locations(),
        "entries": entries[:500],
    }


def get_default_receive_dir() -> Path:
    d = Path.home() / "Downloads" / "SwiftDesk"
    d.mkdir(parents=True, exist_ok=True)
    return d


@dataclass
class IncomingTransfer:
    transfer_id: str
    filename: str
    total_size: int
    dest_path: Path
    fh: Any
    received: int = 0


class FileTransferManager:
    """Tracks incoming/outgoing file chunks over the binary protocol."""

    def __init__(self) -> None:
        self._incoming: dict[str, IncomingTransfer] = {}

    @staticmethod
    def pack_chunk(transfer_id: str, data: bytes) -> bytes:
        tid_b = transfer_id.encode("utf-8")
        return struct.pack(">B", len(tid_b)) + tid_b + data

    @staticmethod
    def unpack_chunk(payload: bytes) -> tuple[str, bytes]:
        tid_len = payload[0]
        tid = payload[1 : 1 + tid_len].decode("utf-8")
        return tid, payload[1 + tid_len :]

    @staticmethod
    def new_transfer_id() -> str:
        return secrets.token_hex(6)

    def start_receive(self, transfer_id: str, filename: str, total_size: int, dest_dir: str = "") -> Path:
        safe_name = Path(filename).name or f"file_{transfer_id}"
        base_dir = Path(dest_dir) if dest_dir else get_default_receive_dir()
        base_dir.mkdir(parents=True, exist_ok=True)
        dest_path = base_dir / safe_name
        # Avoid silent overwrite by appending counter if file exists
        if dest_path.exists():
            stem, suf = dest_path.stem, dest_path.suffix
            idx = 1
            while dest_path.exists():
                dest_path = base_dir / f"{stem} ({idx}){suf}"
                idx += 1
        fh = open(dest_path, "wb")
        self._incoming[transfer_id] = IncomingTransfer(
            transfer_id=transfer_id,
            filename=safe_name,
            total_size=total_size,
            dest_path=dest_path,
            fh=fh,
        )
        return dest_path

    def write_chunk(self, transfer_id: str, data: bytes) -> IncomingTransfer | None:
        tr = self._incoming.get(transfer_id)
        if not tr:
            return None
        tr.fh.write(data)
        tr.received += len(data)
        return tr

    def finish_receive(self, transfer_id: str) -> IncomingTransfer | None:
        tr = self._incoming.pop(transfer_id, None)
        if tr:
            tr.fh.close()
        return tr

    def close_all(self) -> None:
        for tr in self._incoming.values():
            try:
                tr.fh.close()
            except Exception:
                pass
        self._incoming.clear()
