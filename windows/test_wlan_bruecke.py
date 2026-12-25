"""Tests für den Windows-Server. Start: python -m pytest windows

Jeder Test lädt eine Kopie des Servers in einen leeren Ordner, damit weder die
echte config.json noch der echte Ordner "WLAN-Bruecke" berührt werden.
"""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import socket
import sys
import threading
import time

os.environ.setdefault("PYSTRAY_BACKEND", "dummy")

from fastapi.testclient import TestClient
from PIL import Image, ImageCms
import pillow_heif
import pytest

import windows_integration as winint

SOURCE = Path(__file__).with_name("wlan_bruecke.py")
TOKEN = "test-token"
AUTH = {"X-Auth-Token": TOKEN}
ORIENTATION, MAKE, GPS_IFD = 0x0112, 0x010F, 0x8825


def load_server(folder: Path, config_text: str | None = None):
    folder.mkdir(parents=True, exist_ok=True)
    shutil.copy(SOURCE, folder / "wlan_bruecke.py")
    if config_text is None:
        config_text = json.dumps({"token": TOKEN, "base_dir": str(folder / "data")})
    (folder / "config.json").write_text(config_text, encoding="utf-8")
    spec = importlib.util.spec_from_file_location("wlan_bruecke_test", folder / "wlan_bruecke.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


@pytest.fixture
def server(tmp_path):
    return load_server(tmp_path / "app")


@pytest.fixture
def client(server):
    with TestClient(server.app) as c:
        yield c


def photo(fmt="JPEG", orientation=6, size=(400, 200), quality=97, **extra) -> bytes:
    img = Image.effect_noise(size, 40).convert("RGB")
    img.paste((255, 0, 0), (0, 0, size[0] // 2, size[1]))
    exif = Image.Exif()
    exif[ORIENTATION] = orientation
    exif[MAKE] = "GeheimeKamera"
    exif.get_ifd(GPS_IFD)[1] = "N"
    exif.get_ifd(GPS_IFD)[2] = (52.0, 30.0, 0.0)
    buf = io.BytesIO()
    img.save(buf, fmt, quality=quality, exif=exif, **extra)
    return buf.getvalue()


def upload(client, name, data, **form):
    r = client.post("/upload", headers=AUTH, files={"file": (name, data)}, data=form)
    assert r.status_code == 200, r.text
    return r.json()


def in_time(fn, seconds=5):
    """Führt fn in einem Thread aus und schlägt fehl, statt ewig zu hängen."""
    result = []
    t = threading.Thread(target=lambda: result.append(fn()), daemon=True)
    t.start()
    t.join(seconds)
    assert not t.is_alive(), "Aufruf hängt (Deadlock)"
    return result[0]


# --- Postausgang --------------------------------------------------------------

def test_ack_text_does_not_deadlock(server):
    item = server.outbox_manager.add_text("Hallo")
    assert in_time(lambda: server.outbox_manager.ack_item(item["id"])) is True
    assert in_time(server.outbox_manager.list_items) == []


def test_file_roundtrip_and_archive(server, client):
    (server.config.outbox_dir / "Rechnung März.pdf").write_bytes(b"pdf")
    item = client.get("/outbox", headers=AUTH).json()["items"][0]
    assert client.get(f"/outbox/{item['id']}", headers=AUTH).content == b"pdf"
    assert client.post(f"/outbox/{item['id']}/ack", headers=AUTH).status_code == 200
    assert client.get("/outbox", headers=AUTH).json()["items"] == []
    assert len(list(server.config.outbox_sent_dir.iterdir())) == 1


def names(server) -> dict[str, str]:
    return {f"{i['folder']}/{i['name']}".lstrip("/"): i["id"] for i in server.outbox_manager.list_items()}


def test_folders_keep_their_structure(server, client, tmp_path):
    trip = tmp_path / "Urlaub 2026"
    (trip / "Tag 1").mkdir(parents=True)
    (trip / "Karte.pdf").write_bytes(b"karte")
    (trip / "Tag 1" / "Bild (1).jpg").write_bytes(b"bild")
    (trip / "Tag 1" / "Thumbs.db").write_bytes(b"muell")
    assert server.add_paths_to_outbox([trip]) == 1
    assert server.add_paths_to_outbox([trip]) == 1  # gleicher Name: nichts überschreiben

    found = names(server)
    assert set(found) == {
        "Urlaub 2026/Karte.pdf", "Urlaub 2026/Tag 1/Bild (1).jpg",
        "Urlaub 2026 (2)/Karte.pdf", "Urlaub 2026 (2)/Tag 1/Bild (1).jpg",
    }
    item = found["Urlaub 2026/Tag 1/Bild (1).jpg"]
    assert client.get(f"/outbox/{item}", headers=AUTH).content == b"bild"
    assert client.post(f"/outbox/{item}/ack", headers=AUTH).status_code == 200
    assert (server.config.outbox_sent_dir / "Urlaub 2026/Tag 1/Bild (1).jpg").exists()

    # Der Ordner bleibt erst noch, falls der Explorer weiter hineinkopiert.
    folder = server.config.outbox_dir / "Urlaub 2026" / "Tag 1"
    server.outbox_manager.remove_emptied_folders()
    assert folder.exists()
    server.outbox_manager.remove_emptied_folders(min_age_seconds=0)
    assert not folder.exists() and folder.parent.exists()


def test_outbox_cannot_swallow_itself(server):
    (server.config.outbox_dir / "a.txt").write_text("x")
    assert server.add_paths_to_outbox([server.config.base_dir, server.config.outbox_dir]) == 0
    assert server.add_paths_to_outbox([server.config.outbox_dir / "a.txt"]) == 0
    assert set(names(server)) == {"a.txt"}


def test_archived_file_can_be_sent_again(server):
    (server.config.outbox_dir / "a b.txt").write_text("x")
    server.outbox_manager.ack_item(names(server)["a b.txt"])
    assert names(server) == {}
    assert server.add_paths_to_outbox([server.config.outbox_sent_dir / "a b.txt"]) == 1
    assert set(names(server)) == {"a b.txt"}


def test_removing_in_the_window_never_deletes(server):
    server.config.set("archive_sent_outbox", False)
    (server.config.outbox_dir / "einzig.txt").write_text("x")
    server.outbox_manager.ack_item(names(server)["einzig.txt"], always_archive=True)
    assert (server.config.outbox_sent_dir / "einzig.txt").exists()


def test_leftovers_of_a_crash_are_removed(server):
    outbox = server.config.outbox_dir
    half = server.temporary_path(outbox)
    half.mkdir()
    (half / "x").write_text("x")
    (outbox / ".eigene.tmp").write_text("behalten")
    server.remove_leftovers()
    assert [p.name for p in outbox.iterdir() if p.name.startswith(".")] == [".eigene.tmp"]


# --- Upload -------------------------------------------------------------------

def test_parallel_uploads_with_same_name_lose_nothing(server, client):
    with ThreadPoolExecutor(8) as pool:
        names = list(pool.map(
            lambda i: upload(client, "IMG.bin", bytes([i]) * 3_000_000)["filename"], range(16)
        ))
    assert len(set(names)) == 16
    contents = {p.read_bytes()[0] for p in server.config.inbox_dir.iterdir()}
    assert contents == set(range(16))


def test_repeated_upload_id_does_not_create_a_duplicate(server, client):
    with ThreadPoolExecutor(4) as pool:
        results = list(pool.map(
            lambda _: upload(client, "a.bin", b"x" * 2_000_000, upload_id="u1"), range(4)
        ))
    assert all(r == results[0] for r in results)
    assert len(list(server.config.inbox_dir.iterdir())) == 1


def test_failed_upload_can_be_retried_with_same_id(server, client, monkeypatch):
    original = server.sha256_file
    monkeypatch.setattr(server, "sha256_file", lambda p: 1 / 0)
    form = {"files": {"file": ("a.bin", b"x")}, "data": {"upload_id": "u1"}}
    assert client.post("/upload", headers=AUTH, **form).status_code == 500
    monkeypatch.setattr(server, "sha256_file", original)
    assert client.post("/upload", headers=AUTH, **form).status_code == 200


def test_failed_upload_leaves_no_files(server, client, monkeypatch):
    monkeypatch.setattr(server, "sha256_file", lambda p: 1 / 0)
    r = client.post("/upload", headers=AUTH, files={"file": ("a.bin", b"x")})
    assert r.status_code == 500
    assert list(server.config.inbox_dir.iterdir()) == []


@pytest.mark.parametrize("name", ["CON.txt", "nul", "com1.jpg", "a" * 99 + "..b.txt"])
def test_windows_reserved_names_are_avoided(server, name):
    stem = server.sanitize_name(Path(name).stem)
    assert stem.split(".")[0].upper() not in {"CON", "NUL", "COM1"}
    assert not stem.endswith(".")


@pytest.mark.parametrize("folder,expected", [
    ("Urlaub 2026/Tag 1", "Urlaub 2026/Tag 1"),
    ("../../Windows/./x", "Windows/x"),
    ("C:\\\\böse/con/ende. ", "C_/böse/_con/ende"),
])
def test_uploaded_folder_stays_inside_the_inbox(server, client, folder, expected):
    upload(client, "Mein Bild.txt", b"x", folder=folder)
    assert (server.config.inbox_dir / expected / "Mein Bild.txt").read_bytes() == b"x"


# --- Aufnahmedatum ------------------------------------------------------------

TAKEN = datetime(2021, 7, 4, 12, 30, tzinfo=timezone.utc).timestamp()


def dated_photo(offset: str | None = "+02:00") -> bytes:
    exif = Image.Exif()
    details = exif.get_ifd(0x8769)
    details[0x9003] = "2021:07:04 14:30:00"
    if offset:
        details[0x9011] = offset
    buf = io.BytesIO()
    Image.new("RGB", (60, 40), "red").save(buf, "JPEG", exif=exif)
    return buf.getvalue()


def file_date(server, name: str) -> float:
    return (server.config.inbox_dir / name).stat().st_mtime


def test_capture_date_survives_stripping(server, client):
    upload(client, "a.jpg", dated_photo(), strip_exif="true", taken_at="1000000000000")
    assert file_date(server, "a.jpg") == TAKEN
    assert b"2021:07:04" not in (server.config.inbox_dir / "a.jpg").read_bytes()


def test_capture_date_without_time_zone_is_local_time(server, client):
    upload(client, "a.jpg", dated_photo(offset=None), strip_exif="true")
    assert datetime.fromtimestamp(file_date(server, "a.jpg")) == datetime(2021, 7, 4, 14, 30)


def test_date_reported_by_the_phone_is_the_fallback(server, client):
    upload(client, "a.pdf", b"x", taken_at=str(int(TAKEN * 1000)))
    assert file_date(server, "a.pdf") == TAKEN
    upload(client, "b.pdf", b"x", taken_at="5")  # unplausibel: heutiges Datum
    assert abs(file_date(server, "b.pdf") - time.time()) < 60


def test_video_date(server, client):
    mvhd = b"\0" * 4 + int(TAKEN + 2_082_844_800).to_bytes(4, "big") + b"\0" * 12
    upload(client, "v.mp4", box(b"ftyp", b"isom") + box(b"moov", box(b"mvhd", mvhd)))
    assert file_date(server, "v.mp4") == TAKEN


# --- Foto-Sicherung -----------------------------------------------------------

def backup(client, name: str, data: bytes, **form):
    sha = hashlib.sha256(data).hexdigest()
    return client.post(
        "/upload", headers=AUTH, files={"file": (name, data)},
        data={"kind": "backup", "device": "Pixel 8", "sha256": sha, **form},
    )


def missing(client, *files: bytes) -> tuple[str, int]:
    r = client.post("/backup/check", headers=AUTH, json={
        "device": "Pixel 8", "hashes": [hashlib.sha256(f).hexdigest() for f in files],
    }).json()
    return r["backup_id"], len(r["missing"])


def test_backup_keeps_originals_sorted_by_month_without_duplicates(server, client):
    data = dated_photo()
    assert missing(client, data)[1] == 1
    for _ in range(2):
        assert backup(client, "PXL 1.jpg", data).status_code == 200
    month = server.config.backup_dir / "Pixel 8" / "2021-07"
    assert [p.name for p in month.iterdir()] == ["PXL 1.jpg"]
    assert (month / "PXL 1.jpg").read_bytes() == data  # unverändert, trotz strip_exif
    assert (month / "PXL 1.jpg").stat().st_mtime == TAKEN
    assert missing(client, data)[1] == 0


def test_photo_deleted_on_pc_only_returns_on_request(server, client):
    data = dated_photo()
    backup(client, "a.jpg", data)
    first_id, _ = missing(client, data)
    (server.config.backup_dir / "Pixel 8" / "2021-07" / "a.jpg").unlink()
    assert missing(client, data) == (first_id, 0)
    assert server.backup_store.forget_deleted() == 1
    second_id, count = missing(client, data)
    assert count == 1 and second_id != first_id


def test_damaged_backup_upload_is_refused(server, client):
    r = backup(client, "a.jpg", b"kaputt", sha256="0" * 64)
    assert r.status_code == 500
    assert not server.config.backup_dir.exists() or not list(server.config.backup_dir.rglob("*.jpg"))


def test_history_groups_backups(server, client):
    upload(client, "a.txt", b"x")
    for i in range(5):
        backup(client, f"{i}.jpg", bytes([i]) * 10)
    entries = server.history.entries()
    assert [(e["kind"], e["count"]) for e in entries] == [("backup", 5), ("file", 1)]
    assert server.History(server.HISTORY_PATH).entries() == entries


# --- Bilder -------------------------------------------------------------------

@pytest.mark.parametrize("fmt,name", [("JPEG", "a.jpg"), ("PNG", "a.png"), ("WEBP", "a.webp")])
def test_strip_removes_metadata_and_keeps_rotation(server, client, fmt, name):
    upload(client, name, photo(fmt), strip_exif="true")
    raw = (server.config.inbox_dir / name).read_bytes()
    assert b"GeheimeKamera" not in raw
    with Image.open(io.BytesIO(raw)) as img:
        assert img.size == (200, 400)
        assert not dict(img.getexif())


def test_strip_keeps_jpeg_quality_and_color_profile(server, client):
    icc = ImageCms.ImageCmsProfile(ImageCms.createProfile("sRGB")).tobytes()
    data = photo(icc_profile=icc)
    upload(client, "a.jpg", data, strip_exif="true")
    with Image.open(io.BytesIO(data)) as before, Image.open(server.config.inbox_dir / "a.jpg") as after:
        assert after.quantization == before.quantization
        assert after.info.get("icc_profile") == icc


def test_resize_with_exif_does_not_rotate_twice(server, client):
    upload(client, "a.jpg", photo(size=(4000, 2000)), strip_exif="false", resize="true")
    with Image.open(server.config.inbox_dir / "a.jpg") as img:
        exif = img.getexif()
        assert img.size == (1000, 2000)
        assert exif.get(ORIENTATION, 1) == 1
        assert exif[MAKE] == "GeheimeKamera"


def test_animation_survives(server, client):
    frames = [Image.new("RGB", (50, 50), c) for c in ("red", "green", "blue")]
    buf = io.BytesIO()
    frames[0].save(buf, "WEBP", save_all=True, append_images=frames[1:], duration=100)
    upload(client, "a.webp", buf.getvalue(), strip_exif="true")
    with Image.open(server.config.inbox_dir / "a.webp") as img:
        assert img.n_frames == 3


@pytest.mark.parametrize("strip", ["true", "false"])
def test_photo_with_gps_blanked_by_android(server, client, strip):
    """Beim Teilen überschreibt Android die GPS-Werte im EXIF mit Nullen."""
    data = photo()
    gps = bytes.fromhex("00000034 00000001 0000001e 00000001 00000000 00000001")
    assert data.count(gps) == 1
    upload(client, "a.jpg", data.replace(gps, bytes(len(gps))), strip_exif=strip, resize="true")
    raw = (server.config.inbox_dir / "a.jpg").read_bytes()
    assert (b"GeheimeKamera" in raw) == (strip == "false")
    with Image.open(io.BytesIO(raw)) as img:
        assert img.size == (200, 400)


def test_multi_picture_and_cmyk_jpegs(server, client):
    """MPO: JPEG mit Zusatzbild (Ultra HDR u. a.), kommt so von vielen Handys."""
    a, b = (Image.new("RGB", (60, 40), c) for c in ("red", "blue"))
    mpo, cmyk = io.BytesIO(), io.BytesIO()
    a.save(mpo, "MPO", save_all=True, append_images=[b])
    Image.new("CMYK", (60, 40), (0, 255, 255, 0)).save(cmyk, "JPEG")
    for name, data in (("mpo.jpg", mpo), ("cmyk.jpg", cmyk)):
        upload(client, name, data.getvalue(), strip_exif="true")
        with Image.open(server.config.inbox_dir / name) as img:
            assert (img.format, img.mode, img.size) == ("JPEG", "RGB", (60, 40))
            r, g, _ = img.getpixel((30, 20))
            assert r > 200 and g < 60


def test_heic_metadata_is_blanked_without_reencoding(server, client):
    pillow_heif.register_heif_opener()
    exif = Image.Exif()
    exif[MAKE] = "GeheimeKamera"
    exif.get_ifd(GPS_IFD)[1] = "N"
    buf = io.BytesIO()
    Image.effect_noise((200, 100), 40).convert("RGB").save(
        buf, "HEIF", exif=exif.tobytes(), xmp=b"<x:xmpmeta>geheimer Ort</x:xmpmeta>"
    )
    upload(client, "a.HEIC", buf.getvalue(), strip_exif="true")
    raw = (server.config.inbox_dir / "a.heic").read_bytes()
    assert len(raw) == len(buf.getvalue())
    assert b"GeheimeKamera" not in raw and b"geheimer Ort" not in raw
    with Image.open(io.BytesIO(raw)) as after, Image.open(buf) as before:
        assert not dict(after.getexif())
        assert after.tobytes() == before.tobytes()


def box(kind: bytes, payload: bytes, large=False) -> bytes:
    if large:
        return (1).to_bytes(4, "big") + kind + (len(payload) + 16).to_bytes(8, "big") + payload
    return (len(payload) + 8).to_bytes(4, "big") + kind + payload


def test_video_metadata_is_blanked_in_place(server, client):
    geo = b"+52.5200+013.4050/"
    trak = box(b"trak", box(b"tkhd", b"T" * 20) + box(b"udta", geo))
    moov = box(b"moov", box(b"mvhd", b"M" * 20) + trak + box(b"udta", geo) + box(b"meta", geo))
    media = box(b"mdat", b"udta" + bytes(range(256)), large=True)
    video = box(b"ftyp", b"isom") + media + moov
    upload(client, "v.mp4", video, strip_exif="true")
    raw = (server.config.inbox_dir / "v.mp4").read_bytes()
    assert len(raw) == len(video)
    assert geo not in raw
    assert media in raw and b"T" * 20 in raw and b"M" * 20 in raw


def test_broken_video_is_kept_unchanged_and_reported(server, client, monkeypatch):
    messages = []
    monkeypatch.setattr(server, "tray_notify", lambda *a: messages.append(a))
    broken = box(b"udta", b"x" * 10) + b"\xff\xff\xff\xffmoov"
    upload(client, "v.mp4", broken, strip_exif="true")
    assert (server.config.inbox_dir / "v.mp4").read_bytes() == broken
    assert messages


# --- Authentifizierung --------------------------------------------------------

@pytest.mark.parametrize("path", ["/ping", "/outbox", "/outbox/x", "/docs", "/openapi.json"])
def test_everything_but_the_page_needs_a_token(client, path):
    assert client.get("/").status_code == 200
    assert client.get(path).status_code == 401


def test_non_ascii_token_is_rejected_cleanly(client):
    assert client.get("/ping", params={"token": "schlüssel"}).status_code == 401


def test_unauthorized_upload_is_refused_before_the_body_is_read(server):
    """Ohne Token darf niemand die Platte mit Uploads füllen."""
    import asyncio

    chunks = 0

    async def receive():
        nonlocal chunks
        chunks += 1
        head = b'--B\r\nContent-Disposition: form-data; name="file"; filename="a"\r\n\r\n'
        return {"type": "http.request", "body": head if chunks == 1 else b"x" * 1000, "more_body": chunks < 50}

    sent = []

    async def send(message):
        sent.append(message)

    scope = {
        "type": "http", "method": "POST", "path": "/upload", "raw_path": b"/upload",
        "query_string": b"", "root_path": "", "scheme": "http", "http_version": "1.1",
        "headers": [(b"content-type", b"multipart/form-data; boundary=B")],
        "client": ("1.2.3.4", 1), "server": ("x", 80),
    }
    asyncio.run(server.app(scope, receive, send))
    assert sent[0]["status"] == 401
    assert chunks <= 1


# --- Konfiguration & Start ----------------------------------------------------

def test_config_with_bom_is_accepted(tmp_path):
    cfg = json.dumps({"token": "behalten", "base_dir": str(tmp_path / "d")})
    assert load_server(tmp_path / "app", "\ufeff" + cfg).config.get("token") == "behalten"


def test_broken_config_is_backed_up(tmp_path, monkeypatch):
    monkeypatch.setenv("HOME", str(tmp_path / "home"))
    monkeypatch.setenv("USERPROFILE", str(tmp_path / "home"))
    load_server(tmp_path / "app", '{"token": "alt", "base_dir": "C:\\Users"}')
    backups = list((tmp_path / "app").glob("config*.bak"))
    assert backups and '"alt"' in backups[0].read_text(encoding="utf-8")


def test_occupied_port_is_reported(server, monkeypatch):
    messages = []
    monkeypatch.setattr(server, "tray_notify", lambda *a: messages.append(a))
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        s.listen()
        server.config.data.update(host="127.0.0.1", port=s.getsockname()[1])
        server.start_server_thread().join(10)
    assert messages


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def test_https_certificate_matches_the_pairing_link(server):
    import base64
    import ssl
    from urllib.parse import parse_qs, urlparse

    port = free_port()
    server.config.data.update(host="127.0.0.1", port=port)
    server.start_server_thread()
    link = urlparse(server.pairing_url("127.0.0.1"))
    assert link.scheme == "https"

    context = ssl._create_unverified_context()
    for _ in range(50):
        try:
            with socket.create_connection(("127.0.0.1", port), 5) as raw:
                with context.wrap_socket(raw) as tls:
                    der = tls.getpeercert(binary_form=True)
            break
        except OSError:
            time.sleep(0.1)
    digest = base64.urlsafe_b64encode(hashlib.sha256(der).digest()).decode().rstrip("=")
    assert parse_qs(link.query) == {"token": [TOKEN], "fp": [digest]}
    server.uvicorn_server.should_exit = True


def test_identity_survives_restart(tmp_path):
    first = load_server(tmp_path / "app").get_tls_identity().fingerprint
    assert load_server(tmp_path / "app").get_tls_identity().fingerprint == first


def test_new_token_locks_out_old_phones(server, client, monkeypatch):
    from starlette.websockets import WebSocketDisconnect

    monkeypatch.setattr(winint, "ask_yes_no", lambda *a: True)
    with client.websocket_connect(f"/events?token={TOKEN}") as ws:
        assert ws.receive_json()["event"] == "connected"
        server.renew_token()
        with pytest.raises(WebSocketDisconnect):
            ws.receive_json()
    assert client.get("/ping", headers=AUTH).status_code == 401


@pytest.mark.parametrize("combo,expected", [("ctrl+alt+h", (3, 0x48)), ("Win + F9", (8, 0x78))])
def test_hotkey_parsing(combo, expected):
    assert winint.parse_hotkey(combo) == expected


@pytest.mark.parametrize("combo", ["h", "ctrl+", "strg+h", "ctrl+f99", "ctrl+ä"])
def test_invalid_hotkeys(combo):
    with pytest.raises(ValueError):
        winint.parse_hotkey(combo)


# --- Zweiter Programmstart ----------------------------------------------------

@pytest.fixture
def running(server, monkeypatch):
    """Eine laufende Instanz mit echtem HTTPS-Port."""
    port = free_port()
    server.config.data.update(host="127.0.0.1", port=port)
    server.start_server_thread()
    for _ in range(50):
        if server.local_request("/ping"):
            break
        time.sleep(0.1)
    yield server
    server.uvicorn_server.should_exit = True


def wait_for(condition, seconds=5):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        if condition():
            return True
        time.sleep(0.05)
    return False


def test_second_start_hands_files_over(running, tmp_path):
    file = tmp_path / "Bericht 1.txt"
    file.write_text("x")
    assert running.hand_over_to_running_instance([str(file)], background=False)
    assert wait_for(lambda: "Bericht 1.txt" in names(running))


def test_second_start_shows_the_window(running, monkeypatch):
    shown = []
    monkeypatch.setattr(running, "show_window", lambda *a: shown.append(1))
    assert running.hand_over_to_running_instance([], background=True)
    assert not shown  # Autostart soll nichts aufpoppen lassen
    assert running.hand_over_to_running_instance([], background=False)
    assert shown


def test_no_running_instance(server):
    server.config.data.update(port=free_port())
    assert not server.hand_over_to_running_instance([], background=False)


def test_other_version_is_replaced_only_after_asking(running, monkeypatch):
    stopped = []
    monkeypatch.setattr(running, "VERSION", "neu")
    monkeypatch.setattr(running, "local_request", lambda *a: {"version": "2.0"})
    monkeypatch.setattr(winint, "find_running_instance", lambda port: object())
    monkeypatch.setattr(winint, "stop_process", lambda p: stopped.append(p) or True)
    monkeypatch.setattr(winint, "ask_yes_no", lambda *a: False)
    assert running.hand_over_to_running_instance([], background=False)
    assert not stopped
    monkeypatch.setattr(winint, "ask_yes_no", lambda *a: True)
    assert not running.hand_over_to_running_instance([], background=False)
    assert stopped


def test_phones_cannot_control_the_pc(server, client):
    r = client.post("/control", headers=AUTH, json={"action": "send", "paths": ["/etc/passwd"]})
    assert r.status_code == 403


# --- Nur unter Windows --------------------------------------------------------

windows_only = pytest.mark.skipif(sys.platform != "win32", reason="braucht Windows")


@windows_only
def test_autostart_toggle(tmp_path, monkeypatch):
    monkeypatch.setattr(winint, "RUN_VALUE", "WLAN-Bruecke-Test")
    assert not winint.is_autostart_enabled()
    winint.set_autostart(True, tmp_path / "wlan_bruecke.py")
    assert winint.is_autostart_enabled()
    winint.set_autostart(False, tmp_path / "wlan_bruecke.py")
    assert not winint.is_autostart_enabled()


@windows_only
def test_hotkey_fires_and_conflicts_are_reported():
    import ctypes

    fired = threading.Event()
    winint.start_hotkey("ctrl+alt+shift+f11", fired.set)
    with pytest.raises(OSError):
        winint.start_hotkey("ctrl+alt+shift+f11", fired.set)
    keys = (0x11, 0x12, 0x10, 0x7A)
    for key in keys:
        ctypes.windll.user32.keybd_event(key, 0, 0, 0)
    for key in reversed(keys):
        ctypes.windll.user32.keybd_event(key, 0, 2, 0)
    assert fired.wait(5)


@windows_only
def test_send_to_shortcut(tmp_path, monkeypatch):
    monkeypatch.setattr(winint, "SEND_TO_NAME", "Test Brücke's.lnk")
    winint.set_send_to(True, tmp_path / "wlan_bruecke.py")
    assert winint.send_to_shortcut().exists()
    winint.set_send_to(False, tmp_path / "wlan_bruecke.py")
    assert not winint.send_to_shortcut().exists()


@windows_only
def test_autostart_follows_a_new_version(tmp_path, monkeypatch):
    monkeypatch.setattr(winint, "RUN_VALUE", "WLAN-Bruecke-Test")
    winint.refresh_autostart(tmp_path / "neu.py")
    assert not winint.is_autostart_enabled()  # nie ungefragt einschalten
    winint.set_autostart(True, tmp_path / "alt.py")
    winint.refresh_autostart(tmp_path / "neu.py")
    assert "neu.py" in winint._autostart_value()
    winint.set_autostart(False, tmp_path / "neu.py")


@windows_only
def test_unfinished_copies_are_not_offered(server):
    path = server.config.outbox_dir / "gross.bin"
    with path.open("wb") as f:
        f.write(b"halb")
        f.flush()
        assert names(server) == {}
    assert set(names(server)) == {"gross.bin"}
    with path.open("rb"):  # nur lesen stört nicht
        assert set(names(server)) == {"gross.bin"}


@windows_only
def test_creation_date_is_set_too(tmp_path):
    path = tmp_path / "a.jpg"
    path.write_bytes(b"x")
    winint.set_file_date(path, TAKEN)
    assert abs(path.stat().st_ctime - TAKEN) < 1 and path.stat().st_mtime == TAKEN


@windows_only
def test_running_instance_is_found_by_port(server):
    assert winint.find_running_instance(free_port()) is None
