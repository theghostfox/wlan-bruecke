"""Windows-Funktionen: Autostart, globales Tastenkürzel und Ja/Nein-Abfrage."""

from __future__ import annotations

import ctypes
from pathlib import Path
import sys
import threading
from typing import Callable

IS_WINDOWS = sys.platform == "win32"
RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"
RUN_VALUE = "WLAN-Bruecke"

MODIFIERS = {"alt": 0x1, "ctrl": 0x2, "shift": 0x4, "win": 0x8}
MODIFIER_LABELS = {"alt": "Alt", "ctrl": "Strg", "shift": "Umschalt", "win": "Win"}
MOD_NOREPEAT = 0x4000
WM_HOTKEY = 0x0312


def autostart_command(script: Path) -> str:
    if getattr(sys, "frozen", False):
        return f'"{sys.executable}"'
    # pythonw statt python, damit kein Konsolenfenster aufgeht.
    pythonw = Path(sys.executable).with_name("pythonw.exe")
    return f'"{pythonw}" "{script}"'


def is_autostart_enabled() -> bool:
    if not IS_WINDOWS:
        return False
    import winreg

    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY) as key:
            winreg.QueryValueEx(key, RUN_VALUE)
            return True
    except FileNotFoundError:
        return False


def set_autostart(enabled: bool, script: Path) -> None:
    import winreg

    with winreg.CreateKey(winreg.HKEY_CURRENT_USER, RUN_KEY) as key:
        if enabled:
            winreg.SetValueEx(
                key, RUN_VALUE, 0, winreg.REG_SZ, autostart_command(script)
            )
        elif is_autostart_enabled():
            winreg.DeleteValue(key, RUN_VALUE)


def parse_hotkey(combo: str) -> tuple[int, int]:
    """Zerlegt z. B. "ctrl+alt+h" in (Modifikatoren, virtueller Tastencode)."""
    *mods, key = [part.strip().lower() for part in combo.split("+")]
    unknown = [m for m in mods if m not in MODIFIERS]
    if unknown or not mods:
        raise ValueError(f"Ungültiges Tastenkürzel: {combo}")
    if len(key) == 1 and key.isascii() and key.isalnum():
        code = ord(key.upper())
    elif key[:1] == "f" and key[1:].isdigit() and 1 <= int(key[1:]) <= 24:
        code = 0x70 + int(key[1:]) - 1
    else:
        raise ValueError(f"Ungültiges Tastenkürzel: {combo}")
    return sum(MODIFIERS[m] for m in set(mods)), code


def hotkey_label(combo: str) -> str:
    *mods, key = [part.strip().lower() for part in combo.split("+")]
    return "+".join([MODIFIER_LABELS.get(m, m) for m in mods] + [key.upper()])


def start_hotkey(combo: str, callback: Callable[[], None]) -> None:
    """Registriert das Kürzel systemweit. Wirft ValueError/OSError, wenn das nicht geht."""
    modifiers, code = parse_hotkey(combo)
    ready = threading.Event()
    registered = False

    def loop() -> None:
        nonlocal registered
        from ctypes import wintypes

        user32 = ctypes.windll.user32
        # Muss im selben Thread geschehen, der danach die Nachrichten abholt.
        registered = bool(user32.RegisterHotKey(None, 1, modifiers | MOD_NOREPEAT, code))
        ready.set()
        msg = wintypes.MSG()
        while registered and user32.GetMessageW(ctypes.byref(msg), None, 0, 0) > 0:
            if msg.message == WM_HOTKEY:
                callback()

    threading.Thread(target=loop, daemon=True).start()
    ready.wait(5)
    if not registered:
        raise OSError(f"Tastenkürzel {hotkey_label(combo)} ist schon vergeben")


def ask_yes_no(title: str, question: str) -> bool:
    if not IS_WINDOWS:
        return True
    MB_YESNO, MB_ICONQUESTION, MB_TOPMOST, IDYES = 0x4, 0x20, 0x40000, 6
    flags = MB_YESNO | MB_ICONQUESTION | MB_TOPMOST
    return ctypes.windll.user32.MessageBoxW(None, question, title, flags) == IDYES
