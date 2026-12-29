"""Configuration, melonDS.toml patching, hotkey mapping, and Auto Fast Forward helpers."""

from __future__ import annotations

import ctypes
from ctypes import wintypes
import json
import os
import re
import sys
import tempfile
import time
import tomllib
from typing import Any

SETTINGS_FILENAME = "launcher_settings.json"

SPEED_OPTIONS: tuple[tuple[str, float, str], ...] = (
    ("1.5x", 90.0, "1.5x (90 FPS)"),
    ("2x", 120.0, "2x (120 FPS)"),
    ("3x", 180.0, "3x (180 FPS)"),
    ("4x", 240.0, "4x (240 FPS)"),
    ("max", 1000.0, "Max"),
)
SPEED_TO_FPS: dict[str, float] = {key: fps for key, fps, _ in SPEED_OPTIONS}
SPEED_TO_LABEL: dict[str, str] = {key: label for key, _, label in SPEED_OPTIONS}

DEFAULT_SPEED = "3x"
DEFAULT_AUTO_FF = False
DEFAULT_HOTKEY_QT = 16777217  # Qt::Key_Tab (0x01000001)
DEFAULT_HOTKEY_LABEL = "Tab"

DS_BUTTON_KEYS: tuple[str, ...] = (
    "A", "B", "X", "Y", "L", "R", "Start", "Select", "Up", "Down", "Left", "Right"
)

_MODIFIER_KEYSYMS = frozenset({
    "Shift_L", "Shift_R",
    "Control_L", "Control_R",
    "Alt_L", "Alt_R",
    "Win_L", "Win_R",
    "Super_L", "Super_R",
    "Meta_L", "Meta_R",
    "Hyper_L", "Hyper_R",
    "Menu", "Mode_switch", "ISO_Level3_Shift",
    "Escape",
})

_MODIFIER_VKS = frozenset({
    0x10, 0x11, 0x12,  # Shift, Control, Alt
    0xA0, 0xA1, 0xA2, 0xA3, 0xA4, 0xA5,  # L/R Shift, Control, Alt
    0x5B, 0x5C, 0x5D,  # LWin, RWin, Apps
    0x1B,  # Escape
})

# (qt_code, vk_code, display_label, tk_keysyms, is_extended_key)
_KEY_TABLE: list[tuple[int, int, str, tuple[str, ...], bool]] = [
    (0x01000001, 0x09, "Tab", ("Tab", "ISO_Left_Tab"), False),
    (0x20, 0x20, "Space", ("space",), False),
    (0x60, 0xC0, "`", ("grave", "asciitilde"), False),
    (0x01000024, 0x14, "CapsLock", ("Caps_Lock",), False),
    (0x01000003, 0x08, "Backspace", ("BackSpace",), False),
    (0x01000004, 0x0D, "Enter", ("Return",), False),
    (0x01000006, 0x2D, "Insert", ("Insert",), True),
    (0x01000007, 0x2E, "Delete", ("Delete",), True),
    (0x01000008, 0x13, "Pause", ("Pause", "Break"), False),
    (0x01000010, 0x24, "Home", ("Home",), True),
    (0x01000011, 0x23, "End", ("End",), True),
    (0x01000012, 0x25, "Left", ("Left",), True),
    (0x01000013, 0x26, "Up", ("Up",), True),
    (0x01000014, 0x27, "Right", ("Right",), True),
    (0x01000015, 0x28, "Down", ("Down",), True),
    (0x01000016, 0x21, "PageUp", ("Prior", "Page_Up"), True),
    (0x01000017, 0x22, "PageDown", ("Next", "Page_Down"), True),
    (0x01000026, 0x91, "ScrollLock", ("Scroll_Lock",), False),
    (0x2D, 0xBD, "-", ("minus", "underscore"), False),
    (0x3D, 0xBB, "=", ("equal", "plus"), False),
    (0x5B, 0xDB, "[", ("bracketleft", "braceleft"), False),
    (0x5D, 0xDD, "]", ("bracketright", "braceright"), False),
    (0x5C, 0xDC, "\\", ("backslash", "bar"), False),
    (0x3B, 0xBA, ";", ("semicolon", "colon"), False),
    (0x27, 0xDE, "'", ("apostrophe", "quotedbl"), False),
    (0x2C, 0xBC, ",", ("comma", "less"), False),
    (0x2E, 0xBE, ".", ("period", "greater"), False),
    (0x2F, 0xBF, "/", ("slash", "question"), False),
]

