"""Ultra-fast Windows screen capture (DXGI Desktop Duplication + GDI fallback) & cursor tracking."""

from __future__ import annotations

import ctypes
import ctypes.wintypes as wt
from dataclasses import dataclass
from typing import Any

import numpy as np

try:
    import dxcam
except Exception:
    dxcam = None

user32 = ctypes.windll.user32
gdi32 = ctypes.windll.gdi32

try:
    # Per-monitor DPI awareness (Windows 8.1+)
    ctypes.windll.shcore.SetProcessDpiAwareness(2)
except Exception:
    try:
        user32.SetProcessDPIAware()
    except Exception:
        pass


class RECT(ctypes.Structure):
    _fields_ = [("left", wt.LONG), ("top", wt.LONG), ("right", wt.LONG), ("bottom", wt.LONG)]


class MONITORINFOEXW(ctypes.Structure):
    _fields_ = [
        ("cbSize", wt.DWORD),
        ("rcMonitor", RECT),
        ("rcWork", RECT),
        ("dwFlags", wt.DWORD),
        ("szDevice", wt.WCHAR * 32),
    ]


class BITMAPINFOHEADER(ctypes.Structure):
    _fields_ = [
        ("biSize", wt.DWORD),
        ("biWidth", wt.LONG),
        ("biHeight", wt.LONG),
        ("biPlanes", wt.WORD),
        ("biBitCount", wt.WORD),
        ("biCompression", wt.DWORD),
        ("biSizeImage", wt.DWORD),
        ("biXPelsPerMeter", wt.LONG),
        ("biYPelsPerMeter", wt.LONG),
        ("biClrUsed", wt.DWORD),
        ("biClrImportant", wt.DWORD),
    ]


class POINT(ctypes.Structure):
    _fields_ = [("x", wt.LONG), ("y", wt.LONG)]


class CURSORINFO(ctypes.Structure):
    _fields_ = [
        ("cbSize", wt.DWORD),
        ("flags", wt.DWORD),
        ("hCursor", wt.HANDLE),
        ("ptScreenPos", POINT),
    ]


user32.GetDC.argtypes = [wt.HWND]
user32.GetDC.restype = wt.HDC
user32.ReleaseDC.argtypes = [wt.HWND, wt.HDC]
user32.ReleaseDC.restype = ctypes.c_int
gdi32.CreateCompatibleDC.argtypes = [wt.HDC]
gdi32.CreateCompatibleDC.restype = wt.HDC
gdi32.SelectObject.argtypes = [wt.HDC, wt.HGDIOBJ]
gdi32.SelectObject.restype = wt.HGDIOBJ
gdi32.BitBlt.argtypes = [
    wt.HDC,
    ctypes.c_int,
    ctypes.c_int,
    ctypes.c_int,
    ctypes.c_int,
    wt.HDC,
    ctypes.c_int,
    ctypes.c_int,
    wt.DWORD,
]
gdi32.BitBlt.restype = wt.BOOL
gdi32.DeleteObject.argtypes = [wt.HGDIOBJ]
gdi32.DeleteObject.restype = wt.BOOL
gdi32.DeleteDC.argtypes = [wt.HDC]
gdi32.DeleteDC.restype = wt.BOOL

gdi32.CreateDIBSection.argtypes = [
    wt.HDC,
    ctypes.c_void_p,
    wt.UINT,
    ctypes.POINTER(ctypes.c_void_p),
    wt.HANDLE,
    wt.DWORD,
]
gdi32.CreateDIBSection.restype = wt.HBITMAP
user32.LoadCursorW.argtypes = [wt.HINSTANCE, wt.LPCWSTR]
user32.LoadCursorW.restype = wt.HANDLE


# Standard Windows cursor IDs mapped to compact shape indices (matching UI CSS cursor list)
_STD_CURSOR_MAP: dict[int, int] = {}
for _shape_idx, _idc in enumerate(
    [
        32512,  # 0: IDC_ARROW -> default
        32513,  # 1: IDC_IBEAM -> text
        32649,  # 2: IDC_HAND -> pointer
        32514,  # 3: IDC_WAIT -> wait
        32515,  # 4: IDC_CROSS -> crosshair
        32642,  # 5: IDC_SIZENWSE -> nwse-resize
        32643,  # 6: IDC_SIZENESW -> nesw-resize
        32644,  # 7: IDC_SIZEWE -> ew-resize
        32645,  # 8: IDC_SIZENS -> ns-resize
        32646,  # 9: IDC_SIZEALL -> move
        32648,  # 10: IDC_NO -> not-allowed
        32650,  # 11: IDC_APPSTARTING -> progress
    ]
):
    h = user32.LoadCursorW(None, ctypes.cast(ctypes.c_void_p(_idc), wt.LPCWSTR))
    if h:
        _STD_CURSOR_MAP[int(h)] = _shape_idx


