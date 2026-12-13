"""Hardware/software H.264 encoder, SPS parser, and screen capture verification tests."""

from __future__ import annotations

import unittest

from swiftdesk.capture import ScreenCapturer, enumerate_monitors, get_cursor_state
from swiftdesk.encoder import H264Encoder, extract_avc_codec_string


class TestEncoderAndCapture(unittest.TestCase):
    def test_monitor_enumeration_and_cursor(self) -> None:
        mons = enumerate_monitors()
        self.assertGreaterEqual(len(mons), 1)
        self.assertGreater(mons[0].width, 0)
        self.assertGreater(mons[0].height, 0)
        nx, ny, shape, vis = get_cursor_state(mons[0])
        self.assertTrue(0.0 <= nx <= 1.0)
        self.assertTrue(0.0 <= ny <= 1.0)
        self.assertGreaterEqual(shape, 0)

    def test_capture_and_encode_h264(self) -> None:
        cap = ScreenCapturer(0)
        try:
            frame = cap.grab(force=True)
            self.assertIsNotNone(frame)
            assert frame is not None
            h, w, c = frame.shape
            self.assertEqual(c, 4)

            enc = H264Encoder(w, h, preset_name="ultra", prefer_hardware=True)
            try:
                pkts = enc.encode_bgra(frame, force_keyframe=True)
                self.assertGreaterEqual(len(pkts), 1)
                is_key, nal, enc_us = pkts[0]
                self.assertTrue(is_key)
                self.assertGreater(len(nal), 20)
                codec_str = extract_avc_codec_string(nal) or enc.avc_codec_string
                self.assertTrue(codec_str.startswith("avc1."))
            finally:
                enc.close()
        finally:
            cap.close()


if __name__ == "__main__":
    unittest.main()
