# WLAN-Brücke (Windows ↔ Android)

Bidirektionale lokale Datei-, Foto- und Zwischenablage-Brücke im Heim-WLAN – ohne Cloud, ohne Konto und ohne Play-Services-Abhängigkeit.

## Projektstruktur

- `windows/` – Python-Server für Windows mit System-Tray, QR-Pairing, EXIF-Bereinigung, Postausgang-Überwachung (`An-Handy`) und Zwischenablage-Versand.
- `app/` – Native Android-App (Kotlin + Jetpack Compose) mit QR-Scanner, Share-Target, Live-Outbox über WebSocket und optionalem WLAN-Hintergrunddienst.
- `.github/workflows/build-apk.yml` – Automatischer GitHub-Actions-Build für installierbare APKs (inkl. GitHub Releases).

## Windows-Server starten

```powershell
cd windows
pip install -r requirements.txt
python wlan_bruecke.py
```

Einmalige Windows-Firewall-Freigabe (PowerShell als Administrator, nur Profil *Privat*):

```powershell
New-NetFirewallRule -DisplayName "WLAN-Foto-Bruecke" -Direction Inbound -Protocol TCP -LocalPort 8765 -Profile Private -Action Allow
```

## Android-APK über GitHub Actions bauen

1. Projekt auf GitHub in den Branch `main` pushen.
2. Unter **Actions** den Build abwarten (~2–3 Minuten).
3. Fertige `.apk` unter **Releases** (oder als Workflow-Artifact) herunterladen und auf dem Smartphone installieren.
4. Optional für dauerhafte eigene App-Signatur die Repository-Secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` und `KEY_PASSWORD` hinterlegen.
