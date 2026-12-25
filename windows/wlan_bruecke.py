from __future__ import annotations

import argparse
import asyncio
from collections import OrderedDict
from concurrent.futures import Future
from contextlib import asynccontextmanager
from datetime import datetime
import errno
import hashlib
from itertools import count
import json
import logging
from logging.handlers import RotatingFileHandler
import mimetypes
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import ssl
import sys
import threading
import time
from typing import Any, Callable
from urllib.parse import quote
import urllib.request
import uuid

from fastapi import (
    FastAPI,
    File,
    Form,
    HTTPException,
    Query,
    Request,
    UploadFile,
    WebSocket,
    WebSocketDisconnect,
)
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse
from PIL import Image, ImageDraw, ImageGrab, ImageOps, JpegImagePlugin
from pydantic import BaseModel
import pyperclip
import pystray
import uvicorn
from watchdog.events import FileSystemEventHandler
from watchdog.observers import Observer

from backup_store import BackupStore
from capture_date import capture_timestamp
from discovery import Announcer
from media_metadata import HEIF_EXTENSIONS, VIDEO_EXTENSIONS, strip_heif, strip_video
from tls_identity import TlsIdentity
from version import VERSION
import windows_integration as winint

# ==============================================================================
# Pfade & Logging (nie relativ zum aktuellen Ordner, damit Autostart sicher läuft)
# ==============================================================================

if getattr(sys, "frozen", False):
    # Die .exe entpackt sich bei jedem Start in einen neuen temporären Ordner.
    APP_DIR = Path(os.environ["LOCALAPPDATA"]) / "WLAN-Bruecke"
    APP_DIR.mkdir(parents=True, exist_ok=True)
else:
    APP_DIR = Path(__file__).resolve().parent
CONFIG_PATH = APP_DIR / "config.json"
OUTBOX_TEXTS_PATH = APP_DIR / "outbox_texts.json"
LOG_PATH = APP_DIR / "wlan_bruecke.log"
HISTORY_PATH = APP_DIR / "history.json"
BACKUP_DB_PATH = APP_DIR / "foto-sicherung.db"

logger = logging.getLogger("wlan_bruecke")
logger.setLevel(logging.INFO)
_file_handler = RotatingFileHandler(
    LOG_PATH, maxBytes=1_000_000, backupCount=2, encoding="utf-8"
)
_file_handler.setFormatter(
    logging.Formatter("%(asctime)s [%(levelname)s] %(message)s")
)
logger.addHandler(_file_handler)
# Ohne eigenen Handler gingen Startfehler von Uvicorn (z. B. Port belegt) verloren.
logging.getLogger("uvicorn.error").addHandler(_file_handler)

FORMATS = {".jpg": "JPEG", ".jpeg": "JPEG", ".png": "PNG", ".webp": "WEBP"}
# Handys liefern bis zu 200 MP; Pillows Standardgrenze würde solche Fotos ablehnen.
Image.MAX_IMAGE_PIXELS = 250_000_000
IGNORED_FILENAMES = {"desktop.ini", "thumbs.db", ".ds_store"}
IGNORED_SUFFIXES = {".tmp", ".part", ".crdownload", ".download"}


# ==============================================================================
# Konfiguration
# ==============================================================================

DEFAULT_CONFIG: dict[str, Any] = {
    "host": "0.0.0.0",
    "port": 8765,
    "https": True,
    "token": "",
    "override_ip": "",
    "base_dir": str(Path.home() / "WLAN-Bruecke"),
    "strip_exif": True,
    "strip_exif_backup": False,
    "resize_images": False,
    "max_image_px": 2000,
    "jpeg_quality": 88,
    "archive_sent_outbox": True,
    "incoming_text_to_clipboard": True,
    "open_folder_on_session_end": False,
    "hotkey": "ctrl+alt+h",
    "send_to_menu": True,
}


class ConfigManager:
    def __init__(self, path: Path) -> None:
        self.path = path
        self._lock = threading.Lock()
        self.data: dict[str, Any] = {}
        self.load_error = ""
        self.is_first_start = not path.exists()
        self.load_or_create()

    def load_or_create(self) -> None:
        with self._lock:
            loaded: Any = {}
            if self.path.exists():
                try:
                    # utf-8-sig: Der Windows-Editor speichert teils mit BOM.
                    loaded = json.loads(self.path.read_text(encoding="utf-8-sig"))
                    if not isinstance(loaded, dict):
                        raise ValueError("JSON-Objekt erwartet")
                except ValueError as exc:
                    backup = self.path.with_name(
                        f"config.{datetime.now():%Y%m%d-%H%M%S}.bak"
                    )
                    shutil.copy2(self.path, backup)
                    self.load_error = (
                        f"config.json ist fehlerhaft und wurde zurückgesetzt. "
                        f"Sicherung: {backup.name}"
                    )
                    logger.error("%s (%s)", self.load_error, exc)
                    loaded = {}

            self.data = {**DEFAULT_CONFIG, **loaded}
            if not self.data["token"]:
                self.data["token"] = secrets.token_urlsafe(24)
            if self.data != loaded:
                self._write_unlocked()

        # Erst nach Freigabe des Locks: ensure_directories() ruft get() auf.
        self.ensure_directories()

    def _write_unlocked(self) -> None:
        tmp = self.path.with_suffix(".json.tmp")
        tmp.write_text(
            json.dumps(self.data, indent=2, ensure_ascii=False), encoding="utf-8"
        )
        os.replace(tmp, self.path)

    def get(self, key: str, default: Any = None) -> Any:
        with self._lock:
            return self.data.get(key, default)

    def set(self, key: str, value: Any) -> None:
        with self._lock:
            self.data[key] = value
            self._write_unlocked()

    def toggle(self, key: str) -> bool:
        with self._lock:
            new_val = not bool(self.data.get(key, False))
            self.data[key] = new_val
            self._write_unlocked()
            return new_val

    @property
    def base_dir(self) -> Path:
        return Path(self.get("base_dir"))

    @property
    def inbox_dir(self) -> Path:
        return self.base_dir / "Vom-Handy"

    @property
    def backup_dir(self) -> Path:
        return self.base_dir / "Foto-Sicherung"

    @property
    def outbox_dir(self) -> Path:
        return self.base_dir / "An-Handy"

    @property
    def outbox_sent_dir(self) -> Path:
        return self.outbox_dir / "Gesendet"

    def ensure_directories(self) -> None:
        self.inbox_dir.mkdir(parents=True, exist_ok=True)
        self.outbox_sent_dir.mkdir(parents=True, exist_ok=True)


config = ConfigManager(CONFIG_PATH)


# ==============================================================================
# Hilfsfunktionen (Netzwerk, Dateinamen, Bildverarbeitung)
# ==============================================================================

_ip_cache: tuple[float, list[str]] = (0.0, [])


def get_local_ipv4_candidates() -> list[str]:
    """Eigene Adressen, die wahrscheinlichste zuerst; für 5 Sekunden zwischengespeichert."""
    global _ip_cache
    checked_at, known = _ip_cache
    if not known or time.monotonic() - checked_at > 5:
        known = _find_local_ipv4_candidates()
        _ip_cache = (time.monotonic(), known)
    return list(known)


def _find_local_ipv4_candidates() -> list[str]:
    ips: list[str] = []
    routed_ip = ""
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127.") and ip not in ips:
                ips.append(ip)
    except OSError:
        pass

    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("192.168.1.1", 80))
            routed_ip = s.getsockname()[0]
            if not routed_ip.startswith("127.") and routed_ip not in ips:
                ips.append(routed_ip)
    except OSError:
        pass

    def priority(ip: str) -> tuple[int, str]:
        # Die Adresse mit echter Route ins Netz schlägt virtuelle Adapter
        # (WSL, Hyper-V, VirtualBox).
        if ip == routed_ip:
            return (-1, ip)
        if ip.startswith("192.168."):
            return (0, ip)
        if re.match(r"^172\.(1[6-9]|2\d|3[0-1])\.", ip):
            return (1, ip)
        if ip.startswith("10."):
            return (2, ip)
        return (3, ip)

    ips.sort(key=priority)
    return ips or ["127.0.0.1"]


