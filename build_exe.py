"""Build standalone Windows executables (SwiftDesk.exe and SwiftDeskRelay.exe) via PyInstaller."""

from __future__ import annotations

import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).parent


def main() -> None:
    ui_src = ROOT / "swiftdesk" / "ui"
    sep = ";"
    common = [
        sys.executable,
        "-m",
        "PyInstaller",
        "--noconfirm",
        "--clean",
        "--onefile",
    ]

    print("Building dist/SwiftDesk.exe ...")
    subprocess.check_call(
        common
        + [
            "--windowed",
            "--name",
            "SwiftDesk",
            "--add-data",
            f"{ui_src}{sep}swiftdesk/ui",
            "--hidden-import",
            "wsproto",
            "--hidden-import",
            "uvicorn.loops.auto",
            "--hidden-import",
            "uvicorn.protocols.websockets.wsproto_impl",
            str(ROOT / "run_swiftdesk.py"),
        ],
        cwd=str(ROOT),
    )

    print("Building dist/SwiftDeskRelay.exe ...")
    subprocess.check_call(
        common
        + [
            "--console",
            "--name",
            "SwiftDeskRelay",
            "--hidden-import",
            "wsproto",
            "--hidden-import",
            "uvicorn.protocols.websockets.wsproto_impl",
            str(ROOT / "run_relay.py"),
        ],
        cwd=str(ROOT),
    )
    print("Done! Executables are in dist/")


if __name__ == "__main__":
    main()
