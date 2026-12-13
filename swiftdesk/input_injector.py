"""Zero-overhead Windows SendInput mouse, wheel, keyboard, and quick-action injector."""

from __future__ import annotations

import ctypes
import ctypes.wintypes as wt
from typing import Iterable

from .capture import MonitorInfo
from .protocol import BTN_LEFT, BTN_MIDDLE, BTN_RIGHT, BTN_X1, BTN_X2

user32 = ctypes.windll.user32

INPUT_MOUSE = 0
INPUT_KEYBOARD = 1

MOUSEEVENTF_MOVE = 0x0001
MOUSEEVENTF_LEFTDOWN = 0x0002
MOUSEEVENTF_LEFTUP = 0x0004
MOUSEEVENTF_RIGHTDOWN = 0x0008
MOUSEEVENTF_RIGHTUP = 0x0010
MOUSEEVENTF_MIDDLEDOWN = 0x0020
MOUSEEVENTF_MIDDLEUP = 0x0040
MOUSEEVENTF_XDOWN = 0x0080
MOUSEEVENTF_XUP = 0x0100
MOUSEEVENTF_WHEEL = 0x0800
MOUSEEVENTF_HWHEEL = 0x1000
MOUSEEVENTF_VIRTUALDESK = 0x4000
MOUSEEVENTF_ABSOLUTE = 0x8000

XBUTTON1 = 0x0001
XBUTTON2 = 0x0002

KEYEVENTF_EXTENDEDKEY = 0x0001
KEYEVENTF_KEYUP = 0x0002
KEYEVENTF_UNICODE = 0x0004

EXTENDED_VKS = {
    0x21, 0x22, 0x23, 0x24,  # PgUp, PgDn, End, Home
    0x25, 0x26, 0x27, 0x28,  # Left, Up, Right, Down
    0x2D, 0x2E,              # Ins, Del
    0x5B, 0x5C, 0x5D,        # LWin, RWin, Apps
    0x6F,                    # Numpad Divide
    0x90,                    # NumLock
    0xA3, 0xA5,              # RControl, RMenu (AltGr)
    0x2C,                    # PrintScreen
}


class MOUSEINPUT(ctypes.Structure):
    _fields_ = [
        ("dx", wt.LONG),
        ("dy", wt.LONG),
        ("mouseData", wt.DWORD),
        ("dwFlags", wt.DWORD),
        ("time", wt.DWORD),
        ("dwExtraInfo", ctypes.POINTER(ctypes.c_ulong)),
    ]


class KEYBDINPUT(ctypes.Structure):
    _fields_ = [
        ("wVk", wt.WORD),
        ("wScan", wt.WORD),
        ("dwFlags", wt.DWORD),
        ("time", wt.DWORD),
        ("dwExtraInfo", ctypes.POINTER(ctypes.c_ulong)),
    ]


class HARDWAREINPUT(ctypes.Structure):
    _fields_ = [("uMsg", wt.DWORD), ("wParamL", wt.WORD), ("wParamH", wt.WORD)]


class _INPUT_UNION(ctypes.Union):
    _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT), ("hi", HARDWAREINPUT)]


class INPUT(ctypes.Structure):
    _fields_ = [("type", wt.DWORD), ("union", _INPUT_UNION)]


user32.SendInput.argtypes = [wt.UINT, ctypes.POINTER(INPUT), ctypes.c_int]
user32.SendInput.restype = wt.UINT


def _send_inputs(inputs: Iterable[INPUT]) -> None:
    arr = list(inputs)
    if not arr:
        return
    c_arr = (INPUT * len(arr))(*arr)
    user32.SendInput(len(arr), c_arr, ctypes.sizeof(INPUT))