for _i in range(1, 13):
    _KEY_TABLE.append((0x01000030 + (_i - 1), 0x70 + (_i - 1), f"F{_i}", (f"F{_i}",), False))

for _code in range(ord("A"), ord("Z") + 1):
    _ch = chr(_code)
    _KEY_TABLE.append((_code, _code, _ch, (_ch, _ch.lower()), False))

for _code in range(ord("0"), ord("9") + 1):
    _ch = chr(_code)
    _KEY_TABLE.append((_code, _code, _ch, (_ch,), False))

_KEYSYM_TO_QT: dict[str, int] = {}
_VK_TO_QT: dict[int, int] = {}
_QT_TO_VK: dict[int, int] = {}
_QT_TO_LABEL: dict[int, str] = {}
_QT_EXTENDED: set[int] = set()

for _qt, _vk, _label, _keysyms, _ext in _KEY_TABLE:
    _QT_TO_VK[_qt] = _vk
    _QT_TO_LABEL[_qt] = _label
    _VK_TO_QT[_vk] = _qt
    if _ext:
        _QT_EXTENDED.add(_qt)
    for _ks in _keysyms:
        _KEYSYM_TO_QT[_ks] = _qt
        _KEYSYM_TO_QT[_ks.lower()] = _qt

# Numpad VK fallbacks (when NumLock is active or user taps numpad)
for _n in range(10):
    _VK_TO_QT[0x60 + _n] = ord("0") + _n
    _KEYSYM_TO_QT[f"KP_{_n}"] = ord("0") + _n
    _KEYSYM_TO_QT[f"kp_{_n}"] = ord("0") + _n


def qt_key_to_vk(qt_code: int) -> int | None:
    """Convert a Qt::Key integer code to a Windows Virtual-Key (VK_*) code."""
    try:
        code = int(qt_code)
    except (TypeError, ValueError):
        return None
    return _QT_TO_VK.get(code)


def qt_key_to_label(qt_code: int) -> str:
    """Return a clean human-readable label for a Qt::Key code."""
    try:
        code = int(qt_code)
    except (TypeError, ValueError):
        return DEFAULT_HOTKEY_LABEL
    if code in _QT_TO_LABEL:
        return _QT_TO_LABEL[code]
    if 33 <= code <= 126:
        return chr(code)
    return f"Key {code}"


def tk_event_to_qt_key(event: Any) -> int | None:
    """Convert a Tkinter KeyPress event to a single non-modifier Qt::Key integer, or None."""
    keysym = getattr(event, "keysym", "") or ""
    if keysym in _MODIFIER_KEYSYMS:
        return None

    keycode = getattr(event, "keycode", None)
    if isinstance(keycode, int) and keycode in _MODIFIER_VKS:
        return None

    if keysym:
        if keysym in _KEYSYM_TO_QT:
            return _KEYSYM_TO_QT[keysym]
        if keysym.lower() in _KEYSYM_TO_QT:
            return _KEYSYM_TO_QT[keysym.lower()]

    # Windows VK fallback (crucial when Vietnamese IME like Unikey/EVKey sets keysym='??')
    if isinstance(keycode, int) and keycode in _VK_TO_QT:
        return _VK_TO_QT[keycode]

    return None


def default_launcher_settings() -> dict[str, Any]:
    return {
        "fast_forward_speed": DEFAULT_SPEED,
        "auto_fast_forward": DEFAULT_AUTO_FF,
        "ff_hotkey_qt": DEFAULT_HOTKEY_QT,
        "ff_hotkey_label": DEFAULT_HOTKEY_LABEL,
        "language": "",  # Empty follows the Windows display language.
    }


