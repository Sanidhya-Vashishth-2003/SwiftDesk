"""Low-latency WASAPI loopback system audio capture with silence suppression."""

from __future__ import annotations

import threading
import time
from typing import Callable

import numpy as np

try:
    import pyaudiowpatch as pyaudio
except Exception:
    pyaudio = None


class WasapiLoopbackCapturer:
    """Captures Windows system audio output via WASAPI loopback without Stereo Mix."""

    def __init__(self, on_audio_chunk: Callable[[int, int, bytes], None]) -> None:
        self.on_audio_chunk = on_audio_chunk
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self.sample_rate = 48000
        self.channels = 2
        self.available = pyaudio is not None

    def start(self) -> tuple[int, int] | None:
        if pyaudio is None:
            return None
        try:
            pa = pyaudio.PyAudio()
            default_loopback = pa.get_default_wasapi_loopback()
            self.sample_rate = int(default_loopback["defaultSampleRate"])
            self.channels = min(2, int(default_loopback["maxInputChannels"]) or 2)
            device_index = int(default_loopback["index"])
            pa.terminate()
        except Exception:
            return None

        self._stop.clear()
        self._thread = threading.Thread(
            target=self._run,
            args=(device_index, self.sample_rate, self.channels),
            daemon=True,
            name="wasapi-loopback",
        )
        self._thread.start()
        return self.sample_rate, self.channels

    def _run(self, device_index: int, sr: int, ch: int) -> None:
        pa = pyaudio.PyAudio()
        frames_per_buffer = max(480, int(sr * 0.02))  # 20ms chunks
        stream = None
        try:
            stream = pa.open(
                format=pyaudio.paInt16,
                channels=ch,
                rate=sr,
                input=True,
                input_device_index=device_index,
                frames_per_buffer=frames_per_buffer,
            )
            while not self._stop.is_set():
                try:
                    data = stream.read(frames_per_buffer, exception_on_overflow=False)
                except Exception:
                    time.sleep(0.02)
                    continue
                if not data:
                    continue
                # Silence gate: skip zero-energy frames so idle audio uses 0 bandwidth
                arr = np.frombuffer(data, dtype=np.int16)
                if np.max(np.abs(arr)) < 25:
                    continue
                self.on_audio_chunk(sr, ch, data)
        except Exception:
            pass
        finally:
            if stream is not None:
                try:
                    stream.stop_stream()
                    stream.close()
                except Exception:
                    pass
            pa.terminate()

    def stop(self) -> None:
        self._stop.set()
        if self._thread and self._thread.is_alive():
            self._thread.join(timeout=1.0)
        self._thread = None
