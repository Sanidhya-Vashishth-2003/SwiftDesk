"""Standalone entrypoint for the SwiftDesk Rendezvous & Encrypted Relay Server."""

from __future__ import annotations

import argparse

from swiftdesk.relay_server import run_relay_server


def main() -> None:
    parser = argparse.ArgumentParser(description="SwiftDesk Rendezvous & Encrypted Binary Relay Server")
    parser.add_argument("--host", default="0.0.0.0", help="Bind address (default: 0.0.0.0)")
    parser.add_argument("--port", type=int, default=8765, help="Listening port (default: 8765)")
    args = parser.parse_args()
    print(f"SwiftDesk Relay Hub listening on ws://{args.host}:{args.port}")
    run_relay_server(host=args.host, port=args.port)


if __name__ == "__main__":
    main()