def normalize_launcher_settings(raw: dict[str, Any] | None) -> dict[str, Any]:
    cfg = default_launcher_settings()
    if not isinstance(raw, dict):
        return cfg

    if raw.get("language") in ("vi", "en", "es"):
        cfg["language"] = raw["language"]

    speed = str(raw.get("fast_forward_speed", DEFAULT_SPEED)).strip().lower()
    if speed in SPEED_TO_FPS:
        cfg["fast_forward_speed"] = speed

    cfg["auto_fast_forward"] = bool(raw.get("auto_fast_forward", DEFAULT_AUTO_FF))

    qt_raw = raw.get("ff_hotkey_qt", DEFAULT_HOTKEY_QT)
    try:
        qt_val = int(qt_raw)
    except (TypeError, ValueError):
        qt_val = DEFAULT_HOTKEY_QT

    if qt_val > 0 and qt_key_to_vk(qt_val) is not None:
        cfg["ff_hotkey_qt"] = qt_val
        label = str(raw.get("ff_hotkey_label") or "").strip()
        cfg["ff_hotkey_label"] = label or qt_key_to_label(qt_val)
    else:
        cfg["ff_hotkey_qt"] = DEFAULT_HOTKEY_QT
        cfg["ff_hotkey_label"] = DEFAULT_HOTKEY_LABEL

    return cfg


def load_launcher_settings(app_dir: str) -> dict[str, Any]:
    """Load and normalize launcher_settings.json from app_dir."""
    path = os.path.join(app_dir, SETTINGS_FILENAME)
    if not os.path.exists(path):
        return default_launcher_settings()
    try:
        with open(path, "r", encoding="utf-8") as f:
            data = json.load(f)
        return normalize_launcher_settings(data)
    except Exception:
        return default_launcher_settings()


def _atomic_write_text(path: str, content: str) -> None:
    parent = os.path.dirname(os.path.abspath(path))
    os.makedirs(parent, exist_ok=True)
    fd, tmp_path = tempfile.mkstemp(prefix=".tmp-", suffix=".cfg", dir=parent)
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="") as f:
            f.write(content)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp_path, path)
    except Exception:
        try:
            os.unlink(tmp_path)
        except OSError:
            pass
        raise


def save_launcher_settings(app_dir: str, cfg: dict[str, Any]) -> dict[str, Any]:
    """Normalize and atomically save launcher_settings.json into app_dir."""
    normalized = normalize_launcher_settings(cfg)
    path = os.path.join(app_dir, SETTINGS_FILENAME)
    _atomic_write_text(path, json.dumps(normalized, indent=2, ensure_ascii=False) + "\n")
    return normalized


def resolve_melonds_toml_path(emu_path: str) -> str:
    """Resolve melonDS.toml path: portable/melonDS.toml if portable/ exists, else melonDS.toml."""
    abs_path = os.path.abspath(emu_path)
    if abs_path.lower().endswith(".exe") or os.path.isfile(abs_path):
        emu_dir = os.path.dirname(abs_path)
    else:
        emu_dir = abs_path
    portable_dir = os.path.join(emu_dir, "portable")
    if os.path.isdir(portable_dir):
        return os.path.join(portable_dir, "melonDS.toml")
    return os.path.join(emu_dir, "melonDS.toml")


_SECTION_HEADER_RE = re.compile(r"^\s*\[([^\[\]]+)\]\s*(?:#.*)?$")
_KEY_ASSIGN_RE = re.compile(r"^(\s*)([A-Za-z0-9_-]+)(\s*=.*)$")


def _advance_toml_multiline_state(line: str, in_multiline: str | None, bracket_depth: int) -> tuple[str | None, int]:
    """Track multiline basic/literal strings and array bracket depth across TOML lines."""
    i = 0
    n = len(line)
    in_single = False
    in_double = False

    while i < n:
        if in_multiline == '"""':
            if line[i] == "\\":
                i += 2
                continue
            if line[i:i + 3] == '"""':
                in_multiline = None
                i += 3
                continue
            i += 1
            continue
        if in_multiline == "'''":
            if line[i:i + 3] == "'''":
                in_multiline = None
                i += 3
                continue
            i += 1
            continue

        ch = line[i]
        if in_double:
            if ch == "\\":
                i += 2
                continue
            if ch == '"':
                in_double = False
            i += 1
            continue
        if in_single:
            if ch == "'":
                in_single = False
            i += 1
            continue

        if ch == "#":
            break
        if line[i:i + 3] == '"""':
            in_multiline = '"""'
            i += 3
            continue
        if line[i:i + 3] == "'''":
            in_multiline = "'''"
            i += 3
            continue
        if ch == '"':
            in_double = True
            i += 1
            continue
        if ch == "'":
            in_single = True
            i += 1
            continue
        if ch == "[":
            bracket_depth += 1
        elif ch == "]":
            bracket_depth = max(0, bracket_depth - 1)
        i += 1

    return in_multiline, bracket_depth


