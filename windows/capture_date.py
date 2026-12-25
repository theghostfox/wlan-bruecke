"""Ermittelt das Aufnahmedatum, damit Fotos am PC richtig sortiert bleiben.

Beim Entfernen der Metadaten geht das Datum im Bild verloren. Es wird deshalb vorher
gelesen und als Dateidatum gesetzt; im Bild selbst steht danach nichts mehr davon.
"""

from __future__ import annotations

from datetime import datetime, timezone
from pathlib import Path
import time

import pillow_heif
from PIL import Image

from media_metadata import HEIF_EXTENSIONS, VIDEO_EXTENSIONS, iter_boxes

EXIF_IFD = 0x8769
DATE_TIME_ORIGINAL = 0x9003
OFFSET_TIME_ORIGINAL = 0x9011
IMAGE_EXTENSIONS = {".jpg", ".jpeg", ".png", ".webp"} | HEIF_EXTENSIONS

# MP4 zählt Sekunden ab dem 1.1.1904
MP4_EPOCH_OFFSET = 2_082_844_800
EARLIEST = datetime(1990, 1, 1, tzinfo=timezone.utc).timestamp()


def capture_timestamp(path: Path, ext: str, reported_ms: int = 0) -> float | None:
    """Unix-Zeit der Aufnahme oder None. reported_ms ist die Angabe des Handys."""
    reported = _plausible(reported_ms / 1000)
    if ext in IMAGE_EXTENSIONS:
        return _from_exif(path, ext) or reported
    if ext in VIDEO_EXTENSIONS:
        # Manche Handys schreiben ins Video Ortszeit statt UTC, daher erst das Handy fragen.
        return reported or _from_video(path)
    return reported


def _plausible(timestamp: float) -> float | None:
    return timestamp if EARLIEST < timestamp < time.time() + 86_400 else None


def _from_exif(path: Path, ext: str) -> float | None:
    try:
        if ext in HEIF_EXTENSIONS:
            exif = Image.Exif()
            exif.load(pillow_heif.open_heif(path).info.get("exif") or b"")
        else:
            with Image.open(path) as img:
                exif = img.getexif()
        details = exif.get_ifd(EXIF_IFD)
        text = str(details[DATE_TIME_ORIGINAL]).strip("\0 ")
        offset = str(details.get(OFFSET_TIME_ORIGINAL, "")).strip("\0 ")
        try:
            taken = datetime.strptime(text + offset, "%Y:%m:%d %H:%M:%S%z")
        except ValueError:
            taken = datetime.strptime(text, "%Y:%m:%d %H:%M:%S")  # Ortszeit des PCs
        return _plausible(taken.timestamp())
    except Exception:
        return None  # kein oder unlesbares EXIF ist völlig normal


def _from_video(path: Path) -> float | None:
    try:
        with path.open("rb") as f:
            for kind, start, header, size in iter_boxes(f, 0, path.stat().st_size):
                if kind != b"moov":
                    continue
                for inner, pos, inner_header, _ in iter_boxes(f, start + header, start + size):
                    if inner == b"mvhd":
                        f.seek(pos + inner_header)
                        version = f.read(4)[0]
                        created = int.from_bytes(f.read(8 if version == 1 else 4), "big")
                        return _plausible(created - MP4_EPOCH_OFFSET)
    except (ValueError, OSError, IndexError):
        pass
    return None
