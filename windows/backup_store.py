"""Verzeichnis der automatischen Foto-Sicherung.

Gemerkt wird die Prüfsumme jedes Originals. Dadurch entstehen keine Duplikate, auch
nicht nach einer Neuinstallation der App, und am PC gelöschte Fotos kommen nicht zurück.
"""

from __future__ import annotations

from pathlib import Path
import sqlite3
import threading
import time
import uuid


class BackupStore:
    def __init__(self, db_path: Path) -> None:
        self._lock = threading.Lock()
        self._db = sqlite3.connect(db_path, check_same_thread=False)
        with self._lock, self._db:
            self._db.execute(
                "CREATE TABLE IF NOT EXISTS files (device TEXT, sha256 TEXT, path TEXT,"
                " size INTEGER, saved_at REAL, PRIMARY KEY (device, sha256))"
            )
            self._db.execute("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT)")
            self._db.execute(
                "INSERT OR IGNORE INTO meta VALUES ('backup_id', ?)", (uuid.uuid4().hex,)
            )

    @property
    def backup_id(self) -> str:
        """Ändert sich, wenn die Handys ihre Merkliste neu abgleichen sollen."""
        with self._lock:
            return self._db.execute("SELECT value FROM meta WHERE key='backup_id'").fetchone()[0]

    def contains(self, device: str, sha256: str) -> bool:
        with self._lock:
            row = self._db.execute(
                "SELECT 1 FROM files WHERE device=? AND sha256=?", (device, sha256)
            ).fetchone()
        return row is not None

    def missing(self, device: str, hashes: list[str]) -> list[str]:
        return [h for h in hashes if not self.contains(device, h)]

    def add(self, device: str, sha256: str, path: Path, size: int) -> None:
        with self._lock, self._db:
            self._db.execute(
                "INSERT OR REPLACE INTO files VALUES (?, ?, ?, ?, ?)",
                (device, sha256, str(path), size, time.time()),
            )

    def forget_deleted(self) -> int:
        """Vergisst Fotos, deren Datei fehlt; sie werden dann erneut gesichert."""
        with self._lock, self._db:
            rows = self._db.execute("SELECT device, sha256, path FROM files").fetchall()
            gone = [(device, sha) for device, sha, path in rows if not Path(path).exists()]
            self._db.executemany("DELETE FROM files WHERE device=? AND sha256=?", gone)
            if gone:
                self._db.execute(
                    "UPDATE meta SET value=? WHERE key='backup_id'", (uuid.uuid4().hex,)
                )
        return len(gone)

    def close(self) -> None:
        with self._lock:
            self._db.close()