def _insert_before_trailing_blanks(lines: list[str], extra: list[str]) -> None:
    idx = len(lines)
    while idx > 0 and lines[idx - 1].strip() == "":
        idx -= 1
    lines[idx:idx] = extra


def apply_speed_and_hotkey_to_toml(toml_path: str, cfg: dict[str, Any]) -> str:
    """Update FastForwardFPS, LimitFPS, HK_FastForwardToggle, and HK_FastForward in melonDS.toml.

    Preserves all existing tables, keys, comments, and multiline arrays.
    Validates the output with tomllib before atomic os.replace().
    """
    normalized = normalize_launcher_settings(cfg)
    fps = float(SPEED_TO_FPS[normalized["fast_forward_speed"]])
    fps_literal = f"{fps:.1f}"
    qt_code = int(normalized["ff_hotkey_qt"])

    if not os.path.exists(toml_path):
        existing_text = ""
    else:
        with open(toml_path, "r", encoding="utf-8-sig") as f:
            existing_text = f.read()

    newline = "\r\n" if "\r\n" in existing_text else "\n"

    if not existing_text.strip():
        new_text = (
            f"FastForwardFPS = {fps_literal}{newline}"
            f"LimitFPS = true{newline}"
            f"{newline}"
            f"[Instance0]{newline}"
            f"{newline}"
            f"[Instance0.Keyboard]{newline}"
            f"HK_FastForward = -1{newline}"
            f"HK_FastForwardToggle = {qt_code}{newline}"
        )
    else:
        raw_lines = existing_text.splitlines()
        out_lines: list[str] = []

        current_section = ""
        in_multiline: str | None = None
        bracket_depth = 0

        root_seen: set[str] = set()
        kb_seen: set[str] = set()
        root_flushed = False
        has_explicit_instance0 = any(
            (m := _SECTION_HEADER_RE.match(raw_l)) is not None and m.group(1).strip() == "Instance0"
            for raw_l in raw_lines
        )
        instance0_section_found = has_explicit_instance0
        kb_section_found = False
        kb_flushed = False

        def flush_root_missing() -> None:
            nonlocal root_flushed
            if root_flushed:
                return
            missing: list[str] = []
            if "FastForwardFPS" not in root_seen:
                missing.append(f"FastForwardFPS = {fps_literal}")
            if "LimitFPS" not in root_seen:
                missing.append("LimitFPS = true")
            if missing:
                _insert_before_trailing_blanks(out_lines, missing)
            root_flushed = True

        def flush_kb_missing() -> None:
            nonlocal kb_flushed
            if kb_flushed or not kb_section_found:
                return
            missing: list[str] = []
            if "HK_FastForward" not in kb_seen:
                missing.append("HK_FastForward = -1")
            if "HK_FastForwardToggle" not in kb_seen:
                missing.append(f"HK_FastForwardToggle = {qt_code}")
            if missing:
                _insert_before_trailing_blanks(out_lines, missing)
            kb_flushed = True

        for line in raw_lines:
            at_top_level = (in_multiline is None and bracket_depth == 0)

            if at_top_level:
                sec_match = _SECTION_HEADER_RE.match(line)
                if sec_match:
                    if current_section == "":
                        flush_root_missing()
                    elif current_section == "Instance0.Keyboard":
                        flush_kb_missing()

                    current_section = sec_match.group(1).strip()
                    if current_section == "Instance0":
                        instance0_section_found = True
                    elif current_section == "Instance0.Keyboard":
                        kb_section_found = True
                        if not instance0_section_found:
                            out_lines.append("[Instance0]")
                            out_lines.append("")
                            instance0_section_found = True
                    out_lines.append(line)
                    continue

                assign_match = _KEY_ASSIGN_RE.match(line)
                if assign_match:
                    indent, key_name = assign_match.group(1), assign_match.group(2)
                    if current_section == "":
                        if key_name == "FastForwardFPS":
                            out_lines.append(f"{indent}FastForwardFPS = {fps_literal}")
                            root_seen.add("FastForwardFPS")
                            continue
                        if key_name == "LimitFPS":
                            out_lines.append(f"{indent}LimitFPS = true")
                            root_seen.add("LimitFPS")
                            continue
                    elif current_section == "Instance0.Keyboard":
                        if key_name == "HK_FastForwardToggle":
                            out_lines.append(f"{indent}HK_FastForwardToggle = {qt_code}")
                            kb_seen.add("HK_FastForwardToggle")
                            continue
                        if key_name == "HK_FastForward":
                            out_lines.append(f"{indent}HK_FastForward = -1")
                            kb_seen.add("HK_FastForward")
                            continue

            out_lines.append(line)
            in_multiline, bracket_depth = _advance_toml_multiline_state(line, in_multiline, bracket_depth)

        if current_section == "":
            flush_root_missing()
        elif current_section == "Instance0.Keyboard":
            flush_kb_missing()

        if not kb_section_found:
            if out_lines and out_lines[-1].strip() != "":
                out_lines.append("")
            if not instance0_section_found:
                # melonDS's toml11 serializer requires explicit [Instance0] before [Instance0.Keyboard]
                out_lines.extend(["[Instance0]", ""])
            out_lines.extend([
                "[Instance0.Keyboard]",
                "HK_FastForward = -1",
                f"HK_FastForwardToggle = {qt_code}",
            ])

        new_text = newline.join(out_lines) + newline

    # Validate before touching disk
    parsed = tomllib.loads(new_text)
    if not isinstance(parsed.get("FastForwardFPS"), float) or abs(parsed["FastForwardFPS"] - fps) > 1e-6:
        raise ValueError("Validation failed: FastForwardFPS must be a float matching target speed.")
    if parsed.get("LimitFPS") is not True:
        raise ValueError("Validation failed: LimitFPS must be true.")
    kb_table = parsed.get("Instance0", {}).get("Keyboard", {})
    if kb_table.get("HK_FastForwardToggle") != qt_code:
        raise ValueError("Validation failed: HK_FastForwardToggle mismatch.")
    if kb_table.get("HK_FastForward") != -1:
        raise ValueError("Validation failed: HK_FastForward must be -1.")

    _atomic_write_text(toml_path, new_text)
    return toml_path


