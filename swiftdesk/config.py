"""Persistent configuration, Desk ID identity, and saved/recent desks."""

from __future__ import annotations

import json
import os
import secrets
import socket
import time
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any

from .crypto_utils import hash_password, verify_password


def get_default_data_dir() -> Path:
    """Return the per-user SwiftDesk configuration directory."""
    env_dir = os.environ.get("SWIFTDESK_DATA_DIR")
    if env_dir:
        path = Path(env_dir)
    else:
        appdata = os.environ.get("APPDATA") or str(Path.home())
        path = Path(appdata) / "SwiftDesk"
    path.mkdir(parents=True, exist_ok=True)
    return path


def generate_desk_id() -> str:
    """Generate a clean 9-digit Desk ID formatted without spaces (100000000-999999999)."""
    num = 100_000_000 + secrets.randbelow(900_000_000)
    return str(num)


def format_desk_id(desk_id: str) -> str:
    """Format a 9-digit Desk ID as '123 456 789' for display."""
    digits = "".join(ch for ch in desk_id if ch.isdigit())
    if len(digits) == 9:
        return f"{digits[:3]} {digits[3:6]} {digits[6:]}"
    return desk_id


def normalize_desk_target(raw: str) -> str:
    """Normalize either a 9-digit Desk ID (removing spaces) or an IP[:port] address."""
    cleaned = raw.strip()
    digits = cleaned.replace(" ", "").replace("-", "")
    if digits.isdigit() and len(digits) == 9:
        return digits
    return cleaned


@dataclass
class PermissionsConfig:
    allow_input: bool = True
    allow_clipboard: bool = True
    allow_audio: bool = True
    allow_files: bool = True


@dataclass
class SavedDesk:
    target: str
    alias: str = ""
    favorite: bool = False
    last_connected: float = 0.0
    preset: str = "ultra"


@dataclass
class SwiftDeskConfig:
    desk_id: str = field(default_factory=generate_desk_id)
    device_name: str = field(default_factory=socket.gethostname)
    listen_port: int = 19820
    discovery_port: int = 19821
    relay_url: str = "ws://127.0.0.1:8765"
    auto_start_local_relay: bool = True
    internet_wireless_enabled: bool = True
    unattended_enabled: bool = False
    unattended_password_hash: str = ""
    require_approval: bool = True
    default_preset: str = "ultra"  # ultra | balanced | crisp
    theme: str = "dark"  # dark | light
    hardware_encoder: bool = True
    permissions: PermissionsConfig = field(default_factory=PermissionsConfig)
    saved_desks: list[SavedDesk] = field(default_factory=list)

    def set_unattended_password(self, password: str) -> None:
        if password:
            self.unattended_password_hash = hash_password(password)
            self.unattended_enabled = True
        else:
            self.unattended_password_hash = ""
            self.unattended_enabled = False

    def check_unattended_password(self, password: str) -> bool:
        if not self.unattended_enabled or not self.unattended_password_hash:
            return False
        return verify_password(password, self.unattended_password_hash)

    def record_recent_desk(self, target: str, alias: str = "", preset: str = "ultra") -> None:
        norm = normalize_desk_target(target)
        now = time.time()
        for item in self.saved_desks:
            if item.target == norm:
                item.last_connected = now
                item.preset = preset
                if alias:
                    item.alias = alias
                break
        else:
            self.saved_desks.insert(
                0,
                SavedDesk(target=norm, alias=alias or format_desk_id(norm), last_connected=now, preset=preset),
            )
        # Keep favorites plus up to 20 most recent entries
        favorites = [d for d in self.saved_desks if d.favorite]
        others = sorted([d for d in self.saved_desks if not d.favorite], key=lambda x: x.last_connected, reverse=True)
        self.saved_desks = favorites + others[:20]

    def toggle_favorite(self, target: str) -> bool:
        norm = normalize_desk_target(target)
        for item in self.saved_desks:
            if item.target == norm:
                item.favorite = not item.favorite
                return item.favorite
        self.saved_desks.insert(0, SavedDesk(target=norm, alias=format_desk_id(norm), favorite=True, last_connected=time.time()))
        return True

    def remove_saved_desk(self, target: str) -> None:
        norm = normalize_desk_target(target)
        self.saved_desks = [d for d in self.saved_desks if d.target != norm]


class ConfigStore:
    """Load and persist SwiftDeskConfig safely to JSON."""

    def __init__(self, data_dir: Path | None = None):
        self.data_dir = data_dir or get_default_data_dir()
        self.config_path = self.data_dir / "config.json"
        self.config = self._load()

    def _load(self) -> SwiftDeskConfig:
        if not self.config_path.exists():
            cfg = SwiftDeskConfig()
            self.save(cfg)
            return cfg
        try:
            raw: dict[str, Any] = json.loads(self.config_path.read_text(encoding="utf-8"))
            perms_raw = raw.get("permissions", {})
            perms = PermissionsConfig(
                allow_input=bool(perms_raw.get("allow_input", True)),
                allow_clipboard=bool(perms_raw.get("allow_clipboard", True)),
                allow_audio=bool(perms_raw.get("allow_audio", True)),
                allow_files=bool(perms_raw.get("allow_files", True)),
            )
            saved_raw = raw.get("saved_desks", [])
            saved = [
                SavedDesk(
                    target=str(d.get("target", "")),
                    alias=str(d.get("alias", "")),
                    favorite=bool(d.get("favorite", False)),
                    last_connected=float(d.get("last_connected", 0.0)),
                    preset=str(d.get("preset", "ultra")),
                )
                for d in saved_raw
                if d.get("target")
            ]
            cfg = SwiftDeskConfig(
                desk_id=str(raw.get("desk_id") or generate_desk_id()),
                device_name=str(raw.get("device_name") or socket.gethostname()),
                listen_port=int(raw.get("listen_port", 19820)),
                discovery_port=int(raw.get("discovery_port", 19821)),
                relay_url=str(raw.get("relay_url") or "ws://127.0.0.1:8765"),
                auto_start_local_relay=bool(raw.get("auto_start_local_relay", True)),
                internet_wireless_enabled=bool(raw.get("internet_wireless_enabled", True)),
                unattended_enabled=bool(raw.get("unattended_enabled", False)),
                unattended_password_hash=str(raw.get("unattended_password_hash", "")),
                require_approval=bool(raw.get("require_approval", True)),
                default_preset=str(raw.get("default_preset", "ultra")),
                theme=str(raw.get("theme", "dark")),
                hardware_encoder=bool(raw.get("hardware_encoder", True)),
                permissions=perms,
                saved_desks=saved,
            )
            return cfg
        except Exception:
            cfg = SwiftDeskConfig()
            self.save(cfg)
            return cfg

    def save(self, cfg: SwiftDeskConfig | None = None) -> None:
        if cfg is not None:
            self.config = cfg
        tmp_path = self.config_path.with_suffix(".tmp")
        tmp_path.write_text(json.dumps(asdict(self.config), indent=2), encoding="utf-8")
        tmp_path.replace(self.config_path)