@dataclass
class MonitorInfo:
    index: int
    name: str
    left: int
    top: int
    width: int
    height: int
    is_primary: bool


def enumerate_monitors() -> list[MonitorInfo]:
    """Enumerate active physical monitors in virtual desktop coordinates."""
    monitors: list[MonitorInfo] = []
    MONITORENUMPROC = ctypes.WINFUNCTYPE(wt.BOOL, wt.HMONITOR, wt.HDC, ctypes.POINTER(RECT), wt.LPARAM)

    def _cb(hmon: int, hdc: int, lprect: Any, lparam: int) -> bool:
        mi = MONITORINFOEXW()
        mi.cbSize = ctypes.sizeof(MONITORINFOEXW)
        if user32.GetMonitorInfoW(hmon, ctypes.byref(mi)):
            r = mi.rcMonitor
            monitors.append(
                MonitorInfo(
                    index=len(monitors),
                    name=mi.szDevice or f"Display {len(monitors) + 1}",
                    left=int(r.left),
                    top=int(r.top),
                    width=int(r.right - r.left),
                    height=int(r.bottom - r.top),
                    is_primary=bool(mi.dwFlags & 1),
                )
            )
        return True

    user32.EnumDisplayMonitors(0, 0, MONITORENUMPROC(_cb), 0)
    if not monitors:
        w = user32.GetSystemMetrics(0)
        h = user32.GetSystemMetrics(1)
        monitors.append(MonitorInfo(0, "Primary Display", 0, 0, w, h, True))
    # Sort so primary monitor is index 0
    monitors.sort(key=lambda m: (not m.is_primary, m.left, m.top))
    for i, m in enumerate(monitors):
        m.index = i
    return monitors


def get_virtual_screen_bounds() -> MonitorInfo:
    """Return bounding rectangle covering all monitors."""
    left = user32.GetSystemMetrics(76)  # SM_XVIRTUALSCREEN
    top = user32.GetSystemMetrics(77)  # SM_YVIRTUALSCREEN
    w = user32.GetSystemMetrics(78)  # SM_CXVIRTUALSCREEN
    h = user32.GetSystemMetrics(79)  # SM_CYVIRTUALSCREEN
    if w <= 0 or h <= 0:
        w = user32.GetSystemMetrics(0)
        h = user32.GetSystemMetrics(1)
        left, top = 0, 0
    return MonitorInfo(-1, "All Displays", left, top, w, h, False)


def get_cursor_state(monitor: MonitorInfo) -> tuple[float, float, int, bool]:
    """Return normalized (x, y) within monitor, cursor shape ID, and visibility."""
    ci = CURSORINFO()
    ci.cbSize = ctypes.sizeof(CURSORINFO)
    if not user32.GetCursorInfo(ctypes.byref(ci)):
        return 0.5, 0.5, 0, False
    visible = bool(ci.flags & 1)
    nx = (ci.ptScreenPos.x - monitor.left) / max(1, monitor.width)
    ny = (ci.ptScreenPos.y - monitor.top) / max(1, monitor.height)
    nx = max(0.0, min(1.0, nx))
    ny = max(0.0, min(1.0, ny))
    shape_id = _STD_CURSOR_MAP.get(int(ci.hCursor or 0), 0)
    return nx, ny, shape_id, visible