def detect_ds_key_conflict(toml_path: str, qt_code: int) -> list[str]:
    """Return list of DS button names in [Instance0.Keyboard] bound to qt_code."""
    try:
        target = int(qt_code)
    except (TypeError, ValueError):
        return []
    if target <= 0 or not toml_path or not os.path.exists(toml_path):
        return []
    try:
        with open(toml_path, "r", encoding="utf-8-sig") as f:
            data = tomllib.loads(f.read())
    except Exception:
        return []

    kb = data.get("Instance0", {}).get("Keyboard", {})
    if not isinstance(kb, dict):
        return []

    conflicts: list[str] = []
    for btn in DS_BUTTON_KEYS:
        val = kb.get(btn, -1)
        if isinstance(val, int) and val == target:
            conflicts.append(btn)
    return conflicts


# =============================================================================
# Windows Auto Fast Forward trigger (targets melonDS 1.1 running window)
# =============================================================================

_MELONDS_RUNNING_TITLE_RE = re.compile(r"^\[\d+/\d+\]\s+melonDS", re.IGNORECASE)
_MELONDS_FPS_TITLE_RE = re.compile(r"^\[(\d+)/(\d+)\]\s+melonDS", re.IGNORECASE)


def _win32_find_melonds_running_window(pid: int) -> tuple[int | None, str]:
    """Return (hwnd, title) for a visible top-level melonDS window owned by pid once ROM is running."""
    user32 = ctypes.windll.user32
    found_hwnd: list[int] = []
    found_title: list[str] = []

    enum_proc_t = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)

    def callback(hwnd: int, _lparam: int) -> bool:
        if not user32.IsWindowVisible(hwnd):
            return True
        win_pid = wintypes.DWORD(0)
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(win_pid))
        if win_pid.value != pid:
            return True
        length = user32.GetWindowTextLengthW(hwnd)
        if length <= 0:
            return True
        buf = ctypes.create_unicode_buffer(length + 1)
        user32.GetWindowTextW(hwnd, buf, length + 1)
        title = buf.value
        if _MELONDS_RUNNING_TITLE_RE.match(title):
            found_hwnd.append(hwnd)
            found_title.append(title)
            return False
        return True

    user32.EnumWindows(enum_proc_t(callback), 0)
    if found_hwnd:
        return found_hwnd[0], found_title[0]
    return None, ""


