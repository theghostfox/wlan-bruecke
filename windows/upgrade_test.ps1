# Spielt das Update eines Nutzers durch: v2.0.7 läuft noch, dann startet die neue .exe.
param([Parameter(Mandatory)][string]$Exe, [Parameter(Mandatory)][string]$Version)
$ErrorActionPreference = "Stop"
$data = "$env:LOCALAPPDATA\WLAN-Bruecke"
$run = "HKCU:\Software\Microsoft\Windows\CurrentVersion\Run"
$old = "$env:TEMP\WLAN-Bruecke-v2.0.7.exe"

Add-Type -Namespace Native -Name Window -MemberDefinition @"
[DllImport("user32.dll", CharSet = CharSet.Unicode)]
public static extern IntPtr FindWindow(string cls, string title);
[DllImport("user32.dll")]
public static extern bool PostMessage(IntPtr window, uint message, IntPtr w, IntPtr l);
"@

function Get-RunningVersion {
    try {
        $token = (Get-Content "$data\config.json" -Raw | ConvertFrom-Json).token
        return (Invoke-RestMethod "https://127.0.0.1:8765/ping" -SkipCertificateCheck `
            -Headers @{ "X-Auth-Token" = $token }).version
    } catch { return "" }
}

function Wait-Until([scriptblock]$Condition, [string]$What) {
    foreach ($i in 1..60) {
        if (& $Condition) { Write-Host "OK      $What"; return }
        Start-Sleep 1
    }
    Get-Content "$data\wlan_bruecke.log" -ErrorAction SilentlyContinue | Write-Host
    throw "Fehlgeschlagen: $What"
}

Invoke-WebRequest "https://github.com/theghostfox/wlan-bruecke/releases/download/v2.0.7/WLAN-Bruecke-v2.0.7.exe" -OutFile $old
Start-Process $old
Wait-Until { (Get-RunningVersion) -eq "2.0" } "v2.0.7 läuft"
$token = (Get-Content "$data\config.json" -Raw | ConvertFrom-Json).token
$certificate = Get-Content "$data\server-cert.pem" -Raw
Set-ItemProperty $run "WLAN-Bruecke" "`"$old`""

Start-Process $Exe
$script:dialog = [IntPtr]::Zero
Wait-Until {
    $script:dialog = [Native.Window]::FindWindow("#32770", "WLAN-Brücke")
    $script:dialog -ne [IntPtr]::Zero
} "Frage nach dem Ersetzen erscheint"
$WM_COMMAND = 0x0111; $IDYES = 6
[Native.Window]::PostMessage($script:dialog, $WM_COMMAND, [IntPtr]$IDYES, [IntPtr]::Zero) | Out-Null

Wait-Until { (Get-RunningVersion) -eq $Version } "neue Version hat übernommen"
Wait-Until { -not (Get-Process "WLAN-Bruecke-v2.0.7" -ErrorAction SilentlyContinue) } "alte Version ist beendet"
Wait-Until { (Get-ItemPropertyValue $run "WLAN-Bruecke") -like "*$(Split-Path $Exe -Leaf)*--hintergrund" } "Autostart zeigt auf die neue Datei"
if ((Get-Content "$data\config.json" -Raw | ConvertFrom-Json).token -ne $token) { throw "Token geändert" }
if ((Get-Content "$data\server-cert.pem" -Raw) -ne $certificate) { throw "Zertifikat geändert" }
Write-Host "OK      Kopplung bleibt gültig"

Get-Process "WLAN-Bruecke*" | Stop-Process -Force
Start-Sleep 2
Remove-ItemProperty $run "WLAN-Bruecke"
Remove-Item $data, "$env:USERPROFILE\WLAN-Bruecke" -Recurse -Force