def get_preferred_ip() -> str:
    override = str(config.get("override_ip", "")).strip()
    if override:
        return override
    return get_local_ipv4_candidates()[0]


WINDOWS_RESERVED_NAME = re.compile(r"(con|prn|aux|nul|com\d|lpt\d)(\.|$)", re.IGNORECASE)


_identity_lock = threading.Lock()
_identity: TlsIdentity | None = None


def get_tls_identity() -> TlsIdentity | None:
    """Zertifikat des PCs, wird beim ersten Aufruf angelegt; None ohne HTTPS."""
    global _identity
    if not config.get("https", True):
        return None
    with _identity_lock:
        if _identity is None:
            _identity = TlsIdentity(APP_DIR)
        return _identity


def pairing_url(ip: str) -> str:
    identity = get_tls_identity()
    scheme = "https" if identity else "http"
    url = f"{scheme}://{ip}:{config.get('port')}/?token={quote(config.get('token'))}"
    return f"{url}&fp={identity.fingerprint}" if identity else url


def sanitize_name(value: str, fallback: str = "datei", keep_spaces: bool = False) -> str:
    cleaned = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", value.strip())
    if keep_spaces:
        cleaned = cleaned[:100].rstrip(". ")  # beides am Ende verbietet Windows
    else:
        cleaned = re.sub(r"\s+", "_", cleaned).strip("._")[:100].rstrip("._")
    if WINDOWS_RESERVED_NAME.match(cleaned):
        cleaned = f"_{cleaned}"
    return cleaned or fallback


def sanitize_folder(value: str) -> Path:
    """Macht aus der Ordnerangabe des Handys einen sicheren relativen Pfad."""
    parts = [part for part in re.split(r"[/\\]", value) if part.strip(". ")]
    return Path(*(sanitize_name(part, "ordner", keep_spaces=True) for part in parts[:20]))


def reserve_target_path(
    directory: Path, original_filename: str, prefix: str = "", keep_name: bool = False
) -> Path:
    """Legt eine leere Datei mit freiem Namen an und gibt ihren Pfad zurück.

    Das Anlegen ist atomar, daher bekommen gleichzeitige Uploads nie denselben
    Namen. Mit prefix wird immer nummeriert (Serie_001.jpg, Serie_002.jpg, …), mit
    keep_name bleiben Leerzeichen und Schreibweise erhalten.
    """
    orig = Path(original_filename or "upload.bin")
    ext = re.sub(r"[^a-zA-Z0-9.]", "", orig.suffix.lower())[:12]
    if keep_name:
        ext = re.sub(r"[^\w.~-]", "", orig.suffix)[:20]
    if prefix:
        stem = sanitize_name(prefix, fallback="serie")
    else:
        stem = sanitize_name(orig.stem, keep_spaces=keep_name)

    for idx in count(1 if prefix else 0):
        candidate = directory / (f"{stem}_{idx:03d}{ext}" if idx else f"{stem}{ext}")
        if candidate.exists():
            continue
        try:
            candidate.touch(exist_ok=False)
            return candidate
        except FileExistsError:
            continue
    raise AssertionError("unerreichbar")


def move_into(
    src: Path, directory: Path, filename: str, prefix: str = "", keep_name: bool = False
) -> Path:
    """Verschiebt eine fertige Datei unter einem freien Namen in den Ordner."""
    target = reserve_target_path(directory, filename, prefix, keep_name)
    try:
        os.replace(src, target)
    except OSError:
        target.unlink(missing_ok=True)
        raise
    return target


def temporary_path(directory: Path) -> Path:
    """Versteckter Name für halbfertige Dateien; siehe remove_leftovers()."""
    return directory / f".{uuid.uuid4().hex}.tmp"


def remove_leftovers() -> None:
    """Räumt halbfertige Dateien weg, die ein Absturz hinterlassen hat."""
    for root in (config.inbox_dir, config.outbox_dir, config.backup_dir):
        for path in root.rglob(".*.tmp"):
            if re.fullmatch(r"\.[0-9a-f]{32}(\.\w+)?\.tmp", path.name):
                if path.is_dir():
                    shutil.rmtree(path, ignore_errors=True)
                else:
                    path.unlink(missing_ok=True)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def process_image_file(
    src: Path,
    dst: Path,
    ext: str,
    strip_exif: bool,
    resize: bool,
    max_px: int,
    jpeg_quality: int,
) -> None:
    with Image.open(src) as original:
        is_jpeg = ext in {".jpg", ".jpeg"}
        if not is_jpeg and getattr(original, "is_animated", False):
            # Drehen/Verkleinern würde nur das erste Bild behalten.
            exif = b"" if strip_exif else original.info.get("exif", b"")
            original.save(
                dst, FORMATS[ext], save_all=True, exif=exif, quality=jpeg_quality
            )
            return

        # Dreht die Pixel und entfernt dabei das Orientierungs-Tag aus dem EXIF.
        img = ImageOps.exif_transpose(original)
        save_kwargs: dict[str, Any] = {
            "exif": b"" if strip_exif else img.info.get("exif", b""),
        }
        if original.mode != "CMYK":
            save_kwargs["icc_profile"] = img.info.get("icc_profile")

        shrink = resize and max_px > 0 and max(img.size) > max_px
        if shrink:
            img.thumbnail((max_px, max_px), Image.Resampling.LANCZOS)

        if is_jpeg:
            if img.mode in ("RGBA", "LA", "P"):
                rgba = img.convert("RGBA")
                img = Image.new("RGB", rgba.size, (255, 255, 255))
                img.paste(rgba, mask=rgba.getchannel("A"))
            elif img.mode not in ("RGB", "L"):
                img = img.convert("RGB")
            save_kwargs["optimize"] = True

        if (
            is_jpeg
            and not shrink
            and isinstance(original, JpegImagePlugin.JpegImageFile)
            and img.mode == original.mode
        ):
            # Gleiche Kompression wie im Original, damit das reine Entfernen der
            # Metadaten keine sichtbare Qualität kostet.
            save_kwargs["qtables"] = original.quantization
            save_kwargs["subsampling"] = JpegImagePlugin.get_sampling(original)
        elif ext != ".png":
            save_kwargs["quality"] = jpeg_quality

        img.save(dst, FORMATS[ext], **save_kwargs)


def open_path_in_explorer(path: Path) -> None:
    try:
        os.startfile(str(path))  # type: ignore[attr-defined]
    except Exception as exc:
        logger.error("Konnte Pfad nicht öffnen (%s): %s", path, exc)


# ==============================================================================
# WebSocket-Manager & Postausgang (Outbox)
# ==============================================================================

class WebSocketManager:
    def __init__(self) -> None:
        self._connections: dict[WebSocket, str] = {}
        self._loop: asyncio.AbstractEventLoop | None = None

    def set_loop(self, loop: asyncio.AbstractEventLoop) -> None:
        self._loop = loop

    async def connect(self, ws: WebSocket, device: str) -> None:
        await ws.accept()
        self._connections[ws] = device
        ui_changed.set()

    def disconnect(self, ws: WebSocket) -> None:
        self._connections.pop(ws, None)
        ui_changed.set()

    def connected_devices(self) -> list[str]:
        return sorted(set(self._connections.values()))

    async def broadcast(self, payload: dict[str, Any]) -> None:
        dead: list[WebSocket] = []
        message = json.dumps(payload, ensure_ascii=False)
        for ws in list(self._connections):
            try:
                await ws.send_text(message)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self.disconnect(ws)

    async def close_all(self) -> None:
        for ws in list(self._connections):
            try:
                await ws.close(code=4401)
            except Exception:
                pass
        self._connections.clear()

    def close_all_threadsafe(self) -> None:
        if self._loop and not self._loop.is_closed():
            asyncio.run_coroutine_threadsafe(self.close_all(), self._loop)

    def broadcast_threadsafe(self, payload: dict[str, Any]) -> None:
        if self._loop and not self._loop.is_closed():
            asyncio.run_coroutine_threadsafe(self.broadcast(payload), self._loop)