class GDICapturer:
    """Fast CreateDIBSection BitBlt screen capturer (fallback & multi-monitor span)."""

    def __init__(self, monitor: MonitorInfo) -> None:
        self.monitor = monitor
        self._hdc_src = user32.GetDC(0)
        self._hdc_mem = gdi32.CreateCompatibleDC(self._hdc_src)
        bmi = BITMAPINFOHEADER()
        bmi.biSize = ctypes.sizeof(BITMAPINFOHEADER)
        bmi.biWidth = monitor.width
        bmi.biHeight = -monitor.height  # top-down BGRA
        bmi.biPlanes = 1
        bmi.biBitCount = 32
        bmi.biCompression = 0
        self._bits = ctypes.c_void_p()
        self._hbmp = gdi32.CreateDIBSection(self._hdc_mem, ctypes.byref(bmi), 0, ctypes.byref(self._bits), None, 0)
        gdi32.SelectObject(self._hdc_mem, self._hbmp)
        self._buf = np.ctypeslib.as_array(
            (ctypes.c_uint8 * (monitor.width * monitor.height * 4)).from_address(self._bits.value)
        ).reshape((monitor.height, monitor.width, 4))
        self._last_sample: bytes | None = None

    def grab(self, force: bool = False) -> np.ndarray | None:
        gdi32.BitBlt(
            self._hdc_mem,
            0,
            0,
            self.monitor.width,
            self.monitor.height,
            self._hdc_src,
            self.monitor.left,
            self.monitor.top,
            0x00CC0020,  # SRCCOPY
        )
        # Ultra-fast change detection via strided sub-sample (~0.2ms)
        sample = self._buf[::16, ::16, :3].tobytes()
        if not force and self._last_sample == sample:
            return None
        self._last_sample = sample
        return self._buf.copy()

    def close(self) -> None:
        if self._hbmp:
            gdi32.DeleteObject(self._hbmp)
            self._hbmp = None
        if self._hdc_mem:
            gdi32.DeleteDC(self._hdc_mem)
            self._hdc_mem = None
        if self._hdc_src:
            user32.ReleaseDC(0, self._hdc_src)
            self._hdc_src = None


class ScreenCapturer:
    """DXGI Desktop Duplication capturer with seamless GDI fallback."""

    def __init__(self, monitor_index: int = 0) -> None:
        self.monitors = enumerate_monitors()
        self.monitor_index = monitor_index
        self.active_monitor = self._resolve_monitor(monitor_index)
        self._dx: Any = None
        self._gdi: GDICapturer | None = None
        self._last_frame: np.ndarray | None = None
        self.backend_name = "gdi"
        self._init_backend()

    def _resolve_monitor(self, idx: int) -> MonitorInfo:
        if idx == -1 and len(self.monitors) > 1:
            return get_virtual_screen_bounds()
        for m in self.monitors:
            if m.index == idx:
                return m
        return self.monitors[0]

    def _init_backend(self) -> None:
        self.close()
        if dxcam is not None and self.active_monitor.index >= 0:
            try:
                # Map monitor index to dxcam output_idx safely
                self._dx = dxcam.create(output_idx=self.active_monitor.index, output_color="BGRA")
                if self._dx is not None:
                    self.backend_name = "dxgi"
                    return
            except Exception:
                self._dx = None
        self._gdi = GDICapturer(self.active_monitor)
        self.backend_name = "gdi"

    def switch_monitor(self, monitor_index: int) -> MonitorInfo:
        self.monitors = enumerate_monitors()
        self.monitor_index = monitor_index
        self.active_monitor = self._resolve_monitor(monitor_index)
        self._last_frame = None
        self._init_backend()
        return self.active_monitor

    def grab(self, force: bool = False) -> np.ndarray | None:
        """Grab a BGRA numpy array if changed (or if force=True), else None."""
        if self._dx is not None:
            try:
                frame = self._dx.grab()
                if frame is not None:
                    self._last_frame = frame
                    return frame
                if force:
                    if self._last_frame is not None:
                        return self._last_frame
                    # Grab via temporary GDI if DXGI hasn't delivered initial frame yet
                    tmp_gdi = GDICapturer(self.active_monitor)
                    try:
                        frame = tmp_gdi.grab(force=True)
                        if frame is not None:
                            self._last_frame = frame
                        return frame
                    finally:
                        tmp_gdi.close()
                return None
            except Exception:
                # Fall back to GDI transparently if DXGI loses desktop (e.g., UAC/lock)
                self._dx = None
                self._gdi = GDICapturer(self.active_monitor)
                self.backend_name = "gdi"

        if self._gdi is not None:
            frame = self._gdi.grab(force=force)
            if frame is not None:
                self._last_frame = frame
            return frame
        return None

    def close(self) -> None:
        if self._dx is not None:
            dx = self._dx
            self._dx = None
            try:
                dx.release()
            except Exception:
                pass
            del dx
        if self._gdi is not None:
            self._gdi.close()
            self._gdi = None
