from __future__ import annotations

import asyncio
from collections import OrderedDict
from concurrent.futures import Future
from contextlib import asynccontextmanager
from datetime import datetime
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
import sys
import threading
from typing import Any, Callable
from urllib.parse import quote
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
import qrcode
import uvicorn
from watchdog.events import FileSystemEventHandler
from watchdog.observers import Observer

from discovery import Announcer
from media_metadata import HEIF_EXTENSIONS, VIDEO_EXTENSIONS, strip_heif, strip_video
from tls_identity import TlsIdentity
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
    "resize_images": False,
    "max_image_px": 2000,
    "jpeg_quality": 88,
    "archive_sent_outbox": True,
    "incoming_text_to_clipboard": True,
    "open_folder_on_session_end": False,
    "hotkey": "ctrl+alt+h",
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

def get_local_ipv4_candidates() -> list[str]:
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


def sanitize_name(value: str, fallback: str = "datei") -> str:
    cleaned = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", value.strip())
    cleaned = re.sub(r"\s+", "_", cleaned)
    cleaned = cleaned.strip("._")[:100].rstrip("._")
    if WINDOWS_RESERVED_NAME.match(cleaned):
        cleaned = f"_{cleaned}"
    return cleaned or fallback


def reserve_target_path(directory: Path, original_filename: str, prefix: str = "") -> Path:
    """Legt eine leere Datei mit freiem Namen an und gibt ihren Pfad zurück.

    Das Anlegen ist atomar, daher bekommen gleichzeitige Uploads nie denselben
    Namen. Mit prefix wird immer nummeriert (Serie_001.jpg, Serie_002.jpg, …).
    """
    orig = Path(original_filename or "upload.bin")
    ext = re.sub(r"[^a-zA-Z0-9.]", "", orig.suffix.lower())[:12]
    if prefix:
        stem = sanitize_name(prefix, fallback="serie")
    else:
        stem = sanitize_name(orig.stem)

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


def move_into(src: Path, directory: Path, filename: str, prefix: str = "") -> Path:
    """Verschiebt eine fertige Datei unter einem freien Namen in den Ordner."""
    target = reserve_target_path(directory, filename, prefix)
    try:
        os.replace(src, target)
    except OSError:
        target.unlink(missing_ok=True)
        raise
    return target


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
        self._connections: set[WebSocket] = set()
        self._loop: asyncio.AbstractEventLoop | None = None

    def set_loop(self, loop: asyncio.AbstractEventLoop) -> None:
        self._loop = loop

    async def connect(self, ws: WebSocket) -> None:
        await ws.accept()
        self._connections.add(ws)

    def disconnect(self, ws: WebSocket) -> None:
        self._connections.discard(ws)

    async def broadcast(self, payload: dict[str, Any]) -> None:
        dead: list[WebSocket] = []
        message = json.dumps(payload, ensure_ascii=False)
        for ws in list(self._connections):
            try:
                await ws.send_text(message)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self._connections.discard(ws)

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


ws_manager = WebSocketManager()


class OutboxManager:
    def __init__(self, texts_path: Path) -> None:
        self.texts_path = texts_path
        self._lock = threading.Lock()
        self._texts: list[dict[str, Any]] = []
        self._file_map: dict[str, Path] = {}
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

    def _is_valid_outbox_file(self, path: Path) -> bool:
        if not path.is_file():
            return False
        name_lower = path.name.lower()
        if name_lower in IGNORED_FILENAMES or name_lower.startswith("."):
            return False
        if path.suffix.lower() in IGNORED_SUFFIXES:
            return False
        return True

    def list_items(self) -> list[dict[str, Any]]:
        outbox_dir = config.outbox_dir
        outbox_dir.mkdir(parents=True, exist_ok=True)
        items: list[dict[str, Any]] = []
        new_file_map: dict[str, Path] = {}

        with self._lock:
            for t in self._texts:
                items.append(dict(t))

        file_entries: list[tuple[float, dict[str, Any], str, Path]] = []
        for entry in outbox_dir.iterdir():
            if not self._is_valid_outbox_file(entry):
                continue
            try:
                with entry.open("rb"):
                    pass
                stat = entry.stat()
            except OSError:
                continue

            item_id = "f_" + hashlib.sha1(entry.name.encode("utf-8")).hexdigest()[:16]
            mime, _ = mimetypes.guess_type(entry.name)
            mime = mime or "application/octet-stream"
            kind = "image" if mime.startswith("image/") else "file"

            file_item = {
                "id": item_id,
                "kind": kind,
                "name": entry.name,
                "mime": mime,
                "size": stat.st_size,
                "created_at": datetime.fromtimestamp(stat.st_mtime).isoformat(
                    timespec="seconds"
                ),
            }
            file_entries.append((stat.st_mtime, file_item, item_id, entry))

        file_entries.sort(key=lambda x: x[0], reverse=True)
        for _, file_item, item_id, entry in file_entries:
            items.append(file_item)
            new_file_map[item_id] = entry

        with self._lock:
            self._file_map = new_file_map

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

    def ack_item(self, item_id: str) -> bool:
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
            try:
                if config.get("archive_sent_outbox", True):
                    config.outbox_sent_dir.mkdir(parents=True, exist_ok=True)
                    move_into(path, config.outbox_sent_dir, path.name)
                else:
                    path.unlink()
            except OSError as exc:
                logger.error("Fehler beim Aufräumen der Outbox-Datei %s: %s", path, exc)
                return False

        # Außerhalb des Locks: notify_outbox_changed() liest die Liste erneut.
        notify_outbox_changed()
        return True

    def count(self) -> int:
        return len(self.list_items())