class InputInjector:
    """Maps normalized viewer coordinates and keycodes to the active Windows desktop."""

    def __init__(self, monitor: MonitorInfo) -> None:
        self.monitor = monitor
        self._pressed_vks: set[int] = set()

    def set_monitor(self, monitor: MonitorInfo) -> None:
        self.monitor = monitor

    def _to_virtual_abs(self, norm_x: float, norm_y: float) -> tuple[int, int]:
        nx = max(0.0, min(1.0, norm_x))
        ny = max(0.0, min(1.0, norm_y))
        px = self.monitor.left + nx * max(1, self.monitor.width - 1)
        py = self.monitor.top + ny * max(1, self.monitor.height - 1)

        vx = user32.GetSystemMetrics(76)  # SM_XVIRTUALSCREEN
        vy = user32.GetSystemMetrics(77)  # SM_YVIRTUALSCREEN
        vw = max(1, user32.GetSystemMetrics(78))  # SM_CXVIRTUALSCREEN
        vh = max(1, user32.GetSystemMetrics(79))  # SM_CYVIRTUALSCREEN

        abs_x = int(((px - vx) * 65535) / max(1, vw - 1)) if vw > 1 else 0
        abs_y = int(((py - vy) * 65535) / max(1, vh - 1)) if vh > 1 else 0
        return max(0, min(65535, abs_x)), max(0, min(65535, abs_y))

    def move_mouse(self, norm_x: float, norm_y: float) -> None:
        ax, ay = self._to_virtual_abs(norm_x, norm_y)
        inp = INPUT(
            type=INPUT_MOUSE,
            union=_INPUT_UNION(
                mi=MOUSEINPUT(
                    dx=ax,
                    dy=ay,
                    mouseData=0,
                    dwFlags=MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK,
                    time=0,
                    dwExtraInfo=None,
                )
            ),
        )
        _send_inputs([inp])

    def mouse_button(self, button: int, down: bool, norm_x: float, norm_y: float) -> None:
        ax, ay = self._to_virtual_abs(norm_x, norm_y)
        flags = MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK
        mouse_data = 0
        if button == BTN_LEFT:
            flags |= MOUSEEVENTF_LEFTDOWN if down else MOUSEEVENTF_LEFTUP
        elif button == BTN_RIGHT:
            flags |= MOUSEEVENTF_RIGHTDOWN if down else MOUSEEVENTF_RIGHTUP
        elif button == BTN_MIDDLE:
            flags |= MOUSEEVENTF_MIDDLEDOWN if down else MOUSEEVENTF_MIDDLEUP
        elif button == BTN_X1:
            flags |= MOUSEEVENTF_XDOWN if down else MOUSEEVENTF_XUP
            mouse_data = XBUTTON1
        elif button == BTN_X2:
            flags |= MOUSEEVENTF_XDOWN if down else MOUSEEVENTF_XUP
            mouse_data = XBUTTON2
        inp = INPUT(
            type=INPUT_MOUSE,
            union=_INPUT_UNION(
                mi=MOUSEINPUT(dx=ax, dy=ay, mouseData=mouse_data, dwFlags=flags, time=0, dwExtraInfo=None)
            ),
        )
        _send_inputs([inp])

    def mouse_wheel(self, dx: int, dy: int, norm_x: float, norm_y: float) -> None:
        ax, ay = self._to_virtual_abs(norm_x, norm_y)
        inputs: list[INPUT] = [
            INPUT(
                type=INPUT_MOUSE,
                union=_INPUT_UNION(
                    mi=MOUSEINPUT(
                        dx=ax,
                        dy=ay,
                        mouseData=0,
                        dwFlags=MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK,
                        time=0,
                        dwExtraInfo=None,
                    )
                ),
            )
        ]
        if dy != 0:
            inputs.append(
                INPUT(
                    type=INPUT_MOUSE,
                    union=_INPUT_UNION(
                        mi=MOUSEINPUT(dx=0, dy=0, mouseData=wt.DWORD(dy).value, dwFlags=MOUSEEVENTF_WHEEL, time=0, dwExtraInfo=None)
                    ),
                )
            )
        if dx != 0:
            inputs.append(
                INPUT(
                    type=INPUT_MOUSE,
                    union=_INPUT_UNION(
                        mi=MOUSEINPUT(dx=0, dy=0, mouseData=wt.DWORD(dx).value, dwFlags=MOUSEEVENTF_HWHEEL, time=0, dwExtraInfo=None)
                    ),
                )
            )
        _send_inputs(inputs)

    def key_event(self, vk: int, down: bool) -> None:
        if vk <= 0 or vk > 254:
            return
        if down:
            self._pressed_vks.add(vk)
        else:
            self._pressed_vks.discard(vk)
        flags = 0 if down else KEYEVENTF_KEYUP
        if vk in EXTENDED_VKS:
            flags |= KEYEVENTF_EXTENDEDKEY
        scan = user32.MapVirtualKeyW(vk, 0)
        inp = INPUT(
            type=INPUT_KEYBOARD,
            union=_INPUT_UNION(ki=KEYBDINPUT(wVk=vk, wScan=scan, dwFlags=flags, time=0, dwExtraInfo=None)),
        )
        _send_inputs([inp])

    def send_unicode_text(self, text: str) -> None:
        inputs: list[INPUT] = []
        for ch in text:
            code = ord(ch)
            inputs.append(
                INPUT(
                    type=INPUT_KEYBOARD,
                    union=_INPUT_UNION(ki=KEYBDINPUT(wVk=0, wScan=code, dwFlags=KEYEVENTF_UNICODE, time=0, dwExtraInfo=None)),
                )
            )
            inputs.append(
                INPUT(
                    type=INPUT_KEYBOARD,
                    union=_INPUT_UNION(
                        ki=KEYBDINPUT(
                            wVk=0,
                            wScan=code,
                            dwFlags=KEYEVENTF_UNICODE | KEYEVENTF_KEYUP,
                            time=0,
                            dwExtraInfo=None,
                        )
                    ),
                )
            )
        _send_inputs(inputs)

    def trigger_special_action(self, action: str) -> None:
        if action == "task_manager":
            for vk in (0x11, 0x10, 0x1B):  # Ctrl + Shift + Esc
                self.key_event(vk, True)
            for vk in (0x1B, 0x10, 0x11):
                self.key_event(vk, False)
        elif action == "show_desktop":
            self.key_event(0x5B, True)  # LWin
            self.key_event(0x44, True)  # D
            self.key_event(0x44, False)
            self.key_event(0x5B, False)
        elif action == "alt_tab":
            self.key_event(0x12, True)  # Alt
            self.key_event(0x09, True)  # Tab
            self.key_event(0x09, False)
            self.key_event(0x12, False)
        elif action == "lock_screen":
            user32.LockWorkStation()
        elif action == "win_run":
            self.key_event(0x5B, True)
            self.key_event(0x52, True)  # R
            self.key_event(0x52, False)
            self.key_event(0x5B, False)

    def release_all(self) -> None:
        for vk in list(self._pressed_vks):
            self.key_event(vk, False)
        self._pressed_vks.clear()
