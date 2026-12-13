"""Compact binary wire protocol for low-latency remote desktop transport."""

from __future__ import annotations

import json
import struct
from enum import IntEnum
from typing import Any


class MsgType(IntEnum):
    # Handshake & Control (1-19)
    HELLO = 1
    HELLO_ACK = 2
    AUTH_CHALLENGE = 3
    AUTH_RESPONSE = 4
    AUTH_RESULT = 5
    PING = 6
    PONG = 7
    SESSION_CLOSE = 8
    HELLO_RESUME = 9
    HELLO_RESUME_ACK = 10

    # Media Config & Video/Audio (20-39)
    VIDEO_CONFIG = 20
    VIDEO_FRAME = 21
    REQUEST_KEYFRAME = 22
    SET_QUALITY = 23
    SET_MONITOR = 24
    AUDIO_CONFIG = 25
    AUDIO_FRAME = 26
    TOGGLE_AUDIO = 27
    IMAGE_FRAME = 28
    FRAME_ACK = 29

    # Input & Cursor (40-59)
    MOUSE_MOVE = 40
    MOUSE_BUTTON = 41
    MOUSE_WHEEL = 42
    KEY_EVENT = 43
    TEXT_INPUT = 44
    SPECIAL_ACTION = 45
    CURSOR_UPDATE = 46

    # Collaboration & Files (60-89)
    CLIPBOARD_TEXT = 60
    CHAT_MESSAGE = 61
    FILE_LIST_REQ = 62
    FILE_LIST_RESP = 63
    FILE_UPLOAD_START = 64
    FILE_DOWNLOAD_REQ = 65
    FILE_CHUNK = 66
    FILE_DONE = 67
    FILE_ERROR = 68

    # Telemetry (90-99)
    HOST_STATS = 90


# Mouse button codes
BTN_LEFT = 0
BTN_RIGHT = 1
BTN_MIDDLE = 2
BTN_X1 = 3
BTN_X2 = 4


def encode_frame(msg_type: int, payload: bytes = b"") -> bytes:
    return bytes((msg_type,)) + payload


def decode_frame(data: bytes) -> tuple[int, bytes]:
    if not data:
        raise ValueError("Empty protocol frame")
    return data[0], data[1:]


def encode_json_frame(msg_type: int, obj: dict[str, Any]) -> bytes:
    return encode_frame(msg_type, json.dumps(obj, separators=(",", ":")).encode("utf-8"))


def decode_json_payload(payload: bytes) -> dict[str, Any]:
    return json.loads(payload.decode("utf-8"))


# Binary video header: flags(1B: bit0=keyframe) + timestamp_us(8B Q) + width(2B H) + height(2B H) + encode_us(4B I)
_VIDEO_HDR = struct.Struct(">BQHHI")


def pack_video_frame(is_keyframe: bool, timestamp_us: int, width: int, height: int, encode_us: int, nal_bytes: bytes) -> bytes:
    flags = 1 if is_keyframe else 0
    return _VIDEO_HDR.pack(flags, timestamp_us, width, height, encode_us) + nal_bytes


def unpack_video_frame(payload: bytes) -> tuple[bool, int, int, int, int, bytes]:
    flags, ts_us, w, h, enc_us = _VIDEO_HDR.unpack_from(payload, 0)
    return bool(flags & 1), ts_us, w, h, enc_us, payload[_VIDEO_HDR.size :]


# Binary audio header: timestamp_us(8B Q) + sample_rate(4B I) + channels(1B B)
_AUDIO_HDR = struct.Struct(">QIB")


def pack_audio_frame(timestamp_us: int, sample_rate: int, channels: int, pcm_or_opus: bytes) -> bytes:
    return _AUDIO_HDR.pack(timestamp_us, sample_rate, channels) + pcm_or_opus


def unpack_audio_frame(payload: bytes) -> tuple[int, int, int, bytes]:
    ts_us, sr, ch = _AUDIO_HDR.unpack_from(payload, 0)
    return ts_us, sr, ch, payload[_AUDIO_HDR.size :]


# Binary mouse/key packets (ultra-small for 0-lag input)
_MOUSE_MOVE_STRUCT = struct.Struct(">ff")  # normalized x, y in [0.0, 1.0]
_MOUSE_BTN_STRUCT = struct.Struct(">BBff")  # button, down(1/0), x, y
_MOUSE_WHEEL_STRUCT = struct.Struct(">hhff")  # dx, dy, x, y
_KEY_STRUCT = struct.Struct(">HBB")  # vk_code, down(1/0), modifiers
_CURSOR_STRUCT = struct.Struct(">ffB")  # norm x, norm y, shape_id
_FRAME_ACK_STRUCT = struct.Struct(">BBBH")  # rendered_fps, cap_fps, queue_depth, flags


def pack_frame_ack(rendered_fps: int, cap_fps: int, queue_depth: int, flags: int = 0) -> bytes:
    return _FRAME_ACK_STRUCT.pack(
        max(0, min(255, rendered_fps)),
        max(1, min(120, cap_fps)),
        max(0, min(255, queue_depth)),
        flags & 0xFFFF,
    )


def unpack_frame_ack(payload: bytes) -> tuple[int, int, int, int]:
    return _FRAME_ACK_STRUCT.unpack_from(payload, 0)


def pack_mouse_move(x: float, y: float) -> bytes:
    return _MOUSE_MOVE_STRUCT.pack(x, y)


def unpack_mouse_move(payload: bytes) -> tuple[float, float]:
    return _MOUSE_MOVE_STRUCT.unpack(payload)


def pack_mouse_button(button: int, down: bool, x: float, y: float) -> bytes:
    return _MOUSE_BTN_STRUCT.pack(button, 1 if down else 0, x, y)


def unpack_mouse_button(payload: bytes) -> tuple[int, bool, float, float]:
    b, d, x, y = _MOUSE_BTN_STRUCT.unpack(payload)
    return b, bool(d), x, y


def pack_mouse_wheel(dx: int, dy: int, x: float, y: float) -> bytes:
    return _MOUSE_WHEEL_STRUCT.pack(dx, dy, x, y)


def unpack_mouse_wheel(payload: bytes) -> tuple[int, int, float, float]:
    return _MOUSE_WHEEL_STRUCT.unpack(payload)


def pack_key_event(vk: int, down: bool, mods: int = 0) -> bytes:
    return _KEY_STRUCT.pack(vk & 0xFFFF, 1 if down else 0, mods & 0xFF)


def unpack_key_event(payload: bytes) -> tuple[int, bool, int]:
    vk, d, mods = _KEY_STRUCT.unpack(payload)
    return vk, bool(d), mods


def pack_cursor_update(x: float, y: float, shape_id: int) -> bytes:
    return _CURSOR_STRUCT.pack(x, y, shape_id & 0xFF)


def unpack_cursor_update(payload: bytes) -> tuple[float, float, int]:
    return _CURSOR_STRUCT.unpack(payload)