outbox_manager = OutboxManager(OUTBOX_TEXTS_PATH)


# ==============================================================================
# Watchdog für den Ordner "An-Handy"
# ==============================================================================

class OutboxWatcherHandler(FileSystemEventHandler):
    def __init__(self) -> None:
        self._timer: threading.Timer | None = None
        self._lock = threading.Lock()

    def _schedule_refresh(self, src_path: str) -> None:
        try:
            rel = Path(src_path).resolve().relative_to(config.outbox_dir.resolve())
            if rel.parts and rel.parts[0].lower() == "gesendet":
                return
        except Exception:
            pass

        with self._lock:
            if self._timer:
                self._timer.cancel()
            self._timer = threading.Timer(0.6, notify_outbox_changed)
            self._timer.daemon = True
            self._timer.start()

    def on_created(self, event: Any) -> None:
        if not event.is_directory:
            self._schedule_refresh(event.src_path)

    def on_modified(self, event: Any) -> None:
        if not event.is_directory:
            self._schedule_refresh(event.src_path)

    def on_deleted(self, event: Any) -> None:
        if not event.is_directory:
            self._schedule_refresh(event.src_path)

    def on_moved(self, event: Any) -> None:
        if not event.is_directory:
            self._schedule_refresh(event.dest_path)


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


class SessionEndPayload(BaseModel):
    session: str = ""
    count: int = 0


@asynccontextmanager
async def lifespan(app: FastAPI):
    ws_manager.set_loop(asyncio.get_running_loop())
    logger.info("HTTP/WebSocket-Server gestartet auf Port %s", config.get("port"))
    yield
    logger.info("HTTP/WebSocket-Server wird beendet.")


app = FastAPI(title="WLAN-Foto-Brücke", version="2.0", lifespan=lifespan)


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
        "version": "2.0",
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


@app.post("/upload")
def upload_file(
    file: UploadFile = File(...),
    session: str = Form(default=""),
    prefix: str = Form(default=""),
    strip_exif: bool | None = Form(default=None),
    resize: bool | None = Form(default=None),
    upload_id: str = Form(default=""),
) -> dict[str, Any]:
    use_strip = config.get("strip_exif", True) if strip_exif is None else strip_exif
    use_resize = config.get("resize_images", False) if resize is None else resize
    return upload_log.run_once(
        upload_id, lambda: save_upload(file, session, prefix, use_strip, use_resize)
    )