# Gesetzt, sobald das Fenster etwas neu anzeigen muss.
ui_changed = threading.Event()
ws_manager = WebSocketManager()


class OutboxManager:
    def __init__(self, texts_path: Path) -> None:
        self.texts_path = texts_path
        self._lock = threading.Lock()
        self._texts: list[dict[str, Any]] = []
        self._file_map: dict[str, Path] = {}
        self._emptied: dict[Path, float] = {}
        self.latest: list[dict[str, Any]] = []  # letzter Stand für das Fenster
        self._load_texts()

    def _load_texts(self) -> None:
        if self.texts_path.exists():
            try:
                self._texts = json.loads(self.texts_path.read_text(encoding="utf-8"))
            except Exception:
                self._texts = []

    def _save_texts_unlocked(self) -> None:
        tmp = self.texts_path.with_suffix(".json.tmp")
        tmp.write_text(
            json.dumps(self._texts, indent=2, ensure_ascii=False), encoding="utf-8"
        )
        os.replace(tmp, self.texts_path)

    def add_text(self, text: str) -> dict[str, Any]:
        item = {
            "id": f"txt_{uuid.uuid4().hex[:12]}",
            "kind": "text",
            "name": "Zwischenablage",
            "mime": "text/plain; charset=utf-8",
            "size": len(text.encode("utf-8")),
            "text": text,
            "created_at": datetime.now().isoformat(timespec="seconds"),
        }
        with self._lock:
            self._texts.insert(0, item)
            self._save_texts_unlocked()
        notify_outbox_changed()
        return item

    @staticmethod
    def is_ignored(name: str) -> bool:
        lower = name.lower()
        return (
            lower.startswith(".")
            or lower in IGNORED_FILENAMES
            or Path(lower).suffix in IGNORED_SUFFIXES
        )

    def _walk(self) -> list[Path]:
        """Alle Dateien im Postausgang samt Unterordnern, ohne "Gesendet"."""
        found: list[Path] = []
        for folder, subfolders, names in os.walk(config.outbox_dir):
            subfolders[:] = [d for d in subfolders if not d.startswith(".")]
            if Path(folder) == config.outbox_dir:
                subfolders[:] = [d for d in subfolders if d.lower() != "gesendet"]
            found += [Path(folder, n) for n in names if not self.is_ignored(n)]
        return found

    def list_items(self) -> list[dict[str, Any]]:
        outbox_dir = config.outbox_dir
        outbox_dir.mkdir(parents=True, exist_ok=True)
        file_map: dict[str, Path] = {}
        files: list[tuple[float, dict[str, Any]]] = []
        still_writing = False

        for path in self._walk():
            try:
                if winint.is_being_written(path):
                    still_writing = True
                    continue
                stat = path.stat()
            except OSError:
                continue
            relative = path.relative_to(outbox_dir)
            item_id = "f_" + hashlib.sha1(relative.as_posix().encode()).hexdigest()[:16]
            mime = mimetypes.guess_type(path.name)[0] or "application/octet-stream"
            folder = relative.parent.as_posix()
            files.append((stat.st_mtime, {
                "id": item_id,
                "kind": "image" if mime.startswith("image/") else "file",
                "name": path.name,
                "folder": "" if folder == "." else folder,
                "mime": mime,
                "size": stat.st_size,
                "created_at": datetime.fromtimestamp(stat.st_mtime).isoformat(
                    timespec="seconds"
                ),
            }))
            file_map[item_id] = path

        if still_writing:
            outbox_refresh.request(1.5)

        files.sort(key=lambda entry: entry[0], reverse=True)
        with self._lock:
            self._file_map = file_map
            items = [dict(t) for t in self._texts] + [item for _, item in files]
            self.latest = items
        return items

    def get_file_path(self, item_id: str) -> Path | None:
        with self._lock:
            path = self._file_map.get(item_id)
        if path and path.exists():
            return path
        self.list_items()
        with self._lock:
            path = self._file_map.get(item_id)
        return path if (path and path.exists()) else None

    def get_text_item(self, item_id: str) -> dict[str, Any] | None:
        with self._lock:
            for item in self._texts:
                if item["id"] == item_id:
                    return dict(item)
        return None

    def ack_item(self, item_id: str, always_archive: bool = False) -> bool:
        with self._lock:
            remaining = [t for t in self._texts if t["id"] != item_id]
            was_text = len(remaining) < len(self._texts)
            if was_text:
                self._texts = remaining
                self._save_texts_unlocked()

        if not was_text:
            path = self.get_file_path(item_id)
            if not path:
                return False
            folder = path.parent.relative_to(config.outbox_dir)
            try:
                if always_archive or config.get("archive_sent_outbox", True):
                    target_dir = config.outbox_sent_dir / folder
                    target_dir.mkdir(parents=True, exist_ok=True)
                    move_into(path, target_dir, path.name, keep_name=True)
                else:
                    path.unlink()
            except OSError as exc:
                logger.error("Fehler beim Aufräumen der Outbox-Datei %s: %s", path, exc)
                return False
            if folder.parts:
                self._emptied[path.parent] = time.monotonic()

        outbox_refresh.request()
        return True

    def remove_emptied_folders(self, min_age_seconds: float = 120) -> None:
        """Entfernt leer gesendete Ordner.

        Erst nach einer Weile, weil der Explorer in denselben Ordner noch kopieren
        könnte, während das Handy die ersten Dateien schon abgeholt hat.
        """
        now = time.monotonic()
        for folder, emptied_at in list(self._emptied.items()):
            if now - emptied_at < min_age_seconds:
                continue
            del self._emptied[folder]
            while folder != config.outbox_dir and config.outbox_dir in folder.parents:
                try:
                    folder.rmdir()  # scheitert, wenn noch etwas darin liegt
                except OSError:
                    break
                folder = folder.parent

    def count(self) -> int:
        return len(self.list_items())


outbox_manager = OutboxManager(OUTBOX_TEXTS_PATH)


