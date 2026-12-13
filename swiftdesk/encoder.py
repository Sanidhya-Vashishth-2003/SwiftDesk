"""Hardware-accelerated H.264 encoder (NVENC / AMF / QuickSync -> libx264 fallback)."""

from __future__ import annotations

import time
from dataclasses import dataclass
from fractions import Fraction
from typing import Any

import av
import numpy as np


@dataclass(frozen=True)
class QualityPreset:
    name: str
    max_width: int
    fps: int
    bitrate: int
    crf: int


QUALITY_PRESETS: dict[str, QualityPreset] = {
    "ultra": QualityPreset(name="ultra", max_width=1440, fps=60, bitrate=4_500_000, crf=25),
    "balanced": QualityPreset(name="balanced", max_width=1920, fps=60, bitrate=7_000_000, crf=21),
    "crisp": QualityPreset(name="crisp", max_width=3840, fps=35, bitrate=14_000_000, crf=16),
}


def _even_dimensions(src_w: int, src_h: int, max_w: int) -> tuple[int, int]:
    if src_w > max_w > 0:
        scale = max_w / src_w
        w = int(src_w * scale)
        h = int(src_h * scale)
    else:
        w, h = src_w, src_h
    w = max(64, w & ~1)
    h = max(64, h & ~1)
    return w, h


def extract_avc_codec_string(annexb: bytes) -> str | None:
    """Parse SPS NAL unit from Annex-B bytes into WebCodecs 'avc1.PPCCLL' codec string."""
    n = len(annexb)
    i = 0
    while i < n - 6:
        if annexb[i] == 0 and annexb[i + 1] == 0:
            sc_len = 0
            if annexb[i + 2] == 1:
                sc_len = 3
            elif i + 3 < n and annexb[i + 2] == 0 and annexb[i + 3] == 1:
                sc_len = 4
            if sc_len:
                nal_start = i + sc_len
                if nal_start + 3 < n and (annexb[nal_start] & 0x1F) == 7:
                    prof = annexb[nal_start + 1]
                    compat = annexb[nal_start + 2]
                    level = annexb[nal_start + 3]
                    return f"avc1.{prof:02X}{compat:02X}{level:02X}"
                i = nal_start
                continue
        i += 1
    return None


def contains_sps(annexb: bytes) -> bool:
    return extract_avc_codec_string(annexb) is not None


