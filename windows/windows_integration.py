"""Alles, was es so nur unter Windows gibt: Autostart, Tastenkürzel, „Senden an“ usw."""

from __future__ import annotations

import base64
import ctypes
import os
from pathlib import Path
import subprocess
import sys
import threading
from typing import Callable

import psutil

IS_WINDOWS = sys.platform == "win32"
RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"
RUN_VALUE = "WLAN-Bruecke"
BACKGROUND_FLAG = "--hintergrund"
SEND_FLAG = "--senden"
SEND_TO_NAME = "Handy (WLAN-Brücke).lnk"

MODIFIERS = {"alt": 0x1, "ctrl": 0x2, "shift": 0x4, "win": 0x8}
MODIFIER_LABELS = {"alt": "Alt", "ctrl": "Strg", "shift": "Umschalt", "win": "Win"}
MOD_NOREPEAT = 0x4000
WM_HOTKEY = 0x0312


def launch_command(script: Path) -> tuple[str, list[str]]:
    """Programm und Argumente, mit denen sich diese Installation starten lässt."""
    if getattr(sys, "frozen", False):
        return sys.executable, []
    # pythonw statt python, damit kein Konsolenfenster aufgeht.
    return str(Path(sys.executable).with_name("pythonw.exe")), [str(script)]


def autostart_command(script: Path) -> str:
    program, args = launch_command(script)
    return " ".join([f'"{part}"' for part in [program, *args]] + [BACKGROUND_FLAG])


def _autostart_value() -> str | None:
    if not IS_WINDOWS:
        return None
    import winreg

    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY) as key:
            return winreg.QueryValueEx(key, RUN_VALUE)[0]
    except FileNotFoundError:
        return None


def is_autostart_enabled() -> bool:
    return _autostart_value() is not None


def refresh_autostart(script: Path) -> None:
    """Zeigt der Autostart noch auf eine ältere .exe, gilt er ab jetzt für diese."""
    current = _autostart_value()
    if current is not None and current != autostart_command(script):
        set_autostart(True, script)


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


def show_message(title: str, text: str) -> None:
    if IS_WINDOWS:
        MB_ICONINFORMATION, MB_TOPMOST = 0x40, 0x40000
        ctypes.windll.user32.MessageBoxW(None, text, title, MB_ICONINFORMATION | MB_TOPMOST)


# --- Explorer: „Senden an“ und Datei zeigen -----------------------------------

def send_to_shortcut() -> Path:
    return Path(os.environ["APPDATA"]) / "Microsoft/Windows/SendTo" / SEND_TO_NAME


def set_send_to(enabled: bool, script: Path) -> None:
    """Legt den Eintrag im Menü „Senden an“ an oder entfernt ihn."""
    shortcut = send_to_shortcut()
    if not enabled:
        shortcut.unlink(missing_ok=True)
        return
    program, args = launch_command(script)
    arguments = " ".join([f'"{a}"' for a in args] + [SEND_FLAG])

    def quote(value: str) -> str:
        return "'" + str(value).replace("'", "''") + "'"

    command = (
        f"$s = (New-Object -ComObject WScript.Shell).CreateShortcut({quote(shortcut)});"
        f"$s.TargetPath = {quote(program)}; $s.Arguments = {quote(arguments)};"
        f"$s.IconLocation = {quote(program + ',0')}; $s.Save()"
    )
    # Kodiert, damit Umlaute und Anführungszeichen in Pfaden heil ankommen.
    encoded = base64.b64encode(command.encode("utf-16-le")).decode()
    subprocess.run(
        ["powershell", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded],
        check=True,
        capture_output=True,
        timeout=30,
        creationflags=subprocess.CREATE_NO_WINDOW,
    )


def show_in_explorer(path: Path) -> None:
    if IS_WINDOWS:
        subprocess.Popen(f'explorer /select,"{path}"')


# --- Dateien ------------------------------------------------------------------

GENERIC_READ, FILE_WRITE_ATTRIBUTES = 0x80000000, 0x100
FILE_SHARE_READ, FILE_SHARE_WRITE, FILE_SHARE_DELETE = 0x1, 0x2, 0x4
OPEN_EXISTING = 3
ERROR_SHARING_VIOLATION = 32
INVALID_HANDLE = ctypes.c_void_p(-1).value


def _open_handle(path: Path, access: int, share: int) -> int | None:
    from ctypes import wintypes

    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    kernel32.CreateFileW.restype = wintypes.HANDLE
    kernel32.CreateFileW.argtypes = [
        wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD, wintypes.LPVOID,
        wintypes.DWORD, wintypes.DWORD, wintypes.HANDLE,
    ]
    handle = kernel32.CreateFileW(str(path), access, share, None, OPEN_EXISTING, 0, None)
    return None if handle == INVALID_HANDLE else handle


def _close_handle(handle: int) -> None:
    from ctypes import wintypes

    kernel32 = ctypes.WinDLL("kernel32")
    kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
    kernel32.CloseHandle(handle)


def is_being_written(path: Path) -> bool:
    """Ob ein Programm die Datei noch zum Schreiben offen hält, etwa beim Kopieren."""
    if not IS_WINDOWS:
        return False
    # Ohne FILE_SHARE_WRITE scheitert das Öffnen, solange jemand schreibt.
    handle = _open_handle(path, GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_DELETE)
    if handle is None:
        return ctypes.get_last_error() == ERROR_SHARING_VIOLATION
    _close_handle(handle)
    return False


def set_file_date(path: Path, timestamp: float) -> None:
    """Setzt Änderungs- und unter Windows auch Erstelldatum."""
    os.utime(path, (timestamp, timestamp))
    if not IS_WINDOWS:
        return
    from ctypes import wintypes

    handle = _open_handle(
        path, FILE_WRITE_ATTRIBUTES, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE
    )
    if handle is None:
        return
    try:
        # FILETIME: 100-Nanosekunden-Schritte seit dem 1.1.1601
        ticks = int((timestamp + 11_644_473_600) * 10_000_000)
        created = wintypes.FILETIME(ticks & 0xFFFFFFFF, ticks >> 32)
        kernel32 = ctypes.WinDLL("kernel32")
        kernel32.SetFileTime.argtypes = [
            wintypes.HANDLE, ctypes.POINTER(wintypes.FILETIME),
            ctypes.c_void_p, ctypes.c_void_p,
        ]
        kernel32.SetFileTime(handle, ctypes.byref(created), None, None)
    finally:
        _close_handle(handle)


# --- Bereits laufende Version ablösen -----------------------------------------

def find_running_instance(port: int) -> psutil.Process | None:
    """Der Prozess der WLAN-Brücke, der den Port belegt; None bei fremden Programmen."""
    try:
        connections = psutil.net_connections(kind="tcp")
    except psutil.Error:
        return None
    for conn in connections:
        if conn.status != psutil.CONN_LISTEN or conn.laddr.port != port or not conn.pid:
            continue
        try:
            process = psutil.Process(conn.pid)
            is_exe = process.name().lower().startswith("wlan-bruecke")
            is_script = any("wlan_bruecke.py" in part for part in process.cmdline())
            if is_exe or is_script:
                return process
        except psutil.Error:
            continue
    return None


def stop_process(process: psutil.Process) -> bool:
    try:
        process.terminate()
        process.wait(10)
        return True
    except psutil.NoSuchProcess:
        return True
    except psutil.Error:
        return False
