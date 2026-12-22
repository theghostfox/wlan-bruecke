# WLAN-Brücke (Windows ↔ Android)

Bidirektionale lokale Datei-, Foto- und Zwischenablage-Brücke im Heim-WLAN – ohne Cloud, ohne Konto und ohne Play-Services-Abhängigkeit.

## Projektstruktur

- `windows/` – Python-Server für Windows mit System-Tray, QR-Pairing, EXIF-Bereinigung, Postausgang-Überwachung (`An-Handy`) und Zwischenablage-Versand.
- `app/` – Native Android-App (Kotlin + Jetpack Compose) mit QR-Scanner, Share-Target, Live-Outbox über WebSocket und optionalem WLAN-Hintergrunddienst.
- `.github/workflows/build-apk.yml` – Automatischer GitHub-Actions-Build für installierbare APKs (inkl. GitHub Releases).
- `.github/workflows/test-server.yml` – Tests des Servers unter Windows.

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

Funktioniert die Verbindung trotzdem nicht, ist das WLAN in Windows meist als *Öffentlich* eingestuft. Umstellen unter **Einstellungen → Netzwerk und Internet → WLAN → Eigenschaften → Privates Netzwerk**.

### Handy koppeln

Doppelklick auf das blaue Symbol im System-Tray öffnet den QR-Code. In der App scannen, fertig. Damit die Kopplung dauerhaft hält, dem PC im Router eine feste IP-Adresse geben.

### Autostart ohne Konsolenfenster

`Win + R` → `shell:startup` → dort eine Verknüpfung anlegen (Pfade anpassen):

```
pythonw.exe "C:\Pfad\zu\wlan-bruecke\windows\wlan_bruecke.py"
```

### Gut zu wissen

- Empfangene Dateien liegen in `WLAN-Bruecke\Vom-Handy` im Benutzerordner. Dateien in `WLAN-Bruecke\An-Handy` erscheinen auf dem Handy.
- EXIF- und GPS-Daten werden nur aus JPG, PNG und WebP entfernt, **nicht** aus HEIC, RAW oder Videos.
- `config.json` nur bei beendetem Programm bearbeiten. Pfade brauchen doppelte Backslashes: `"D:\\Austausch"`.
- Die Übertragung läuft unverschlüsselt über HTTP. Nur im eigenen, vertrauenswürdigen WLAN verwenden.

### Tests

```powershell
pip install pytest httpx
python -m pytest windows
```

## Android-APK über GitHub Actions bauen

1. Projekt auf GitHub in den Branch `main` pushen.
2. Unter **Actions** den Build abwarten (~2–3 Minuten).
3. Fertige `.apk` unter **Releases** (oder als Workflow-Artifact) herunterladen und auf dem Smartphone installieren.
4. Optional für dauerhafte eigene App-Signatur die Repository-Secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` und `KEY_PASSWORD` hinterlegen.