class H264Encoder:
    """Zero-latency H.264 stream encoder probing GPU encoders first."""

    def __init__(self, src_width: int, src_height: int, preset_name: str = "ultra", prefer_hardware: bool = True) -> None:
        self.src_width = src_width
        self.src_height = src_height
        self.prefer_hardware = prefer_hardware
        self.preset = QUALITY_PRESETS.get(preset_name, QUALITY_PRESETS["ultra"])
        self.out_width, self.out_height = _even_dimensions(src_width, src_height, self.preset.max_width)
        self.codec_name = "libx264"
        self.avc_codec_string = "avc1.42C020"
        self._ctx: Any = None
        self._extradata: bytes = b""
        self._pts = 0
        self._open_best_codec()

    def _open_best_codec(self) -> None:
        self.close()
        candidates: list[tuple[str, str, dict[str, str]]] = []
        if self.prefer_hardware:
            candidates.extend(
                [
                    (
                        "h264_nvenc",
                        "nv12",
                        {"preset": "p1", "tune": "ull", "zerolatency": "1", "rc": "cbr", "bf": "0"},
                    ),
                    (
                        "h264_amf",
                        "nv12",
                        {"usage": "ultralowlatency", "quality": "speed", "rc": "cbr"},
                    ),
                    (
                        "h264_qsv",
                        "nv12",
                        {"preset": "veryfast", "async_depth": "1", "look_ahead": "0", "low_power": "1"},
                    ),
                ]
            )
        candidates.append(
            (
                "libx264",
                "yuv420p",
                {
                    "preset": "ultrafast",
                    "tune": "zerolatency",
                    "profile": "baseline",
                    "crf": str(self.preset.crf),
                    "x264-params": "repeat-headers=1:bframes=0:scenecut=0",
                },
            )
        )

        for name, pix_fmt, opts in candidates:
            if name not in av.codecs_available:
                continue
            try:
                ctx = av.CodecContext.create(name, "w")
                ctx.width = self.out_width
                ctx.height = self.out_height
                ctx.pix_fmt = pix_fmt
                ctx.time_base = Fraction(1, self.preset.fps)
                ctx.framerate = Fraction(self.preset.fps, 1)
                ctx.max_b_frames = 0
                ctx.gop_size = self.preset.fps * 2
                if name != "libx264":
                    ctx.bit_rate = self.preset.bitrate
                ctx.options = dict(opts)
                ctx.open()
                self._ctx = ctx
                self.codec_name = name
                self._extradata = bytes(ctx.extradata) if ctx.extradata else b""
                parsed = extract_avc_codec_string(self._extradata)
                if parsed:
                    self.avc_codec_string = parsed
                return
            except Exception:
                # Try QSV without low_power if driver refuses low_power
                if name == "h264_qsv" and "low_power" in opts:
                    try:
                        ctx = av.CodecContext.create(name, "w")
                        ctx.width = self.out_width
                        ctx.height = self.out_height
                        ctx.pix_fmt = pix_fmt
                        ctx.time_base = Fraction(1, self.preset.fps)
                        ctx.framerate = Fraction(self.preset.fps, 1)
                        ctx.max_b_frames = 0
                        ctx.gop_size = self.preset.fps * 2
                        ctx.bit_rate = self.preset.bitrate
                        opts2 = {k: v for k, v in opts.items() if k != "low_power"}
                        ctx.options = opts2
                        ctx.open()
                        self._ctx = ctx
                        self.codec_name = name
                        self._extradata = bytes(ctx.extradata) if ctx.extradata else b""
                        parsed = extract_avc_codec_string(self._extradata)
                        if parsed:
                            self.avc_codec_string = parsed
                        return
                    except Exception:
                        pass
                continue
        raise RuntimeError("No working H.264 encoder available in PyAV")

    def reconfigure(self, src_width: int, src_height: int, preset_name: str) -> None:
        self.src_width = src_width
        self.src_height = src_height
        self.preset = QUALITY_PRESETS.get(preset_name, QUALITY_PRESETS["ultra"])
        self.out_width, self.out_height = _even_dimensions(src_width, src_height, self.preset.max_width)
        self._pts = 0
        self._open_best_codec()

    def encode_bgra(self, bgra: np.ndarray, force_keyframe: bool = False) -> list[tuple[bool, bytes, int]]:
        """Encode a BGRA frame and return list of (is_keyframe, annexb_bytes, encode_us)."""
        if self._ctx is None:
            return []
        t0 = time.perf_counter()
        if force_keyframe and self._pts > 0 and self.codec_name != "libx264":
            # Hardware encoders sometimes ignore PictureType.I; quick reopen guarantees clean IDR+SPS/PPS
            self._pts = 0
            self._open_best_codec()

        frame = av.VideoFrame.from_ndarray(bgra, format="bgra")
        if frame.width != self.out_width or frame.height != self.out_height or frame.format.name != self._ctx.pix_fmt:
            frame = frame.reformat(self.out_width, self.out_height, self._ctx.pix_fmt)
        frame.pts = self._pts
        self._pts += 1
        if force_keyframe:
            frame.pict_type = av.video.frame.PictureType.I

        pkts = self._ctx.encode(frame)
        enc_us = int((time.perf_counter() - t0) * 1_000_000)
        results: list[tuple[bool, bytes, int]] = []
        for p in pkts:
            raw = bytes(p)
            if not raw:
                continue
            is_key = bool(p.is_keyframe)
            if is_key:
                if self._extradata and not contains_sps(raw):
                    raw = self._extradata + raw
                parsed = extract_avc_codec_string(raw)
                if parsed:
                    self.avc_codec_string = parsed
            results.append((is_key, raw, enc_us))
        return results

    def close(self) -> None:
        if self._ctx is not None:
            try:
                self._ctx.close()
            except Exception:
                pass
            self._ctx = None
