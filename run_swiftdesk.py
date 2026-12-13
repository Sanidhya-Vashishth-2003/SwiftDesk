"""Main launcher for SwiftDesk Desktop App (Edge WebView2 + Fast Engine)."""

from __future__ import annotations

import argparse
import contextlib
import os
import sys
import time
from pathlib import Path

import webview

from swiftdesk.config import get_default_data_dir
from swiftdesk.viewer_bridge import SwiftDeskEngine


def _ensure_stdio(data_dir: Path | None) -> None:
    """Redirect None stdio handles when launched windowlessly via pythonw.exe."""
    if sys.stdout is not None and sys.stderr is not None:
        return
    try:
        log_dir = data_dir or get_default_data_dir()
        log_dir.mkdir(parents=True, exist_ok=True)
        fh = open(log_dir / "swiftdesk.log", "w", encoding="utf-8", buffering=1)
    except Exception:
        fh = open(os.devnull, "w", encoding="utf-8")
    if sys.stdout is None:
        sys.stdout = fh
    if sys.stderr is None:
        sys.stderr = fh


def main() -> None:
    parser = argparse.ArgumentParser(description="SwiftDesk - Free Ultra-Fast Remote Desktop")
    parser.add_argument("--data-dir", type=str, default="", help="Custom config directory")
    parser.add_argument("--headless", action="store_true", help="Run host/UI server without opening desktop window")
    parser.add_argument("--connect", type=str, default="", help="Auto-connect to Desk ID or IP on launch")
    args = parser.parse_args()

    data_dir = Path(args.data_dir) if args.data_dir else None
    _ensure_stdio(data_dir)
    engine = SwiftDeskEngine(data_dir=data_dir, headless=args.headless)
    ui_port = engine.start()
    url = f"http://127.0.0.1:{ui_port}/"
    if args.connect:
        url += f"?connect={args.connect}"

    try:
        if args.headless:
            print(f"SwiftDesk running headless: Desk ID={engine.config_store.config.desk_id}, UI={url}", flush=True)
            try:
                while True:
                    time.sleep(1.0)
            except KeyboardInterrupt:
                pass
            return

        window = webview.create_window(
            title="SwiftDesk — Free Remote Desktop",
            url=url,
            width=1160,
            height=760,
            min_size=(840, 580),
            background_color="#0B1020",
            text_select=False,
        )
        engine.window = window
        webview.start(debug=False)
    finally:
        with contextlib.suppress(Exception):
            engine.stop()


if __name__ == "__main__":
    main()
