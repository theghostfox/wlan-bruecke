"""Eigenes TLS-Zertifikat des PCs.

Das Zertifikat ist selbst signiert. Vertrauen entsteht durch den Fingerabdruck im
QR-Code: Die App akzeptiert ausschließlich genau dieses Zertifikat.
"""

from __future__ import annotations

import base64
from datetime import datetime, timedelta, timezone
import os
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID


class TlsIdentity:
    def __init__(self, folder: Path) -> None:
        self.cert_path = folder / "server-cert.pem"
        self.key_path = folder / "server-key.pem"
        if not (self.cert_path.exists() and self.key_path.exists()):
            self._create()
        cert = x509.load_pem_x509_certificate(self.cert_path.read_bytes())
        digest = cert.fingerprint(hashes.SHA256())
        self.fingerprint = base64.urlsafe_b64encode(digest).decode().rstrip("=")
        self.host_label = f"wlan-bruecke-{digest[:6].hex()}"

    def _create(self) -> None:
        key = ec.generate_private_key(ec.SECP256R1())
        name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "WLAN-Bruecke")])
        now = datetime.now(timezone.utc)
        cert = (
            x509.CertificateBuilder()
            .subject_name(name)
            .issuer_name(name)
            .public_key(key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now - timedelta(days=1))
            .not_valid_after(now + timedelta(days=365 * 20))
            .add_extension(
                x509.SubjectAlternativeName([x509.DNSName("wlan-bruecke.local")]),
                critical=False,
            )
            .sign(key, hashes.SHA256())
        )
        fd = os.open(self.key_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "wb") as f:
            f.write(
                key.private_bytes(
                    serialization.Encoding.PEM,
                    serialization.PrivateFormat.PKCS8,
                    serialization.NoEncryption(),
                )
            )
        self.cert_path.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
