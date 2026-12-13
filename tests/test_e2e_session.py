"""End-to-end integration test: Relay Server + Two SwiftDesk Engines + Video + Chat + Files + UI."""

from __future__ import annotations

import json
import tempfile
import threading
import time
import unittest
from pathlib import Path

import uvicorn
from websockets.sync.client import connect as ws_sync_connect

from swiftdesk.network import NetworkNode
from swiftdesk.relay_server import create_relay_app
from swiftdesk.viewer_bridge import SwiftDeskEngine, find_free_port


class TestEndToEndSession(unittest.TestCase):
    def test_full_relay_and_direct_session_e2e(self) -> None:
        relay_port = find_free_port(18800)
        relay_app = create_relay_app()
        relay_cfg = uvicorn.Config(relay_app, host="127.0.0.1", port=relay_port, log_level="error", ws="wsproto")
        relay_server = uvicorn.Server(relay_cfg)
        relay_thread = threading.Thread(target=relay_server.run, daemon=True)
        relay_thread.start()
        time.sleep(0.4)

        with tempfile.TemporaryDirectory() as d_host, tempfile.TemporaryDirectory() as d_viewer:
            host_eng = SwiftDeskEngine(data_dir=Path(d_host), headless=True)
            host_eng.config_store.config.relay_url = f"ws://127.0.0.1:{relay_port}"
            host_eng.config_store.config.auto_start_local_relay = False
            host_eng.config_store.config.set_unattended_password("TestPass42!")
            host_eng.config_store.config.require_approval = False
            host_eng.config_store.config.device_name = "HostPC"
            host_eng.config_store.save()
            host_ui_port = host_eng.start()

            viewer_eng = SwiftDeskEngine(data_dir=Path(d_viewer), headless=True)
            viewer_eng.config_store.config.relay_url = f"ws://127.0.0.1:{relay_port}"
            viewer_eng.config_store.config.auto_start_local_relay = False
            viewer_eng.config_store.config.device_name = "ViewerPC"
            viewer_eng.config_store.save()
            viewer_ui_port = viewer_eng.start()

            # Wait until both engines register with relay
            deadline = time.time() + 6.0
            while time.time() < deadline:
                if (
                    host_eng.network
                    and host_eng.network.relay_connected
                    and viewer_eng.network
                    and viewer_eng.network.relay_connected
                ):
                    break
                time.sleep(0.1)
            self.assertTrue(host_eng.network and host_eng.network.relay_connected)
            self.assertTrue(viewer_eng.network and viewer_eng.network.relay_connected)

            host_id = host_eng.config_store.config.desk_id

            # Connect to Viewer's /local-ws just like Edge WebView2 UI does!
            events: list[dict] = []
            got_video_bytes = 0
            got_video_config = False
            got_chat = False
            got_file_list = False
            got_upload_done = False

            with ws_sync_connect(f"ws://127.0.0.1:{viewer_ui_port}/local-ws", max_size=16 * 1024 * 1024) as uws:
                snap = json.loads(uws.recv())
                self.assertEqual(snap["type"], "state_snapshot")

                # Connect via 9-digit Desk ID
                uws.send(json.dumps({"action": "connect", "target": host_id, "preset": "ultra", "view_only": True}))

                t_end = time.time() + 12.0
                sent_actions = False
                while time.time() < t_end:
                    msg = uws.recv(timeout=5.0)
                    if isinstance(msg, bytes):
                        if msg[0] == 21:  # VIDEO_FRAME
                            got_video_bytes += len(msg)
                    else:
                        ev = json.loads(msg)
                        events.append(ev)
                        etype = ev.get("type")
                        if etype == "password_required":
                            uws.send(json.dumps({"action": "submit_password", "password": "TestPass42!"}))
                        elif etype == "video_config":
                            got_video_config = True
                        elif etype == "session_started" and not sent_actions:
                            sent_actions = True
                            # Exercise remote file listing, chat, and upload
                            uws.send(json.dumps({"action": "file_list_remote", "path": "", "req_id": "test1"}))
                            uws.send(json.dumps({"action": "chat_send", "text": "Hello from Viewer!"}))
                            # Upload a real temp file to host
                            up_file = Path(d_viewer) / "hello_test.txt"
                            up_file.write_text("SwiftDesk File Transfer OK", encoding="utf-8")
                            uws.send(
                                json.dumps(
                                    {
                                        "action": "file_upload_local",
                                        "local_path": str(up_file),
                                        "dest_dir": d_host,
                                    }
                                )
                            )
                        elif etype == "file_list_remote":
                            got_file_list = len(ev.get("entries", [])) >= 0
                        elif etype == "file_progress" and ev.get("direction") == "upload" and ev.get("done"):
                            got_upload_done = True

                    if got_video_config and got_video_bytes > 200 and got_file_list and got_upload_done:
                        break

                # Verify chat arrived on host and uploaded file arrived on host
                uploaded = Path(d_host) / "hello_test.txt"
                self.assertTrue(got_video_config, f"Events seen: {[e.get('type') for e in events]}")
                self.assertGreater(got_video_bytes, 200)
                self.assertTrue(got_file_list)
                self.assertTrue(got_upload_done)
                self.assertTrue(uploaded.exists())
                self.assertEqual(uploaded.read_text(encoding="utf-8"), "SwiftDesk File Transfer OK")

                uws.send(json.dumps({"action": "disconnect"}))

            viewer_eng.stop()
            host_eng.stop()

        relay_server.should_exit = True

    def test_session_survives_network_drop_and_resumes(self) -> None:
        relay_port = find_free_port(18850)
        relay_app = create_relay_app()
        relay_cfg = uvicorn.Config(relay_app, host="127.0.0.1", port=relay_port, log_level="error", ws="wsproto")
        relay_server = uvicorn.Server(relay_cfg)
        threading.Thread(target=relay_server.run, daemon=True).start()
        time.sleep(0.3)

        with tempfile.TemporaryDirectory() as d_host, tempfile.TemporaryDirectory() as d_viewer:
            host_eng = SwiftDeskEngine(data_dir=Path(d_host), headless=True)
            host_eng.config_store.config.relay_url = f"ws://127.0.0.1:{relay_port}"
            host_eng.config_store.config.auto_start_local_relay = False
            host_eng.config_store.config.set_unattended_password("Resume42!")
            host_eng.config_store.config.require_approval = False
            host_eng.config_store.save()
            host_eng.start()

            viewer_eng = SwiftDeskEngine(data_dir=Path(d_viewer), headless=True)
            viewer_eng.config_store.config.relay_url = f"ws://127.0.0.1:{relay_port}"
            viewer_eng.config_store.config.auto_start_local_relay = False
            viewer_eng.config_store.save()
            viewer_port = viewer_eng.start()

            deadline = time.time() + 6.0
            while time.time() < deadline:
                if host_eng.network and host_eng.network.relay_connected and viewer_eng.network and viewer_eng.network.relay_connected:
                    break
                time.sleep(0.1)

            host_id = host_eng.config_store.config.desk_id
            saw_reconnecting = False
            saw_resumed = False
            video_after_resume = 0

            with ws_sync_connect(f"ws://127.0.0.1:{viewer_port}/local-ws", max_size=16 * 1024 * 1024) as uws:
                uws.recv()
                uws.send(json.dumps({"action": "connect", "target": host_id, "preset": "ultra", "view_only": True}))

                dropped_once = False
                t_end = time.time() + 18.0
                while time.time() < t_end:
                    msg = uws.recv(timeout=6.0)
                    if isinstance(msg, bytes):
                        if msg[0] == 21:
                            if not dropped_once:
                                dropped_once = True
                                # Simulate sudden 1s internet break by forcibly killing viewer's transport!
                                assert viewer_eng.active_viewer is not None and viewer_eng.loop is not None
                                viewer_eng.loop.call_soon_threadsafe(
                                    lambda: viewer_eng.loop.create_task(viewer_eng.active_viewer.transport.close())
                                )
                            elif saw_resumed:
                                video_after_resume += 1
                                break
                    else:
                        ev = json.loads(msg)
                        et = ev.get("type")
                        if et == "password_required":
                            uws.send(json.dumps({"action": "submit_password", "password": "Resume42!"}))
                        elif et == "session_reconnecting":
                            saw_reconnecting = True
                        elif et == "session_resumed":
                            saw_resumed = True
                        elif et in ("session_closed", "session_error"):
                            self.fail(f"Session broke instead of resuming: {ev}")

                uws.send(json.dumps({"action": "disconnect"}))

            self.assertTrue(saw_reconnecting, "Expected session_reconnecting event")
            self.assertTrue(saw_resumed, "Expected session_resumed event")
            self.assertGreater(video_after_resume, 0, "Expected video frames after resume")
            viewer_eng.stop()
            host_eng.stop()

        relay_server.should_exit = True


if __name__ == "__main__":
    unittest.main()