class RefreshTimer:
    """Fasst viele Änderungen kurz nacheinander zu einer Aktualisierung zusammen."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._pending = False

    def request(self, delay: float = 0.6) -> None:
        with self._lock:
            if self._pending:
                return
            self._pending = True
        timer = threading.Timer(delay, self._run)
        timer.daemon = True
        timer.start()

    def _run(self) -> None:
        with self._lock:
            self._pending = False
        notify_outbox_changed()


outbox_refresh = RefreshTimer()


def add_paths_to_outbox(paths: list[Path]) -> int:
    """Kopiert Dateien und ganze Ordner in den Postausgang; liefert die Anzahl."""
    outbox_dir = config.outbox_dir
    outbox_dir.mkdir(parents=True, exist_ok=True)
    added = 0
    for src in paths:
        src = src.resolve()
        if src == outbox_dir or src in outbox_dir.parents:
            tray_notify("Nicht möglich", f"{src.name} enthält den Postausgang selbst.")
            continue
        if outbox_dir in src.parents and config.outbox_sent_dir not in src.parents:
            continue  # liegt schon bereit
        # Erst unter verstecktem Namen, damit das Handy nichts Halbes abholt.
        tmp = temporary_path(outbox_dir)
        try:
            if src.is_dir():
                shutil.copytree(src, tmp, ignore=lambda _, names: [
                    n for n in names if outbox_manager.is_ignored(n)
                ])
                target = outbox_dir / src.name
                for idx in count(2):
                    if not target.exists() and target.name.lower() != "gesendet":
                        break
                    target = outbox_dir / f"{src.name} ({idx})"
                os.replace(tmp, target)
            else:
                shutil.copy2(src, tmp)
                move_into(tmp, outbox_dir, src.name, keep_name=True)
            added += 1
        except OSError as exc:
            logger.error("Konnte %s nicht in den Postausgang kopieren: %s", src, exc)
            tray_notify("Kopieren fehlgeschlagen", f"{src.name}: {exc.strerror or exc}"[:200])
            if tmp.is_dir():
                shutil.rmtree(tmp, ignore_errors=True)
            else:
                tmp.unlink(missing_ok=True)
    if added:
        notify_outbox_changed()
    return added


# ==============================================================================
# Verlauf empfangener Dateien & Foto-Sicherung
# ==============================================================================

class History:
    """Die zuletzt empfangenen Dateien und Texte, für das Fenster."""

    MAX_ENTRIES = 50

    def __init__(self, path: Path) -> None:
        self._path = path
        self._lock = threading.Lock()
        try:
            self._entries: list[dict[str, Any]] = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            self._entries = []

    def add(self, kind: str, title: str, path: Path, device: str = "") -> None:
        now = time.time()
        with self._lock:
            last = self._entries[0] if self._entries else None
            if (
                kind == "backup" and last and last["kind"] == "backup"
                and last["device"] == device and now - last["time"] < 1800
            ):
                # Eine laufende Sicherung bleibt eine Zeile, sonst verdrängt sie alles.
                last.update(count=last["count"] + 1, time=now, path=str(path))
            else:
                self._entries.insert(0, {
                    "kind": kind, "title": title, "path": str(path),
                    "device": device, "time": now, "count": 1,
                })
            del self._entries[self.MAX_ENTRIES:]
            tmp = self._path.with_suffix(".json.tmp")
            tmp.write_text(json.dumps(self._entries, ensure_ascii=False), encoding="utf-8")
            os.replace(tmp, self._path)
        ui_changed.set()

    def entries(self) -> list[dict[str, Any]]:
        with self._lock:
            return [dict(e) for e in self._entries]


history = History(HISTORY_PATH)
backup_store = BackupStore(BACKUP_DB_PATH)


# ==============================================================================
# Watchdog für den Ordner "An-Handy"
# ==============================================================================

class OutboxWatcherHandler(FileSystemEventHandler):
    def on_any_event(self, event: Any) -> None:
        if event.event_type not in {"created", "modified", "deleted", "moved"}:
            return
        # Bei "moved" zählen Quelle und Ziel: Ein Ordner kann hinaus- oder hineinwandern.
        for raw in (event.src_path, getattr(event, "dest_path", "")):
            if raw and self._concerns_phone(Path(os.fsdecode(raw))):
                outbox_refresh.request()
                return

    @staticmethod
    def _concerns_phone(path: Path) -> bool:
        try:
            parts = path.relative_to(config.outbox_dir).parts
        except ValueError:
            return False
        return bool(parts) and parts[0].lower() != "gesendet" and not parts[0].startswith(".")


# ==============================================================================
# FastAPI-Server & Authentifizierung
# ==============================================================================

def verify_token_value(candidate: str | None) -> bool:
    expected = str(config.get("token", ""))
    if not candidate or not expected:
        return False
    # Als Bytes, weil compare_digest bei Umlauten in Strings einen TypeError wirft.
    return secrets.compare_digest(candidate.encode(), expected.encode())


class TextUploadPayload(BaseModel):
    text: str


class BackupCheckPayload(BaseModel):
    device: str
    hashes: list[str]


class ControlPayload(BaseModel):
    action: str
    paths: list[str] = []


class SessionEndPayload(BaseModel):
    session: str = ""
    count: int = 0


@asynccontextmanager
async def lifespan(app: FastAPI):
    ws_manager.set_loop(asyncio.get_running_loop())
    logger.info("HTTP/WebSocket-Server gestartet auf Port %s", config.get("port"))
    yield
    logger.info("HTTP/WebSocket-Server wird beendet.")


app = FastAPI(title="WLAN-Foto-Brücke", version=VERSION, lifespan=lifespan)


@app.middleware("http")
async def require_token(request: Request, call_next):
    """Prüft das Token für alles außer der Startseite.

    Als Middleware statt Depends, weil FastAPI sonst erst den kompletten Upload
    einliest und danach ablehnt.
    """
    if request.url.path != "/":
        token = request.headers.get("X-Auth-Token") or request.query_params.get("token")
        if not verify_token_value(token):
            return JSONResponse({"detail": "Ungültiger Sicherheitstoken"}, status_code=401)
    return await call_next(request)


# Die Endpunkte sind bewusst "def" statt "async def": FastAPI führt sie dann im
# Threadpool aus, und Bildverarbeitung oder Dateizugriffe blockieren den Server nicht.

@app.get("/ping")
def ping() -> dict[str, Any]:
    return {
        "status": "ok",
        "device": socket.gethostname(),
        "version": VERSION,
        "outbox_count": outbox_manager.count(),
    }


def prepare_upload(raw: Path, proc: Path, name: str, strip: bool, resize: bool) -> Path:
    """Entfernt Metadaten und verkleinert nach Wunsch; liefert die fertige Datei."""
    ext = Path(name).suffix.lower()
    try:
        if ext in FORMATS and (strip or resize):
            process_image_file(
                src=raw,
                dst=proc,
                ext=ext,
                strip_exif=strip,
                resize=resize,
                max_px=int(config.get("max_image_px", 2000)),
                jpeg_quality=int(config.get("jpeg_quality", 88)),
            )
            return proc
        if strip and ext in HEIF_EXTENSIONS:
            strip_heif(raw)
        elif strip and ext in VIDEO_EXTENSIONS:
            strip_video(raw)
    except Exception as exc:
        logger.warning("Verarbeitung übersprungen für %s: %s", name, exc)
        if strip:
            tray_notify(
                "Metadaten nicht entfernt", f"{name[:80]} wurde unverändert gespeichert."
            )
    return raw


class UploadLog:
    """Merkt sich die letzten Uploads.

    Bricht die Verbindung ab, nachdem die Datei schon ankam, sendet die App sie
    erneut. Dieselbe upload_id liefert dann das alte Ergebnis statt eines Duplikats.
    """

    MAX_ENTRIES = 500

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._results: OrderedDict[str, Future] = OrderedDict()

    def run_once(
        self, upload_id: str, save: Callable[[], dict[str, Any]]
    ) -> dict[str, Any]:
        if not upload_id:
            return save()
        with self._lock:
            known = self._results.get(upload_id)
            if known is None:
                future: Future = Future()
                self._results[upload_id] = future
                while len(self._results) > self.MAX_ENTRIES:
                    self._results.popitem(last=False)
        if known is not None:
            return known.result(timeout=600)
        try:
            future.set_result(save())
        except BaseException as exc:
            with self._lock:
                self._results.pop(upload_id, None)
            future.set_exception(exc)
            raise
        return future.result()


upload_log = UploadLog()


@app.post("/backup/check")
def backup_check(payload: BackupCheckPayload) -> dict[str, Any]:
    """Sagt dem Handy, welche seiner Fotos hier noch fehlen."""
    device = sanitize_name(payload.device, "Handy", keep_spaces=True)
    return {
        "backup_id": backup_store.backup_id,
        "missing": backup_store.missing(device, payload.hashes),
    }


@app.post("/control")
def control(payload: ControlPayload, request: Request) -> dict[str, Any]:
    """Nimmt Aufträge eines zweiten Programmstarts auf demselben PC an."""
    if request.client is None or request.client.host not in {"127.0.0.1", "::1"}:
        raise HTTPException(status_code=403, detail="Nur vom PC selbst erlaubt")
    if payload.action == "send":
        send_paths_in_background([Path(p) for p in payload.paths])
    elif payload.action == "show":
        show_window()
    else:
        raise HTTPException(status_code=400, detail="Unbekannter Auftrag")
    return {"status": "ok"}


@app.post("/upload")
def upload_file(
    file: UploadFile = File(...),
    session: str = Form(default=""),
    prefix: str = Form(default=""),
    strip_exif: bool | None = Form(default=None),
    resize: bool | None = Form(default=None),
    upload_id: str = Form(default=""),
    folder: str = Form(default=""),
    taken_at: int = Form(default=0),
    kind: str = Form(default=""),
    device: str = Form(default=""),
    sha256: str = Form(default=""),
) -> dict[str, Any]:
    if kind == "backup":
        save = lambda: save_backup(file, device, sha256, taken_at)
    else:
        strip = config.get("strip_exif", True) if strip_exif is None else strip_exif
        shrink = config.get("resize_images", False) if resize is None else resize
        save = lambda: save_upload(file, session, prefix, folder, taken_at, strip, shrink)
    return upload_log.run_once(upload_id, save)


def save_upload(
    file: UploadFile,
    session: str,
    prefix: str,
    folder: str,
    taken_at: int,
    strip: bool,
    resize: bool,
) -> dict[str, Any]:
    clean_session = sanitize_name(session, fallback="")
    subfolder = sanitize_folder(folder)
    # In übertragenen Ordnern bleiben die Dateinamen, sonst heißt die Serie wie der Ordner.
    in_folder = bool(subfolder.parts)
    path, size, digest = store_file(
        file,
        config.inbox_dir / clean_session / subfolder,
        prefix=prefix.strip() or ("" if in_folder else clean_session),
        keep_name=in_folder,
        taken_at=taken_at,
        strip=strip,
        resize=resize,
    )
    history.add("file", path.name, path)
    return {
        "status": "ok",
        "filename": path.name,
        "session": clean_session,
        "size": size,
        "sha256": digest,
    }


def save_backup(
    file: UploadFile, device: str, sha256: str, taken_at: int
) -> dict[str, Any]:
    clean_device = sanitize_name(device, "Handy", keep_spaces=True)
    if backup_store.contains(clean_device, sha256):
        return {"status": "ok", "filename": file.filename, "size": 0, "sha256": sha256}
    path, size, digest = store_file(
        file,
        config.backup_dir / clean_device,
        keep_name=True,
        taken_at=taken_at,
        strip=config.get("strip_exif_backup", False),
        by_month=True,
        expected_sha256=sha256,
    )
    backup_store.add(clean_device, sha256, path, size)
    history.add("backup", "Foto-Sicherung", path, clean_device)
    return {"status": "ok", "filename": path.name, "size": size, "sha256": digest}


def store_file(
    file: UploadFile,
    target_dir: Path,
    *,
    prefix: str = "",
    keep_name: bool = False,
    taken_at: int = 0,
    strip: bool = False,
    resize: bool = False,
    by_month: bool = False,
    expected_sha256: str = "",
) -> tuple[Path, int, str]:
    """Speichert eine empfangene Datei; liefert Pfad, Größe und Prüfsumme."""
    name = file.filename or f"upload_{datetime.now():%H%M%S}.bin"
    ext = Path(name).suffix.lower()
    # Bis zum Schluss im Eingang, damit leere Zielordner gar nicht erst entstehen.
    config.inbox_dir.mkdir(parents=True, exist_ok=True)
    raw_tmp = temporary_path(config.inbox_dir)
    proc_tmp = temporary_path(config.inbox_dir)
    try:
        with raw_tmp.open("wb") as out_f:
            shutil.copyfileobj(file.file, out_f, 1024 * 1024)
        if expected_sha256 and sha256_file(raw_tmp) != expected_sha256.lower():
            raise ValueError("Prüfsumme stimmt nicht, Datei kam beschädigt an")

        taken = capture_timestamp(raw_tmp, ext, taken_at)
        ready = prepare_upload(raw_tmp, proc_tmp, name, strip, resize)
        size = ready.stat().st_size
        digest = sha256_file(ready)
        if by_month:
            target_dir = target_dir / f"{datetime.fromtimestamp(taken or time.time()):%Y-%m}"
        target_dir.mkdir(parents=True, exist_ok=True)
        final_path = move_into(ready, target_dir, name, prefix, keep_name)
    except Exception as exc:
        logger.error("Upload fehlgeschlagen (%s): %s", name, exc)
        reason = "Festplatte am PC ist voll" if is_disk_full(exc) else "Speichern fehlgeschlagen"
        raise HTTPException(status_code=500, detail=reason) from exc
    finally:
        raw_tmp.unlink(missing_ok=True)
        proc_tmp.unlink(missing_ok=True)

    if taken:
        try:
            winint.set_file_date(final_path, taken)
        except OSError as exc:
            logger.warning("Aufnahmedatum nicht gesetzt für %s: %s", final_path, exc)
    logger.info("Empfangen: %s (%d Bytes)", final_path, size)
    return final_path, size, digest


def is_disk_full(exc: Exception) -> bool:
    ERROR_DISK_FULL = 112
    return isinstance(exc, OSError) and (
        exc.errno == errno.ENOSPC or getattr(exc, "winerror", None) == ERROR_DISK_FULL
    )


@app.post("/upload/text")
def upload_text(payload: TextUploadPayload) -> dict[str, Any]:
    text = payload.text.strip()
    if not text:
        raise HTTPException(status_code=400, detail="Leerer Text")

    copied = False
    if config.get("incoming_text_to_clipboard", True):
        try:
            pyperclip.copy(text)
            copied = True
        except Exception as exc:
            logger.error("Konnte Text nicht in Zwischenablage kopieren: %s", exc)

    notes_path = config.inbox_dir / "Notizen.txt"
    timestamp = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    with notes_path.open("a", encoding="utf-8") as f:
        f.write(f"[{timestamp}] {text}\n")
    history.add("text", " ".join(text.split())[:80], notes_path)

    preview = text if len(text) <= 80 else text[:77] + "..."
    tray_notify("Text vom Handy empfangen", preview)
    return {"status": "ok", "copied_to_clipboard": copied}


@app.post("/session/end")
def session_end(payload: SessionEndPayload) -> dict[str, Any]:
    clean_session = sanitize_name(payload.session, fallback="") if payload.session else ""
    folder = config.inbox_dir / clean_session if clean_session else config.inbox_dir
    msg = (
        f"Serie '{clean_session}' abgeschlossen ({payload.count} Dateien)."
        if clean_session
        else f"Übertragung abgeschlossen ({payload.count} Dateien)."
    )
    tray_notify("WLAN-Brücke", msg)
    if config.get("open_folder_on_session_end", False) and folder.exists():
        open_path_in_explorer(folder)
    return {"status": "ok"}


@app.get("/outbox")
def get_outbox() -> dict[str, Any]:
    return {"items": outbox_manager.list_items()}


@app.get("/outbox/{item_id}")
def download_outbox_item(item_id: str):
    text_item = outbox_manager.get_text_item(item_id)
    if text_item:
        return JSONResponse(text_item)

    path = outbox_manager.get_file_path(item_id)
    if not path:
        raise HTTPException(status_code=404, detail="Eintrag nicht gefunden")

    mime, _ = mimetypes.guess_type(path.name)
    return FileResponse(
        path=path,
        media_type=mime or "application/octet-stream",
        filename=path.name,
    )


@app.post("/outbox/{item_id}/ack")
def ack_outbox_item(item_id: str) -> dict[str, Any]:
    ok = outbox_manager.ack_item(item_id)
    if not ok:
        raise HTTPException(status_code=404, detail="Eintrag nicht gefunden")
    return {"status": "ok"}


@app.websocket("/events")
async def websocket_events(
    ws: WebSocket,
    token: str | None = Query(default=None),
    device: str = Query(default="Browser"),
):
    if not verify_token_value(token):
        await ws.close(code=4401)
        return
    await ws_manager.connect(ws, device[:40])
    try:
        outbox_count = await run_in_threadpool(outbox_manager.count)
        await ws.send_json({"event": "connected", "outbox_count": outbox_count})
        while True:
            await ws.receive_text()
    except WebSocketDisconnect:
        pass
    finally:
        ws_manager.disconnect(ws)


# ==============================================================================
# Integrierte mobile Test- & Fallback-Weboberfläche (100 % offline)
# ==============================================================================

MOBILE_HTML = r"""<!doctype html>
<html lang="de">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>WLAN-Brücke</title>
<style>
  :root { --bg:#121417; --card:#1c2026; --fg:#e8edf2; --muted:#9aa5b1; --acc:#3b82f6; --ok:#22c55e; --err:#ef4444; }
  * { box-sizing:border-box; }
  body { margin:0; font-family:system-ui,-apple-system,sans-serif; background:var(--bg); color:var(--fg); padding:16px; max-width:640px; margin-inline:auto; }
  header { display:flex; align-items:center; justify-content:space-between; margin-bottom:16px; }
  h1 { font-size:1.25rem; margin:0; }
  .dot { width:10px; height:10px; border-radius:50%; background:var(--err); display:inline-block; margin-right:6px; }
  .dot.ok { background:var(--ok); }
  .card { background:var(--card); border-radius:12px; padding:16px; margin-bottom:14px; }
  h2 { font-size:1rem; margin:0 0 12px 0; color:#fff; }
  input[type=text], textarea { width:100%; padding:10px 12px; border-radius:8px; border:1px solid #303742; background:#121417; color:var(--fg); font-size:1rem; margin-bottom:10px; }
  input[type=file] { width:100%; margin-bottom:12px; color:var(--muted); }
  button, .btn { display:inline-block; background:var(--acc); color:#fff; border:none; border-radius:8px; padding:10px 14px; font-size:0.95rem; font-weight:600; cursor:pointer; text-decoration:none; }
  button.sec { background:#2d3542; }
  button.ok { background:#15803d; }
  button:disabled { opacity:0.5; }
  .status { font-size:0.9rem; color:var(--muted); margin-top:8px; min-height:1.2em; }
  .item { border-top:1px solid #2b323d; padding:12px 0; display:flex; flex-direction:column; gap:8px; }
  .item:first-child { border-top:none; padding-top:0; }
  .meta { font-size:0.82rem; color:var(--muted); }
  .actions { display:flex; gap:8px; flex-wrap:wrap; }
  .preview { max-width:100%; max-height:220px; border-radius:8px; object-fit:contain; background:#0b0d0f; }
  .clip { white-space:pre-wrap; word-break:break-word; background:#121417; padding:10px; border-radius:8px; font-size:0.92rem; }
</style>
</head>
<body>
<header>
  <h1>WLAN-Brücke</h1>
  <div><span id="dot" class="dot"></span><span id="connText">Verbinde…</span></div>
</header>

<section class="card">
  <h2>Handy &rarr; PC (Fotos &amp; Dateien)</h2>
  <input id="session" type="text" placeholder="Optional: Serien- oder Ordnername (z. B. Buch-04)">
  <input id="files" type="file" multiple>
  <button id="uploadBtn" onclick="uploadFiles()">An PC senden</button>
  <div id="uploadStatus" class="status"></div>
</section>

<section class="card">
  <h2>Handy &rarr; PC (Text / Link in Zwischenablage)</h2>
  <textarea id="clipText" rows="2" placeholder="Text oder Link eingeben…"></textarea>
  <button onclick="sendText()">Text an PC senden</button>
  <div id="textStatus" class="status"></div>
</section>

<section class="card">
  <h2>PC &rarr; Handy (Postausgang)</h2>
  <div id="outbox">Lade…</div>
</section>

<script>
const params = new URLSearchParams(location.search);
let TOKEN = params.get("token") || localStorage.getItem("wlan_bruecke_token") || "";
if (params.get("token")) {
  localStorage.setItem("wlan_bruecke_token", TOKEN);
  history.replaceState(null, "", "/"); // Token nicht in Adresszeile und Verlauf lassen
}
const authHeaders = () => ({ "X-Auth-Token": TOKEN });

function fmtBytes(b) {
  if (b < 1024) return b + " B";
  if (b < 1048576) return (b/1024).toFixed(1) + " KB";
  return (b/1048576).toFixed(1) + " MB";
}

async function checkPing() {
  try {
    const r = await fetch("/ping", { headers: authHeaders() });
    if (!r.ok) throw new Error("Token ungültig");
    const d = await r.json();
    document.getElementById("dot").classList.add("ok");
    document.getElementById("connText").textContent = d.device;
  } catch (e) {
    document.getElementById("dot").classList.remove("ok");
    document.getElementById("connText").textContent = "Nicht autorisiert / Offline";
  }
}

async function uploadFiles() {
  const input = document.getElementById("files");
  const session = document.getElementById("session").value.trim();
  const status = document.getElementById("uploadStatus");
  const btn = document.getElementById("uploadBtn");
  if (!input.files.length) { status.textContent = "Bitte zuerst Dateien auswählen."; return; }

  btn.disabled = true;
  const files = [...input.files];
  let ok = 0;
  try {
    for (const [i, file] of files.entries()) {
      status.textContent = `Sende ${i + 1} / ${files.length}: ${file.name}…`;
      const fd = new FormData();
      fd.append("file", file);
      if (session) fd.append("session", session);
      const r = await fetch("/upload", { method: "POST", headers: authHeaders(), body: fd });
      if (r.ok) ok++;
    }
    if (ok > 0) {
      await fetch("/session/end", {
        method: "POST",
        headers: { ...authHeaders(), "Content-Type": "application/json" },
        body: JSON.stringify({ session, count: ok })
      });
    }
    status.textContent = `${ok} von ${files.length} Datei(en) übertragen.`;
    input.value = "";
  } catch (e) {
    status.textContent = `Verbindung unterbrochen: ${ok} von ${files.length} Datei(en) übertragen.`;
  } finally {
    btn.disabled = false;
  }
}

async function sendText() {
  const box = document.getElementById("clipText");
  const status = document.getElementById("textStatus");
  const text = box.value.trim();
  if (!text) return;
  const r = await fetch("/upload/text", {
    method: "POST",
    headers: { ...authHeaders(), "Content-Type": "application/json" },
    body: JSON.stringify({ text })
  });
  status.textContent = r.ok ? "In PC-Zwischenablage übertragen." : "Fehler beim Senden.";
  if (r.ok) box.value = "";
}

async function loadOutbox() {
  const container = document.getElementById("outbox");
  try {
    const r = await fetch("/outbox", { headers: authHeaders() });
    if (!r.ok) { container.textContent = "Token fehlt oder ungültig."; return; }
    const data = await r.json();
    if (!data.items.length) {
      container.innerHTML = '<div class="meta">Keine wartenden Dateien im Ordner An-Handy.</div>';
      return;
    }
    container.innerHTML = "";
    for (const item of data.items) {
      const div = document.createElement("div");
      div.className = "item";
      const dlUrl = `/outbox/${encodeURIComponent(item.id)}?token=${encodeURIComponent(TOKEN)}`;
      if (item.kind === "text") {
        div.innerHTML = `
          <div class="clip"></div>
          <div class="meta">${item.created_at}</div>
          <div class="actions">
            <button class="copy">Kopieren</button>
            <button class="ok" onclick="ackItem('${item.id}')">Erledigt</button>
          </div>`;
        div.querySelector(".clip").textContent = item.text;
        div.querySelector(".copy").onclick = () => copyText(item.text);
      } else {
        const imgTag = item.kind === "image" ? `<img class="preview" src="${dlUrl}" alt="">` : "";
        div.innerHTML = `
          <div><strong></strong></div>
          <div class="meta">${fmtBytes(item.size)} &middot; ${item.created_at}</div>
          ${imgTag}
          <div class="actions">
            <a class="btn" href="${dlUrl}" download>Herunterladen</a>
            <button class="ok" onclick="ackItem('${item.id}')">Erledigt</button>
          </div>`;
        div.querySelector("strong").textContent = item.name;
      }
      container.appendChild(div);
    }
  } catch (e) {
    container.textContent = "Verbindungsfehler.";
  }
}

function copyText(t) {
  // navigator.clipboard gibt es nur über HTTPS, deshalb der klassische Weg.
  const box = document.createElement("textarea");
  box.value = t;
  document.body.appendChild(box);
  box.select();
  const ok = document.execCommand("copy");
  box.remove();
  if (ok) alert("Kopiert."); else prompt("Manuell kopieren:", t);
}

async function ackItem(id) {
  await fetch(`/outbox/${encodeURIComponent(id)}/ack`, { method: "POST", headers: authHeaders() });
  loadOutbox();
}

function connectWS() {
  const proto = location.protocol === "https:" ? "wss:" : "ws:";
  const ws = new WebSocket(`${proto}//${location.host}/events?token=${encodeURIComponent(TOKEN)}`);
  ws.onmessage = () => loadOutbox();
  ws.onclose = () => setTimeout(connectWS, 3000);
}

checkPing();
loadOutbox();
connectWS();
</script>
</body>
</html>
"""


@app.get("/", response_class=HTMLResponse)
async def mobile_index() -> HTMLResponse:
    return HTMLResponse(MOBILE_HTML)


# ==============================================================================
# Zwischenablage -> Handy (Bilder, kopierte Explorer-Dateien & Text)
# ==============================================================================

copy_status = ""  # Text für das Fenster, solange kopiert wird


def send_paths_in_background(paths: list[Path]) -> None:
    """Legt Dateien und Ordner in den Postausgang, ohne Fenster oder Tray zu blockieren."""

    def run() -> None:
        global copy_status
        copy_status = f"Kopiere {len(paths)} Element(e)…" if len(paths) > 1 else f"Kopiere {paths[0].name}…"
        ui_changed.set()
        try:
            added = add_paths_to_outbox(paths)
        finally:
            copy_status = ""
            ui_changed.set()
        if added:
            what = paths[0].name if len(paths) == 1 else f"{added} Elemente"
            tray_notify("Bereit für das Handy", what[:200])

    if paths:
        threading.Thread(target=run, daemon=True).start()


def send_clipboard_to_phone() -> None:
    outbox_dir = config.outbox_dir
    outbox_dir.mkdir(parents=True, exist_ok=True)

    try:
        clip_obj = ImageGrab.grabclipboard()
    except Exception as exc:
        logger.warning("ImageGrab.grabclipboard fehlgeschlagen: %s", exc)
        clip_obj = None

    if isinstance(clip_obj, Image.Image):
        stamp = datetime.now().strftime("%Y-%m-%d_%H%M%S")
        tmp = temporary_path(outbox_dir)
        clip_obj.save(tmp, format="PNG")
        target = move_into(tmp, outbox_dir, f"Screenshot_{stamp}.png")
        notify_outbox_changed()
        tray_notify("An Handy gesendet", f"Screenshot bereit: {target.name}")
        return

    if isinstance(clip_obj, list):
        send_paths_in_background([Path(p) for p in clip_obj])
        return

    try:
        text = pyperclip.paste()
    except Exception as exc:
        logger.error("Zwischenablage konnte nicht gelesen werden: %s", exc)
        text = ""

    if text and text.strip():
        outbox_manager.add_text(text.strip())
        preview = text.strip()
        if len(preview) > 70:
            preview = preview[:67] + "..."
        tray_notify("Text im Postausgang", preview)
    else:
        tray_notify("Zwischenablage leer", "Kein Text, Bild oder Dateikopie gefunden.")


# ==============================================================================
# Fenster (siehe main_window.py)
# ==============================================================================

window: Any = None


def show_window(page: str = "") -> None:
    """Holt das Fenster nach vorn, aus jedem Thread aufrufbar."""
    if window:
        window.request_show(page)


# ==============================================================================
# System-Tray-Icon & Lebenszyklus
# ==============================================================================

tray_icon: pystray.Icon | None = None
uvicorn_server: uvicorn.Server | None = None
announcer: Announcer | None = None
hotkey_active = False
observer: Observer | None = None
server_error = ""


def create_tray_image(outbox_count: int = 0) -> Image.Image:
    size = 64
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)

    draw.rounded_rectangle((4, 4, 60, 60), radius=14, fill=(37, 99, 235, 255))

    draw.rectangle((14, 21, 38, 27), fill=(255, 255, 255, 255))
    draw.polygon([(38, 14), (50, 24), (38, 34)], fill=(255, 255, 255, 255))
    draw.rectangle((26, 37, 50, 43), fill=(255, 255, 255, 255))
    draw.polygon([(26, 30), (14, 40), (26, 50)], fill=(255, 255, 255, 255))

    if outbox_count > 0:
        draw.ellipse((42, 4, 62, 24), fill=(249, 115, 22, 255), outline=(255, 255, 255, 255), width=2)

    return img


def tray_notify(title: str, message: str) -> None:
    if tray_icon:
        try:
            tray_icon.notify(message, title)
        except Exception:
            pass


def status_line(outbox_count: int) -> str:
    if server_error:
        return server_error
    return f"{get_preferred_ip()}:{config.get('port')} – Outbox: {outbox_count}"


def update_tray_state(outbox_count: int | None = None) -> None:
    if not tray_icon:
        return
    if outbox_count is None:
        outbox_count = outbox_manager.count()
    tray_icon.icon = create_tray_image(outbox_count)
    tray_icon.title = f"WLAN-Brücke – {status_line(outbox_count)}"[:127]
    try:
        tray_icon.update_menu()
    except Exception:
        pass


def notify_outbox_changed() -> None:
    outbox_count = outbox_manager.count()
    ws_manager.broadcast_threadsafe(
        {"event": "outbox_updated", "outbox_count": outbox_count}
    )
    update_tray_state(outbox_count)
    ui_changed.set()


def start_server_thread() -> threading.Thread:
    global uvicorn_server
    port = int(config.get("port", 8765))
    identity = get_tls_identity()
    server = uvicorn.Server(
        uvicorn.Config(
            app,
            host=str(config.get("host", "0.0.0.0")),
            port=port,
            log_config=None,
            access_log=False,
            ssl_certfile=identity.cert_path if identity else None,
            ssl_keyfile=identity.key_path if identity else None,
        )
    )
    uvicorn_server = server

    def run() -> None:
        global server_error
        try:
            server.run()
        except SystemExit:
            pass  # So meldet Uvicorn, dass der Port nicht geöffnet werden konnte.
        if not server.started:
            server_error = f"Nicht aktiv: Port {port} ist belegt"
            logger.error(server_error)
            tray_notify(
                "WLAN-Brücke konnte nicht starten",
                f"Port {port} ist belegt. Läuft das Programm schon?",
            )
            update_tray_state()

    thread = threading.Thread(target=run, daemon=True)
    thread.start()
    return thread


def start_watcher() -> None:
    global observer
    if observer:
        observer.stop()
    observer = Observer()
    observer.schedule(OutboxWatcherHandler(), str(config.outbox_dir), recursive=True)
    observer.daemon = True
    observer.start()


def start_announcer() -> None:
    """Ohne HTTPS bewusst nicht: Die App könnte den PC dann nicht sicher erkennen."""
    global announcer
    identity = get_tls_identity()
    if identity is None:
        return
    announcer = Announcer(
        fingerprint=identity.fingerprint,
        host_label=identity.host_label,
        port=int(config.get("port", 8765)),
        current_ip=get_preferred_ip,
        on_ip_changed=update_tray_state,
    )
    announcer.start()


def start_clipboard_hotkey() -> None:
    global hotkey_active
    combo = str(config.get("hotkey", "")).strip()
    if not combo or not winint.IS_WINDOWS:
        return
    try:
        winint.start_hotkey(combo, send_clipboard_to_phone)
        hotkey_active = True
    except (ValueError, OSError) as exc:
        logger.warning("%s", exc)
        tray_notify("Tastenkürzel nicht aktiv", str(exc))


def renew_token() -> None:
    if not winint.ask_yes_no(
        "WLAN-Brücke",
        "Neues Token erzeugen? Alle gekoppelten Handys werden getrennt und müssen "
        "den QR-Code neu scannen.",
    ):
        return
    config.set("token", secrets.token_urlsafe(24))
    ws_manager.close_all_threadsafe()
    logger.info("Neues Token erzeugt")
    show_window("Koppeln")


def set_autostart(enabled: bool) -> None:
    try:
        winint.set_autostart(enabled, SCRIPT_PATH)
    except OSError as exc:
        logger.error("Autostart konnte nicht geändert werden: %s", exc)
        tray_notify("Autostart nicht geändert", str(exc)[:200])


def set_send_to_menu(enabled: bool) -> None:
    config.set("send_to_menu", enabled)
    if not winint.IS_WINDOWS:
        return
    try:
        winint.set_send_to(enabled, SCRIPT_PATH)
    except Exception as exc:
        logger.warning("Eintrag in „Senden an“ nicht geändert: %s", exc)


def change_base_dir(folder: Path) -> None:
    """Neuer Speicherort. Vorhandene Dateien bleiben, wo sie sind."""
    (folder / "Vom-Handy").mkdir(parents=True, exist_ok=True)  # wirft, wenn nicht beschreibbar
    config.set("base_dir", str(folder))
    config.ensure_directories()
    start_watcher()
    notify_outbox_changed()


def maintenance_loop() -> None:
    while True:
        time.sleep(60)
        outbox_manager.remove_emptied_folders()


def quit_app() -> None:
    """Beendet das Programm; der Rest passiert nach dem Ende der Fensterschleife."""
    if window:
        window.request_quit()


def stop_services() -> None:
    logger.info("Beende WLAN-Brücke…")
    if announcer:
        announcer.stop()
    if observer:
        observer.stop()
    if uvicorn_server:
        uvicorn_server.should_exit = True
    if tray_icon:
        tray_icon.stop()


def build_tray_menu() -> pystray.Menu:
    return pystray.Menu(
        pystray.MenuItem("Fenster öffnen", lambda *_: show_window(), default=True),
        pystray.MenuItem(
            lambda _: status_line(len(outbox_manager.latest)), None, enabled=False
        ),
        pystray.Menu.SEPARATOR,
        pystray.MenuItem(
            lambda _: "Zwischenablage ans Handy senden"
            + (f" ({winint.hotkey_label(config.get('hotkey'))})" if hotkey_active else ""),
            lambda *_: send_clipboard_to_phone(),
        ),
        pystray.MenuItem("Handy koppeln", lambda *_: show_window("Koppeln")),
        pystray.MenuItem('Ordner "Vom-Handy" öffnen', lambda *_: open_path_in_explorer(config.inbox_dir)),
        pystray.MenuItem('Ordner "An-Handy" öffnen', lambda *_: open_path_in_explorer(config.outbox_dir)),
        pystray.Menu.SEPARATOR,
        pystray.MenuItem("Beenden", lambda *_: quit_app()),
    )


# ==============================================================================
# Programmstart
# ==============================================================================

SCRIPT_PATH = Path(__file__).resolve()


def local_request(path: str, payload: dict[str, Any] | None = None) -> dict[str, Any] | None:
    """Fragt eine schon laufende WLAN-Brücke auf diesem PC; None, wenn keine antwortet."""
    identity = get_tls_identity()
    context = None
    if identity:
        context = ssl.create_default_context(cafile=str(identity.cert_path))
        context.check_hostname = False  # geprüft wird das eigene Zertifikat, nicht der Name
    request = urllib.request.Request(
        f"{'https' if identity else 'http'}://127.0.0.1:{config.get('port')}{path}",
        data=json.dumps(payload).encode() if payload is not None else None,
        headers={"X-Auth-Token": config.get("token"), "Content-Type": "application/json"},
    )
    try:
        with urllib.request.urlopen(request, timeout=5, context=context) as response:
            return json.loads(response.read())
    except (OSError, ValueError):
        return None


def hand_over_to_running_instance(send: list[str], background: bool) -> bool:
    """Läuft das Programm schon, übernimmt es den Auftrag und dieser Start endet."""
    running = local_request("/ping")
    if running is None:
        return False
    if running.get("version") == VERSION:
        if send:
            local_request("/control", {"action": "send", "paths": send})
        elif not background:
            local_request("/control", {"action": "show"})
        return True
    if background:
        return True

    port = int(config.get("port", 8765))
    process = winint.find_running_instance(port)
    if process and winint.ask_yes_no(
        "WLAN-Brücke",
        "Es läuft noch eine andere Version der WLAN-Brücke. Soll diese hier sie ersetzen?\n\n"
        "Kopplung und Einstellungen bleiben erhalten.",
    ):
        if winint.stop_process(process):
            logger.info("Andere Version %s beendet", running.get("version"))
            time.sleep(1)
            return False
        winint.show_message(
            "WLAN-Brücke",
            "Die laufende Version ließ sich nicht beenden. Bitte über das Symbol neben der "
            "Uhr beenden und dann neu starten.",
        )
    return True


def main(argv: list[str] | None = None) -> None:
    global tray_icon, window
    parser = argparse.ArgumentParser(prog="WLAN-Bruecke")
    parser.add_argument(winint.BACKGROUND_FLAG, dest="background", action="store_true",
                        help="ohne Fenster starten (Autostart)")
    parser.add_argument(winint.SEND_FLAG, dest="send", nargs="*", default=[], metavar="PFAD",
                        help="Dateien oder Ordner ans Handy schicken")
    args = parser.parse_args(argv)

    if hand_over_to_running_instance(args.send, args.background):
        return

    from main_window import MainWindow

    window = MainWindow(sys.modules[__name__])
    if config.is_first_start:
        window.request_show("Koppeln")
    elif not args.background and not args.send:
        window.request_show()

    tray_icon = pystray.Icon(
        name="wlan_bruecke",
        icon=create_tray_image(),
        title="WLAN-Brücke startet…",
        menu=build_tray_menu(),
    )

    def on_tray_ready(icon: pystray.Icon) -> None:
        # Erst jetzt starten, damit Startfehler als Meldung sichtbar werden.
        icon.visible = True
        if config.load_error:
            tray_notify("WLAN-Brücke", config.load_error)
        remove_leftovers()
        start_server_thread()
        start_watcher()
        start_announcer()
        start_clipboard_hotkey()
        threading.Thread(target=maintenance_loop, daemon=True).start()
        notify_outbox_changed()
        if args.send:
            send_paths_in_background([Path(p) for p in args.send])
        winint.refresh_autostart(SCRIPT_PATH)
        set_send_to_menu(config.get("send_to_menu", True))

    tray_icon.run_detached(setup=on_tray_ready)
    window.mainloop()
    stop_services()


if __name__ == "__main__":
    main()
    logging.shutdown()
    # Hintergrund-Threads von Tray oder Server dürfen den Prozess nicht am Leben
    # halten: Er würde sonst unsichtbar weiter den Port belegen.
    os._exit(0)
