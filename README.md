# WLAN-Brücke (Windows ↔ Android)

Fotos, Videos, Dateien und Zwischenablage direkt im Heim-WLAN zwischen PC und Handy übertragen. Ohne Cloud, ohne Konto, verschlüsselt.

## Installieren

Beide Dateien liegen unter [Releases](../../releases/latest).

1. **PC:** `WLAN-Bruecke-….exe` an einen festen Ort legen (z. B. `Dokumente`) und starten. Windows warnt beim ersten Mal, weil die Datei nicht kostenpflichtig signiert ist: **Weitere Informationen → Trotzdem ausführen**. Fragt die Firewall, den Zugriff für **private Netzwerke** zulassen.
2. **Handy:** `WLAN-Bruecke-….apk` öffnen und installieren.
3. **Koppeln:** In der App den QR-Code scannen, der am PC erscheint. Später steht er im Fenster unter **Koppeln**.

Für den Autostart im Fenster unter **Einstellungen → Mit Windows starten** einschalten.

**Neue Version:** Die neue `.exe` starten und die Frage nach dem Ersetzen bestätigen. Kopplung und Einstellungen bleiben, der Autostart gilt danach für die neue Datei. PC und Handy am besten zusammen aktualisieren.

## Benutzen

**Das Fenster** öffnet sich mit einem Doppelklick auf die `.exe` oder auf das blaue Symbol neben der Uhr. Schließt man es, läuft das Programm im Hintergrund weiter.

| Richtung | So geht's |
|---|---|
| Handy → PC | In einer beliebigen App **Teilen → WLAN-Brücke**, oder in der App Fotos, Dateien oder einen ganzen Ordner auswählen. Alles landet in `WLAN-Bruecke\Vom-Handy` im Benutzerordner, Texte in der Zwischenablage. |
| PC → Handy | Dateien oder Ordner ins Fenster ziehen, im Explorer **Rechtsklick → (Weitere Optionen anzeigen) → Senden an → Handy**, oder kopieren und **Strg+Alt+H** drücken. |

- Die App speichert Dateien vom PC automatisch: Bilder unter `Pictures/WLAN-Bruecke`, Videos unter `Movies/WLAN-Bruecke`, alles andere und ganze Ordner unter `Download/WLAN-Bruecke`. Das lässt sich im Tab **Vom PC** abschalten.
- Mit **Hintergrund-Empfang** funktioniert das auch bei geschlossener App. Er startet nach einem Handy-Neustart von selbst.
- Übertragungen laufen weiter, wenn man die App schließt, und setzen nach einem Verbindungsabbruch bei der unterbrochenen Datei neu an.
- Fotos behalten ihr Aufnahmedatum als Dateidatum.
- Bekommt der PC eine neue IP-Adresse, findet ihn die App im WLAN selbst wieder.

### Automatische Foto-Sicherung

In der App im Tab **Sicherung** einschalten. Neue Aufnahmen wandern dann im Heim-WLAN von selbst nach `WLAN-Bruecke\Foto-Sicherung\<Handy>\<Jahr-Monat>`.

- Gesichert werden unveränderte Originale **mit** Datum und Ort. Wer das nicht möchte, schaltet am PC unter **Einstellungen → Foto-Sicherung** das Entfernen ein.
- Es entstehen keine Duplikate, auch nicht nach einer Neuinstallation der App.
- Auf dem Handy wird nichts gelöscht. Am PC gelöschte Fotos kommen nicht zurück, außer man verlangt es dort ausdrücklich.
- Es ist eine Kopie auf **einem** PC. Unersetzliches zusätzlich woanders sichern.

## Sicherheit

- Der PC erzeugt beim ersten Start ein eigenes TLS-Zertifikat. Sein Fingerabdruck steht im QR-Code. Die App spricht nur mit genau diesem PC und gibt das Token niemals an ein anderes Gerät weiter, auch nicht in fremden WLANs.
- Wer den QR-Code oder den Kopplungs-Link hat, hat Zugriff. Handy verloren? Unter **Einstellungen → Neues Token erzeugen…** alle Handys trennen.
- Scannt man den QR-Code mit der normalen Kamera, öffnet sich eine Weboberfläche. Der Browser kennt das Zertifikat nicht und warnt deshalb einmalig.
- Metadaten wie EXIF und GPS werden aus empfangenen JPG, PNG, WebP, HEIC, MP4, MOV und 3GP entfernt, **nicht** aus RAW-Fotos (DNG) und anderen Formaten.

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

- `windows/` – Python-Server mit Fenster und Tray-Symbol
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
