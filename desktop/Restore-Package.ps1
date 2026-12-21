param([Parameter(Mandatory)][string]$Package)
$ErrorActionPreference = 'Stop'
$backup = "$HOME\Redmi9C-Backup\2026-12-16-Jarvis"
if ($Package -notmatch '^[a-zA-Z0-9._]+$' -or $Package -cnotin (Get-Content "$backup\packages.txt")) {
    throw 'Package not in the cleanup inventory'
}
$adb = 'C:\android_dev\platform-tools\adb.exe'
$serial = (Get-Content -Raw -LiteralPath "$PSScriptRoot/redmi.serial").Trim()
if ($serial -cnotmatch '^[A-Za-z0-9_-]+$') { throw 'Invalid Redmi serial' }
$file = Join-Path $backup "$Package.apk"
if (Test-Path -LiteralPath $file) {
    $hash = (Get-FileHash $file).Hash
    if ("$hash  $Package.apk" -notin (Get-Content "$backup\apks.sha256")) { throw 'APK checksum mismatch' }
    & $adb -s $serial push $file /data/local/tmp/jarvis-restore.apk
    if ($LASTEXITCODE) { throw 'Upload failed' }
    & $adb -s $serial shell "su -c 'pm install -r /data/local/tmp/jarvis-restore.apk'"
} else {
    & $adb -s $serial shell "cmd package install-existing --user 0 $Package"
}
if ((& $adb -s $serial shell "pm path $Package") -notmatch '^package:') { throw 'Restore failed' }
