# Startet die fertige .exe wie ein Nutzer und prüft, ob der Server antwortet.
param([Parameter(Mandatory)][string]$Exe)
$ErrorActionPreference = "Stop"
$data = "$env:LOCALAPPDATA\WLAN-Bruecke"

$process = Start-Process $Exe -PassThru
$ok = $false
foreach ($i in 1..40) {
    Start-Sleep 1
    if ($process.HasExited) { break }
    try {
        $token = (Get-Content "$data\config.json" -Raw | ConvertFrom-Json).token
        $ping = Invoke-RestMethod "https://127.0.0.1:8765/ping" -SkipCertificateCheck `
            -Headers @{ "X-Auth-Token" = $token }
        $ok = $ping.status -eq "ok"
        if ($ok) { break }
    } catch { }
}

Start-Sleep 5
Add-Type -AssemblyName System.Windows.Forms, System.Drawing
$area = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds
$image = New-Object System.Drawing.Bitmap $area.Width, $area.Height
[System.Drawing.Graphics]::FromImage($image).CopyFromScreen(0, 0, 0, 0, $image.Size)
$image.Save("$PWD\smoke-test.png")

$log = Get-Content "$data\wlan_bruecke.log" -Raw -ErrorAction SilentlyContinue
Write-Host $log
$windows = Get-Process WLAN-Bruecke -ErrorAction SilentlyContinue |
    Where-Object MainWindowTitle | Select-Object -ExpandProperty MainWindowTitle
Write-Host "Fenster: $windows"
Get-Process WLAN-Bruecke -ErrorAction SilentlyContinue | Stop-Process -Force

if (-not $ok) { throw "Server antwortet nicht. Log: $log" }
if ($log -match "\[(ERROR|WARNING)\]") { throw "Fehler im Log: $log" }
if ("$windows" -notmatch "koppeln") { throw "QR-Fenster fehlt beim ersten Start" }
Write-Host "Starttest bestanden"