def _win32_get_window_title(hwnd: int) -> str:
    user32 = ctypes.windll.user32
    length = user32.GetWindowTextLengthW(hwnd)
    if length <= 0:
        return ""
    buf = ctypes.create_unicode_buffer(length + 1)
    user32.GetWindowTextW(hwnd, buf, length + 1)
    return buf.value


def _win32_modifiers_released() -> bool:
    user32 = ctypes.windll.user32
    for vk in (0x10, 0x11, 0x12, 0x5B, 0x5C):  # Shift, Ctrl, Alt, LWin, RWin
        if user32.GetAsyncKeyState(vk) & 0x8000:
            return False
    return True


def _win32_send_postmessage_key(hwnd: int, vk: int, extended: bool) -> None:
    user32 = ctypes.windll.user32
    WM_KEYDOWN = 0x0100
    WM_KEYUP = 0x0101
    scan = user32.MapVirtualKeyW(vk, 0) & 0xFF
    ext_flag = (1 << 24) if extended else 0
    lparam_down = 1 | (scan << 16) | ext_flag
    lparam_up = 1 | (scan << 16) | ext_flag | (1 << 30) | (1 << 31)
    user32.PostMessageW(hwnd, WM_KEYDOWN, vk, lparam_down)
    time.sleep(0.04)
    user32.PostMessageW(hwnd, WM_KEYUP, vk, lparam_up)


def _win32_send_input_key(vk: int, extended: bool) -> bool:
    """Send a hardware scancode keypress via Win32 SendInput."""
    user32 = ctypes.windll.user32
    INPUT_KEYBOARD = 1
    KEYEVENTF_EXTENDEDKEY = 0x0001
    KEYEVENTF_KEYUP = 0x0002
    KEYEVENTF_SCANCODE = 0x0008

    ULONG_PTR = ctypes.c_uint64 if ctypes.sizeof(ctypes.c_void_p) == 8 else ctypes.c_uint32

    class _KEYBDINPUT(ctypes.Structure):
        _fields_ = [
            ("wVk", wintypes.WORD),
            ("wScan", wintypes.WORD),
            ("dwFlags", wintypes.DWORD),
            ("time", wintypes.DWORD),
            ("dwExtraInfo", ULONG_PTR),
        ]

    class _MOUSEINPUT(ctypes.Structure):
        _fields_ = [
            ("dx", wintypes.LONG),
            ("dy", wintypes.LONG),
            ("mouseData", wintypes.DWORD),
            ("dwFlags", wintypes.DWORD),
            ("time", wintypes.DWORD),
            ("dwExtraInfo", ULONG_PTR),
        ]

    class _HARDWAREINPUT(ctypes.Structure):
        _fields_ = [
            ("uMsg", wintypes.DWORD),
            ("wParamL", wintypes.WORD),
            ("wParamH", wintypes.WORD),
        ]

    class _INPUT_UNION(ctypes.Union):
        _fields_ = [
            ("ki", _KEYBDINPUT),
            ("mi", _MOUSEINPUT),
            ("hi", _HARDWAREINPUT),
        ]

    class _INPUT(ctypes.Structure):
        _fields_ = [
            ("type", wintypes.DWORD),
            ("u", _INPUT_UNION),
        ]

    scan = user32.MapVirtualKeyW(vk, 0) & 0xFFFF
    base_flags = KEYEVENTF_EXTENDEDKEY if extended else 0
    if scan:
        down_flags = KEYEVENTF_SCANCODE | base_flags
        up_flags = KEYEVENTF_SCANCODE | KEYEVENTF_KEYUP | base_flags
        vk_field = 0
    else:
        down_flags = base_flags
        up_flags = KEYEVENTF_KEYUP | base_flags
        vk_field = vk

    inp_down = _INPUT(type=INPUT_KEYBOARD)
    inp_down.u.ki = _KEYBDINPUT(wVk=vk_field, wScan=scan, dwFlags=down_flags, time=0, dwExtraInfo=0)
    inp_up = _INPUT(type=INPUT_KEYBOARD)
    inp_up.u.ki = _KEYBDINPUT(wVk=vk_field, wScan=scan, dwFlags=up_flags, time=0, dwExtraInfo=0)

    sent1 = user32.SendInput(1, ctypes.byref(inp_down), ctypes.sizeof(_INPUT))
    time.sleep(0.05)
    sent2 = user32.SendInput(1, ctypes.byref(inp_up), ctypes.sizeof(_INPUT))
    return sent1 == 1 and sent2 == 1