def save_upload(
    file: UploadFile, session: str, prefix: str, strip: bool, resize: bool
) -> dict[str, Any]:
    clean_session = sanitize_name(session, fallback="")
    target_dir = config.inbox_dir / clean_session
    target_dir.mkdir(parents=True, exist_ok=True)

    name = file.filename or f"upload_{datetime.now():%H%M%S}.bin"
    raw_tmp = target_dir / f".{uuid.uuid4().hex}.raw.tmp"
    proc_tmp = target_dir / f".{uuid.uuid4().hex}.proc.tmp"
    try:
        with raw_tmp.open("wb") as out_f:
            shutil.copyfileobj(file.file, out_f, 1024 * 1024)
        ready = prepare_upload(raw_tmp, proc_tmp, name, strip, resize)
        size = ready.stat().st_size
        digest = sha256_file(ready)
        final_path = move_into(ready, target_dir, name, prefix.strip() or clean_session)
    except Exception as exc:
        logger.error("Upload fehlgeschlagen: %s", exc)
        raise HTTPException(status_code=500, detail="Speichern fehlgeschlagen") from exc
    finally:
        raw_tmp.unlink(missing_ok=True)
        proc_tmp.unlink(missing_ok=True)

    logger.info("Empfangen: %s (%d Bytes)", final_path, size)
    return {
        "status": "ok",
        "filename": final_path.name,
        "session": clean_session,
        "size": size,
        "sha256": digest,
    }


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
async def websocket_events(ws: WebSocket, token: str | None = Query(default=None)):
    if not verify_token_value(token):
        await ws.close(code=4401)
        return
    await ws_manager.connect(ws)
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
        tmp = outbox_dir / f".{uuid.uuid4().hex}.tmp"
        clip_obj.save(tmp, format="PNG")
        target = move_into(tmp, outbox_dir, f"Screenshot_{stamp}.png")
        notify_outbox_changed()
        tray_notify("An Handy gesendet", f"Screenshot bereit: {target.name}")
        return

    if isinstance(clip_obj, list):
        copied = 0
        for raw_path in clip_obj:
            src = Path(raw_path)
            if src.is_file():
                tmp = outbox_dir / f".{uuid.uuid4().hex}.tmp"
                shutil.copy2(src, tmp)
                move_into(tmp, outbox_dir, src.name)
                copied += 1
        if copied > 0:
            notify_outbox_changed()
            tray_notify("An Handy gesendet", f"{copied} Datei(en) in den Postausgang gelegt.")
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
# QR-Code-Fenster (Tkinter im eigenen Thread)
# ==============================================================================

_qr_lock = threading.Lock()


def show_qr_window() -> None:
    if not _qr_lock.acquire(blocking=False):
        return

    def _run_tk() -> None:
        try:
            import tkinter as tk
            from tkinter import ttk
            from PIL import ImageTk

            root = tk.Tk()
            root.title("WLAN-Brücke – Handy koppeln")
            root.resizable(False, False)
            root.attributes("-topmost", True)

            candidates = get_local_ipv4_candidates()
            preferred = get_preferred_ip()
            if preferred not in candidates:
                candidates.insert(0, preferred)

            frame = ttk.Frame(root, padding=16)
            frame.pack(fill="both", expand=True)

            ttk.Label(
                frame,
                text="Mit der WLAN-Brücke-App scannen:",
                font=("Segoe UI", 10, "bold"),
            ).pack(pady=(0, 2))
            ttk.Label(
                frame,
                text="Die normale Handykamera öffnet stattdessen die Weboberfläche.",
                font=("Segoe UI", 8),
            ).pack(pady=(0, 8))

            ip_row = ttk.Frame(frame)
            ip_row.pack(fill="x", pady=(0, 10))
            ttk.Label(ip_row, text="PC-IP:").pack(side="left", padx=(0, 6))
            ip_var = tk.StringVar(value=preferred)
            ip_combo = ttk.Combobox(
                ip_row, textvariable=ip_var, values=candidates, width=18, state="readonly"
            )
            ip_combo.pack(side="left", padx=(0, 6))

            qr_label = ttk.Label(frame)
            qr_label.pack(pady=4)

            url_var = tk.StringVar()
            url_entry = ttk.Entry(frame, textvariable=url_var, width=48, state="readonly")
            url_entry.pack(pady=(8, 10))

            status_var = tk.StringVar(value="")

            def render_qr(*_: Any) -> None:
                pair_url = pairing_url(ip_var.get().strip())
                if pair_url == url_var.get():
                    return
                url_var.set(pair_url)
                qr = qrcode.QRCode(box_size=6, border=2)
                qr.add_data(pair_url)
                qr.make(fit=True)
                img = qr.make_image(fill_color="black", back_color="white").convert("RGB")
                photo = ImageTk.PhotoImage(img)
                qr_label.configure(image=photo)
                qr_label.image = photo

            def save_default_ip() -> None:
                # Ist es ohnehin die automatisch erkannte IP, nichts festschreiben:
                # sonst zeigt der QR-Code nach einem IP-Wechsel die alte Adresse.
                chosen = ip_var.get().strip()
                automatic = get_local_ipv4_candidates()[0]
                config.set("override_ip", "" if chosen == automatic else chosen)
                status_var.set("Standard-IP gespeichert.")
                update_tray_state()

            def copy_url() -> None:
                pyperclip.copy(url_var.get())
                status_var.set("Link in Zwischenablage kopiert.")

            ip_combo.bind("<<ComboboxSelected>>", render_qr)

            def keep_current() -> None:
                render_qr()  # zeigt ein neu erzeugtes Token sofort an
                root.after(1000, keep_current)

            keep_current()

            btn_row = ttk.Frame(frame)
            btn_row.pack(fill="x", pady=(4, 0))
            ttk.Button(btn_row, text="IP speichern", command=save_default_ip).pack(
                side="left", padx=(0, 6)
            )
            ttk.Button(btn_row, text="Link kopieren", command=copy_url).pack(
                side="left", padx=(0, 6)
            )
            ttk.Button(btn_row, text="Schließen", command=root.destroy).pack(side="right")

            ttk.Label(frame, textvariable=status_var, foreground="#15803d").pack(
                pady=(6, 0)
            )

            root.mainloop()
        except Exception as exc:
            logger.error("Fehler im QR-Fenster: %s", exc)
        finally:
            _qr_lock.release()

    threading.Thread(target=_run_tk, daemon=True).start()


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
    observer = Observer()
    observer.schedule(OutboxWatcherHandler(), str(config.outbox_dir), recursive=False)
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
    show_qr_window()


