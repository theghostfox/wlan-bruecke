"""Macht den PC im WLAN auffindbar (mDNS), auch nach einem IP-Wechsel."""

from __future__ import annotations

import logging
import socket
import threading
from typing import Callable

from zeroconf import IPVersion, ServiceInfo, Zeroconf

SERVICE_TYPE = "_wlanbruecke._tcp.local."
CHECK_INTERVAL_SECONDS = 20

logger = logging.getLogger("wlan_bruecke")


def service_name(fingerprint: str) -> str:
    """Die App sucht nach genau diesem Namen, abgeleitet aus dem Zertifikat."""
    return f"WLAN-Bruecke-{fingerprint[:12]}"


class Announcer:
    def __init__(
        self,
        fingerprint: str,
        host_label: str,
        port: int,
        current_ip: Callable[[], str],
        on_ip_changed: Callable[[], None],
    ) -> None:
        self._name = service_name(fingerprint)
        self._host = f"{host_label}.local."
        self._port = port
        self._current_ip = current_ip
        self._on_ip_changed = on_ip_changed
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._run, daemon=True)

    def start(self) -> None:
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        self._thread.join(5)

    def _run(self) -> None:
        zc: Zeroconf | None = None
        announced_ip = ""
        while True:
            ip = self._current_ip()
            if ip != announced_ip:
                if zc:
                    zc.close()
                    zc = None
                try:
                    zc = self._announce(ip)
                    if announced_ip:
                        logger.info("Neue IP-Adresse: %s", ip)
                        self._on_ip_changed()
                    announced_ip = ip
                except Exception as exc:
                    logger.warning("Ankündigung im WLAN fehlgeschlagen: %s", exc)
            if self._stop.wait(CHECK_INTERVAL_SECONDS):
                break
        if zc:
            zc.close()

    def _announce(self, ip: str) -> Zeroconf:
        zc = Zeroconf(ip_version=IPVersion.V4Only)
        try:
            zc.register_service(
                ServiceInfo(
                    SERVICE_TYPE,
                    f"{self._name}.{SERVICE_TYPE}",
                    addresses=[socket.inet_aton(ip)],
                    port=self._port,
                    server=self._host,
                )
            )
        except Exception:
            zc.close()
            raise
        return zc
