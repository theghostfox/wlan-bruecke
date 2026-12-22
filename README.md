# WLAN-Brücke (Windows ↔ Android)

Fotos, Videos, Dateien und Zwischenablage direkt im Heim-WLAN zwischen PC und Handy übertragen. Ohne Cloud, ohne Konto, verschlüsselt.

## Installieren

Beide Dateien liegen unter [Releases](../../releases/latest).

1. **PC:** `WLAN-Bruecke-….exe` an einen festen Ort legen (z. B. `Dokumente`) und starten. Windows warnt beim ersten Mal, weil die Datei nicht kostenpflichtig signiert ist: **Weitere Informationen → Trotzdem ausführen**. Fragt die Firewall, den Zugriff für **private Netzwerke** zulassen.
2. **Handy:** `WLAN-Bruecke-….apk` öffnen und installieren.
3. **Koppeln:** In der App den QR-Code scannen, der am PC erscheint. Später öffnet ihn ein Doppelklick auf das blaue Symbol neben der Uhr.

Für den Autostart im Menü des Symbols **Mit Windows starten** anhaken.

## Benutzen

| Richtung | So geht's |
|---|---|
| Handy → PC | In einer beliebigen App **Teilen → WLAN-Brücke**, oder in der App auswählen. Dateien landen in `WLAN-Bruecke\Vom-Handy` im Benutzerordner, Texte in der Zwischenablage. |
| PC → Handy | Dateien in `WLAN-Bruecke\An-Handy` legen, oder Text, Bild oder Dateien kopieren und **Strg+Alt+H** drücken. |

- Uploads laufen weiter, wenn man die App schließt, und setzen nach einem Verbindungsabbruch bei der unterbrochenen Datei neu an.
- Für Benachrichtigungen über neue PC-Dateien in der App den **Hintergrund-Empfang** einschalten. Er startet nach einem Handy-Neustart von selbst.
- Bekommt der PC eine neue IP-Adresse, findet ihn die App im WLAN selbst wieder.

## Sicherheit

- Der PC erzeugt beim ersten Start ein eigenes TLS-Zertifikat. Sein Fingerabdruck steht im QR-Code. Die App spricht nur mit genau diesem PC und gibt das Token niemals an ein anderes Gerät weiter, auch nicht in fremden WLANs.
- Wer den QR-Code oder den Kopplungs-Link hat, hat Zugriff. Handy verloren? Im Menü **Neues Token erzeugen…** wählen.
- Scannt man den QR-Code mit der normalen Kamera, öffnet sich eine Weboberfläche. Der Browser kennt das Zertifikat nicht und warnt deshalb einmalig.
- Metadaten wie EXIF und GPS werden aus JPG, PNG, WebP, HEIC, MP4, MOV und 3GP entfernt, **nicht** aus RAW-Fotos (DNG) und anderen Formaten.

## Wenn es nicht klappt

- **App findet den PC nicht:** Das WLAN ist in Windows oft als *Öffentlich* eingestuft. Umstellen unter **Einstellungen → Netzwerk und Internet → WLAN → Eigenschaften → Privates Netzwerk**. Notfalls die Firewall von Hand öffnen (PowerShell als Administrator):

  ```powershell
  New-NetFirewallRule -DisplayName "WLAN-Bruecke" -Direction Inbound -Protocol TCP -LocalPort 8765 -Profile Private -Action Allow
  ```

  ```powershell
  New-NetFirewallRule -DisplayName "WLAN-Bruecke Suche" -Direction Inbound -Protocol UDP -LocalPort 5353 -Profile Private -Action Allow
  ```

- **Gastnetz oder „Client-Isolation“ im Router** verhindert jede Verbindung zwischen Geräten.
- **Einstellungen und Log** liegen in `%LOCALAPPDATA%\WLAN-Bruecke` (`config.json`, `wlan_bruecke.log`). `config.json` nur bei beendetem Programm ändern; Pfade brauchen doppelte Backslashes: `"D:\\Austausch"`. Mit `"hotkey"` lässt sich das Tastenkürzel ändern (`""` schaltet es ab).

## Entwicklung

- `windows/` – Python-Server mit Tray-Symbol
- `app/` – Android-App (Kotlin, Jetpack Compose)
- `.github/workflows/build-apk.yml` – testet und baut APK und `.exe`; ein Push auf `main` veröffentlicht ein Release

Server aus dem Quelltext starten (Einstellungen liegen dann in `windows/`):

```powershell
pip install -r windows/requirements.txt
```

```powershell
python windows/wlan_bruecke.py
```

Tests:

```powershell
pip install pytest httpx
```

```powershell
python -m pytest windows
```

```powershell
gradle testReleaseUnitTest
```

Die App-Signatur kommt aus den Repository-Secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` und `KEY_PASSWORD`. Ohne sie wird mit einem Wegwerf-Schlüssel signiert, und Updates lassen sich dann nicht über die alte App installieren.