def _win32_is_process_alive(pid: int) -> bool:
    kernel32 = ctypes.windll.kernel32
    SYNCHRONIZE = 0x00100000
    h = kernel32.OpenProcess(SYNCHRONIZE, False, pid)
    if not h:
        return False
    try:
        res = kernel32.WaitForSingleObject(h, 0)
        return res == 0x00000102  # WAIT_TIMEOUT -> still running
    finally:
        kernel32.CloseHandle(h)


def trigger_auto_fast_forward(
    pid: int,
    qt_code: int,
    *,
    timeout_s: float = 15.0,
    prefer_send_input: bool = False,
) -> bool:
    """Wait for melonDS to start running the ROM, then trigger its Fast Forward Toggle hotkey once.

    Returns True if the toggle keypress was dispatched to a running melonDS window.
    """
    if sys.platform != "win32":
        return False

    vk = qt_key_to_vk(qt_code)
    if vk is None:
        return False
    extended = int(qt_code) in _QT_EXTENDED
    user32 = ctypes.windll.user32

    deadline = time.monotonic() + timeout_s
    hwnd: int | None = None

    # 1. Poll EnumWindows until melonDS shows a running title like "[60/60] melonDS 1.1"
    while time.monotonic() < deadline:
        if not _win32_is_process_alive(pid):
            return False
        hwnd, _title = _win32_find_melonds_running_window(pid)
        if hwnd:
            break
        time.sleep(0.15)

    if not hwnd:
        return False

    # Short settle delay so Qt6 input/hotkey handler is fully active after ROM boot
    time.sleep(0.35)

    # 2. Wait for user modifier keys to be released (avoid accidental Alt+Tab / Ctrl+Tab)
    while time.monotonic() < deadline:
        if not user32.IsWindow(hwnd) or not _win32_is_process_alive(pid):
            return False
        if _win32_modifiers_released():
            break
        time.sleep(0.05)

    if not _win32_modifiers_released():
        return False

    # 3. Ensure melonDS window is foreground (best-effort)
    def ensure_foreground() -> bool:
        if user32.GetForegroundWindow() == hwnd:
            return True
        if user32.IsIconic(hwnd):
            user32.ShowWindow(hwnd, 9)  # SW_RESTORE
        user32.SetForegroundWindow(hwnd)
        for _ in range(15):
            if user32.GetForegroundWindow() == hwnd:
                return True
            time.sleep(0.05)
        return user32.GetForegroundWindow() == hwnd

    # 4. Dispatch toggle keypress (check FPS bump to verify activation; fallback to SendInput if needed)
    def parse_fps(title: str) -> int | None:
        m = _MELONDS_FPS_TITLE_RE.match(title)
        return int(m.group(1)) if m else None

    if not prefer_send_input:
        _win32_send_postmessage_key(hwnd, vk, extended)
        # Wait up to ~1.4s for melonDS 1s FPS title update to reflect fast-forward (> 75 FPS)
        check_end = min(deadline, time.monotonic() + 1.4)
        while time.monotonic() < check_end:
            if not user32.IsWindow(hwnd):
                return False
            fps_now = parse_fps(_win32_get_window_title(hwnd))
            if fps_now is not None and fps_now >= 75:
                return True
            time.sleep(0.12)

    # Foreground-gated SendInput (guaranteed to reach Qt6 / melonDS hotkey listener)
    while time.monotonic() < deadline:
        if not user32.IsWindow(hwnd) or not _win32_is_process_alive(pid):
            return False
        if ensure_foreground() and _win32_modifiers_released():
            return _win32_send_input_key(vk, extended)
        time.sleep(0.1)

    return False