def toggle_autostart() -> None:
    try:
        winint.set_autostart(not winint.is_autostart_enabled(), Path(__file__).resolve())
    except OSError as exc:
        logger.error("Autostart konnte nicht geändert werden: %s", exc)
        tray_notify("Autostart nicht geändert", str(exc)[:200])
    update_tray_state()


def shutdown_app(icon: pystray.Icon, item: Any) -> None:
    logger.info("Beende WLAN-Brücke…")
    if announcer:
        announcer.stop()
    if observer:
        observer.stop()
    if uvicorn_server:
        uvicorn_server.should_exit = True
    icon.stop()


def build_tray_menu() -> pystray.Menu:
    return pystray.Menu(
        pystray.MenuItem(
            lambda _: status_line(outbox_manager.count()),
            None,
            enabled=False,
        ),
        pystray.Menu.SEPARATOR,
        pystray.MenuItem("QR-Code zum Koppeln zeigen", lambda *_: show_qr_window(), default=True),
        pystray.MenuItem(
            lambda _: "Zwischenablage ans Handy senden"
            + (f" ({winint.hotkey_label(config.get('hotkey'))})" if hotkey_active else ""),
            lambda *_: send_clipboard_to_phone(),
        ),
        pystray.Menu.SEPARATOR,
        pystray.MenuItem('Ordner "Vom-Handy" öffnen', lambda *_: open_path_in_explorer(config.inbox_dir)),
        pystray.MenuItem('Ordner "An-Handy" öffnen', lambda *_: open_path_in_explorer(config.outbox_dir)),
        pystray.Menu.SEPARATOR,
        pystray.MenuItem(
            "EXIF & GPS aus Fotos und Videos entfernen",
            lambda *_: (config.toggle("strip_exif"), update_tray_state()),
            checked=lambda _: bool(config.get("strip_exif", True)),
        ),
        pystray.MenuItem(
            lambda _: f"Fotos verkleinern (max. {config.get('max_image_px', 2000)} px)",
            lambda *_: (config.toggle("resize_images"), update_tray_state()),
            checked=lambda _: bool(config.get("resize_images", False)),
        ),
        pystray.MenuItem(
            "Gesendete Outbox archivieren",
            lambda *_: (config.toggle("archive_sent_outbox"), update_tray_state()),
            checked=lambda _: bool(config.get("archive_sent_outbox", True)),
        ),
        pystray.MenuItem(
            "Handy-Text in Zwischenablage",
            lambda *_: (config.toggle("incoming_text_to_clipboard"), update_tray_state()),
            checked=lambda _: bool(config.get("incoming_text_to_clipboard", True)),
        ),
        pystray.Menu.SEPARATOR,
        pystray.MenuItem(
            "Mit Windows starten",
            lambda *_: toggle_autostart(),
            checked=lambda _: winint.is_autostart_enabled(),
            visible=winint.IS_WINDOWS,
        ),
        pystray.MenuItem("Neues Token erzeugen…", lambda *_: renew_token()),
        pystray.MenuItem("config.json öffnen", lambda *_: open_path_in_explorer(CONFIG_PATH)),
        pystray.MenuItem("Beenden", shutdown_app),
    )


def main() -> None:
    global tray_icon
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
        start_server_thread()
        start_watcher()
        start_announcer()
        start_clipboard_hotkey()
        update_tray_state()
        if config.is_first_start:
            show_qr_window()

    tray_icon.run(setup=on_tray_ready)


if __name__ == "__main__":
    main()
