# Startet die fertige .exe wie ein Nutzer und prüft die wichtigsten Wege.
param([Parameter(Mandatory)][string]$Exe)
$ErrorActionPreference = "Stop"
$data = "$env:LOCALAPPDATA\WLAN-Bruecke"
$outbox = "$env:USERPROFILE\WLAN-Bruecke\An-Handy"
$failures = @()

function Check([string]$What, [bool]$Ok) {
    Write-Host ("{0}  {1}" -f $(if ($Ok) { "OK    " } else { "FEHLER" }), $What)
    if (-not $Ok) { $script:failures += $What }
}

function Wait-Until([scriptblock]$Condition, [int]$Seconds = 40) {
    foreach ($i in 1..$Seconds) {
        try { if (& $Condition) { return $true } } catch { }
        Start-Sleep 1
    }
    return $false
}

function Get-Titles {
    @(Get-Process WLAN-Bruecke -ErrorAction SilentlyContinue |
        Where-Object MainWindowTitle | Select-Object -ExpandProperty MainWindowTitle)
}

function Save-Screenshot([string]$Name) {
    Add-Type -AssemblyName System.Windows.Forms, System.Drawing
    $area = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds
    $image = New-Object System.Drawing.Bitmap $area.Width, $area.Height
    [System.Drawing.Graphics]::FromImage($image).CopyFromScreen(0, 0, 0, 0, $image.Size)
    $image.Save("$PWD\$Name")
}

# 1. Autostart: läuft, zeigt aber kein Fenster (config.json macht es zum zweiten Start)
New-Item $data -ItemType Directory -Force | Out-Null
'{"token": "smoke-test"}' | Set-Content "$data\config.json"
Start-Process $Exe "--hintergrund"
Check "Server antwortet" (Wait-Until {
    (Invoke-RestMethod "https://127.0.0.1:8765/ping" -SkipCertificateCheck `
        -Headers @{ "X-Auth-Token" = "smoke-test" }).status -eq "ok" })
Start-Sleep 5
Check "Autostart öffnet kein Fenster" ((Get-Titles).Count -eq 0)

# 2. Zweiter Start: holt das Fenster der laufenden Instanz und endet selbst
$second = Start-Process $Exe -PassThru
Check "Zweiter Start endet" ($second.WaitForExit(30000))
Check "Fenster ist offen" (Wait-Until { (Get-Titles) -contains "WLAN-Brücke" } 10)
Start-Sleep 2
Save-Screenshot "smoke-test.png"

# 3. "Senden an" mit Datei und Ordner, über die echte Verknüpfung
$shortcut = Get-ChildItem "$env:APPDATA\Microsoft\Windows\SendTo\Handy*.lnk"
Check "Eintrag in 'Senden an'" ($null -ne $shortcut)
$source = New-Item "$env:TEMP\Mein Ordner ä\Unter" -ItemType Directory -Force
"x" | Set-Content "$source\Bild 1.txt"
$link = (New-Object -ComObject WScript.Shell).CreateShortcut($shortcut.FullName)
Start-Process $link.TargetPath ($link.Arguments + " `"$($source.Parent.FullName)`"")
Check "Ordner liegt im Postausgang" (Wait-Until { Test-Path "$outbox\Mein Ordner ä\Unter\Bild 1.txt" })

# 4. Nichts Auffälliges im Protokoll
$log = Get-Content "$data\wlan_bruecke.log" -Raw
Write-Host $log
Check "Keine Warnungen im Protokoll" ($log -notmatch "\[(ERROR|WARNING)\]")

Get-Process WLAN-Bruecke -ErrorAction SilentlyContinue | Stop-Process -Force
if ($failures) { throw "Fehlgeschlagen: $($failures -join ', ')" }
Write-Host "Starttest bestanden"
