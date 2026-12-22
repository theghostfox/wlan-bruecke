"""Tests für den Windows-Server. Start: python -m pytest windows

Jeder Test lädt eine Kopie des Servers in einen leeren Ordner, damit weder die
echte config.json noch der echte Ordner "WLAN-Bruecke" berührt werden.
"""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import socket
import threading

os.environ.setdefault("PYSTRAY_BACKEND", "dummy")

from fastapi.testclient import TestClient
from PIL import Image, ImageCms
import pytest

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


# --- Upload -------------------------------------------------------------------

def test_parallel_uploads_with_same_name_lose_nothing(server, client):
    with ThreadPoolExecutor(8) as pool:
        names = list(pool.map(
            lambda i: upload(client, "IMG.bin", bytes([i]) * 3_000_000)["filename"], range(16)
        ))
    assert len(set(names)) == 16
    contents = {p.read_bytes()[0] for p in server.config.inbox_dir.iterdir()}
    assert contents == set(range(16))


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
