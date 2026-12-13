"""Unit tests for protocol framing, E2EE crypto, config store, and UDP hole-punch framing."""

from __future__ import annotations

import asyncio
import socket
import tempfile
import unittest
from pathlib import Path

from swiftdesk.config import ConfigStore, format_desk_id, normalize_desk_target
from swiftdesk.crypto_utils import E2EECipher, hash_password, verify_password
from swiftdesk.global_signaling import decrypt_signal, encrypt_signal, signaling_topic
from swiftdesk.internet_tunnel import parse_internet_invite
from swiftdesk.network import P2PUdpTunnel
from swiftdesk.protocol import (
    MsgType,
    decode_frame,
    pack_audio_frame,
    pack_cursor_update,
    pack_frame_ack,
    pack_key_event,
    pack_mouse_button,
    pack_mouse_move,
    pack_mouse_wheel,
    pack_video_frame,
    unpack_audio_frame,
    unpack_cursor_update,
    unpack_frame_ack,
    unpack_key_event,
    unpack_mouse_button,
    unpack_mouse_move,
    unpack_mouse_wheel,
    unpack_video_frame,
)


class TestProtocolAndCrypto(unittest.TestCase):
    def test_desk_id_formatting(self) -> None:
        self.assertEqual(format_desk_id("123456789"), "123 456 789")
        self.assertEqual(normalize_desk_target("123 456 789"), "123456789")
        self.assertEqual(normalize_desk_target("192.168.1.10:19820"), "192.168.1.10:19820")
        r, tid = parse_internet_invite("swiftdesk://wss://abc.free.pinggy.net|123456789")
        self.assertEqual(r, "wss://abc.free.pinggy.net")
        self.assertEqual(tid, "123456789")

    def test_password_hashing(self) -> None:
        h = hash_password("MyStrongPass!99")
        self.assertTrue(verify_password("MyStrongPass!99", h))
        self.assertFalse(verify_password("wrong", h))

    def test_global_signal_encryption(self) -> None:
        tid = "123456789"
        topic = signaling_topic(tid)
        self.assertTrue(topic.startswith("sd_sig_"))
        self.assertNotIn(tid, topic)
        enc = encrypt_signal(tid, {"type": "global_connect", "session_id": "abc"})
        dec = decrypt_signal(tid, enc)
        self.assertEqual(dec, {"type": "global_connect", "session_id": "abc"})
        self.assertIsNone(decrypt_signal("111222333", enc))

    def test_e2ee_cipher_bidirectional(self) -> None:
        alice = E2EECipher()
        bob = E2EECipher()
        fp_a = alice.derive_session_keys(bob.public_bytes, is_initiator=True)
        fp_b = bob.derive_session_keys(alice.public_bytes, is_initiator=False)
        self.assertEqual(fp_a, fp_b)
        self.assertEqual(len(fp_a), 9)

        msg = b"hello remote screen" * 100
        ct = alice.encrypt(msg)
        self.assertNotEqual(ct, msg)
        self.assertEqual(bob.decrypt(ct), msg)

        reply = b"keyframe-ack"
        self.assertEqual(alice.decrypt(bob.encrypt(reply)), reply)

    def test_binary_pack_unpack(self) -> None:
        vf = pack_video_frame(True, 123456789, 1920, 1080, 2400, b"\x00\x00\x00\x01\x67")
        is_key, ts, w, h, enc_us, nal = unpack_video_frame(vf)
        self.assertTrue(is_key)
        self.assertEqual((ts, w, h, enc_us), (123456789, 1920, 1080, 2400))
        self.assertEqual(nal, b"\x00\x00\x00\x01\x67")

        af = pack_audio_frame(999999, 48000, 2, b"\x01\x02\x03\x04")
        ats, sr, ch, pcm = unpack_audio_frame(af)
        self.assertEqual((ats, sr, ch, pcm), (999999, 48000, 2, b"\x01\x02\x03\x04"))

        nx, ny = unpack_mouse_move(pack_mouse_move(0.25, 0.75))
        self.assertAlmostEqual(nx, 0.25, places=5)
        self.assertAlmostEqual(ny, 0.75, places=5)

        btn, down, bx, by = unpack_mouse_button(pack_mouse_button(1, True, 0.5, 0.5))
        self.assertEqual((btn, down), (1, True))
        self.assertAlmostEqual(bx, 0.5, places=5)

        dx, dy, wx, wy = unpack_mouse_wheel(pack_mouse_wheel(-120, 240, 0.1, 0.9))
        self.assertEqual((dx, dy), (-120, 240))

        vk, kdown, mods = unpack_key_event(pack_key_event(0x41, True, 2))
        self.assertEqual((vk, kdown, mods), (0x41, True, 2))

        cx, cy, shape = unpack_cursor_update(pack_cursor_update(0.3, 0.4, 7))
        self.assertEqual(shape, 7)

        rfps, cfps, qd, fflags = unpack_frame_ack(pack_frame_ack(48, 60, 1, 7))
        self.assertEqual((rfps, cfps, qd, fflags), (48, 60, 1, 7))

        mt, pl = decode_frame(bytes([MsgType.PING]) + b"abc")
        self.assertEqual(mt, MsgType.PING)
        self.assertEqual(pl, b"abc")

    def test_config_store_persistence(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            store = ConfigStore(Path(tmp))
            desk_id = store.config.desk_id
            self.assertEqual(len(desk_id), 9)
            store.config.set_unattended_password("secret123")
            store.config.record_recent_desk("987654321", alias="Work PC", preset="balanced")
            store.save()

            store2 = ConfigStore(Path(tmp))
            self.assertEqual(store2.config.desk_id, desk_id)
            self.assertTrue(store2.config.check_unattended_password("secret123"))
            self.assertEqual(store2.config.saved_desks[0].alias, "Work PC")

    def test_udp_tunnel_fragmentation_loopback(self) -> None:
        async def run_test() -> None:
            s1 = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s2 = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s1.bind(("127.0.0.1", 0))
            s2.bind(("127.0.0.1", 0))
            t1 = P2PUdpTunnel(s1, s2.getsockname())
            t2 = P2PUdpTunnel(s2, s1.getsockname())
            t1.start()
            t2.start()
            try:
                big_payload = b"FRAME_DATA_" * 4000  # ~44 KB > MTU
                await t1.send(big_payload)
                got = await asyncio.wait_for(t2.recv(), timeout=2.0)
                self.assertEqual(got, big_payload)
            finally:
                await t1.close()
                await t2.close()

        asyncio.run(run_test())


if __name__ == "__main__":
    unittest.main()
