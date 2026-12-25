"""Entfernt Metadaten aus HEIC-Fotos und MP4/MOV-Videos direkt in der Datei.

Es wird nichts neu kodiert: Die Metadaten werden an Ort und Stelle überschrieben,
alle Positionen in der Datei bleiben gleich. Bild- und Tondaten sind danach
bitgenau dieselben.
"""

from __future__ import annotations

import os
from pathlib import Path
from typing import BinaryIO, Iterator

import pillow_heif

HEIF_EXTENSIONS = {".heic", ".heif", ".hif"}
VIDEO_EXTENSIONS = {".mp4", ".mov", ".m4v", ".3gp"}

# Gültiger, aber leerer EXIF-Block; der Rest des alten Blocks wird genullt.
EMPTY_EXIF = b"Exif\0\0MM\0*\0\0\0\x08\0\0"

CONTAINER_BOXES = {b"moov", b"trak"}
# udta: u. a. GPS-Position (©xyz), meta: Apple-/Android-Angaben, uuid: XMP
METADATA_BOXES = {b"udta", b"meta", b"uuid"}


def strip_heif(path: Path) -> None:
    data = path.read_bytes()
    for image in pillow_heif.open_heif(path):
        exif = image.info.get("exif")
        if exif:
            data = _replace_once(data, exif, EMPTY_EXIF.ljust(len(exif), b"\0"))
        xmp = image.info.get("xmp")
        if xmp:
            data = _replace_once(data, xmp, b" " * len(xmp))
    path.write_bytes(data)


def _replace_once(data: bytes, old: bytes, new: bytes) -> bytes:
    if len(new) != len(old) or old not in data:  # len: EXIF kürzer als EMPTY_EXIF
        raise ValueError("Metadaten nicht als zusammenhängender Block gefunden")
    return data.replace(old, new)


def strip_video(path: Path) -> None:
    with path.open("r+b") as f:
        end = f.seek(0, os.SEEK_END)
        # Erst vollständig einlesen, dann schreiben: Bei einer defekten Datei
        # bleibt so das Original unverändert.
        boxes = list(_metadata_boxes(f, 0, end))
        for start, header, size in boxes:
            f.seek(start + 4)
            f.write(b"free")
            f.seek(start + header)
            f.write(bytes(size - header))


def _metadata_boxes(f: BinaryIO, pos: int, end: int) -> Iterator[tuple[int, int, int]]:
    """Liefert (Position, Kopflänge, Gesamtlänge) aller Metadaten-Boxen."""
    for kind, start, header, size in iter_boxes(f, pos, end):
        if kind in METADATA_BOXES:
            yield start, header, size
        elif kind in CONTAINER_BOXES:
            yield from _metadata_boxes(f, start + header, start + size)


def iter_boxes(
    f: BinaryIO, pos: int, end: int
) -> Iterator[tuple[bytes, int, int, int]]:
    """Liefert (Art, Position, Kopflänge, Gesamtlänge) der Boxen einer Ebene."""
    while pos + 8 <= end:
        f.seek(pos)
        size = int.from_bytes(f.read(4), "big")
        kind = f.read(4)
        header = 8
        if size == 1:
            size = int.from_bytes(f.read(8), "big")
            header = 16
        elif size == 0:
            size = end - pos
        if size < header or pos + size > end:
            raise ValueError("Beschädigte oder unbekannte Videodatei")
        yield kind, pos, header, size
        pos += size
