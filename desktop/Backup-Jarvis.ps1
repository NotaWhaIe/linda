# Requires PowerShell 7.4+ for byte-preserving native output redirection.
#Requires -Version 7.4
$ErrorActionPreference = 'Stop'
$adb = 'C:\android_dev\platform-tools\adb.exe'
$serial = (Get-Content -Raw -LiteralPath "$PSScriptRoot/redmi.serial").Trim()
if ($serial -cnotmatch '^[A-Za-z0-9_-]+$') { throw 'Invalid Redmi serial' }
$package = 'com.skycatslab.lindaai'
$out = Join-Path "$HOME\Redmi9C-Backup" ((Get-Date -Format 'yyyy-MM-dd-HHmmss') + '-Jarvis')
$apk = (& $adb -s $serial shell "pm path $package" | Select-Object -First 1)
if ($apk -notmatch '^package:(/data/app/[^ ]+/base\.apk)$') { throw 'Linda APK missing' }
$source = $Matches[1]
New-Item -ItemType Directory -Path $out | Out-Null
& $adb -s $serial pull $source "$out\Linda.apk"
if ($LASTEXITCODE -or (Get-FileHash "$out\Linda.apk").Hash -ne ((& $adb -s $serial shell "sha256sum $source") -split ' ')[0]) {
    throw 'APK checksum mismatch'
}
& $adb -s $serial exec-out run-as $package tar -cf - shared_prefs > "$out\preferences.tar"
if ($LASTEXITCODE) { throw 'Preferences unavailable' }
$entries = & tar -tf "$out\preferences.tar"
if ($LASTEXITCODE -or 'shared_prefs/angelika_clock_settings.xml' -notin $entries) { throw 'Invalid preferences' }
& $adb -s $serial exec-out su -c 'cat /data/adb/vr25/acc-data/config.txt' > "$out\acc.txt"
if ($LASTEXITCODE -or !(Select-String '^capacity=' "$out\acc.txt" -Quiet)) { throw 'ACC config unavailable' }
& $adb -s $serial shell 'pm list packages' | Set-Content "$out\packages.txt"
if ($LASTEXITCODE) { throw 'Package list unavailable' }
Get-ChildItem $out -File | ForEach-Object { "$((Get-FileHash $_.FullName).Hash)  $($_.Name)" } | Set-Content "$out\SHA256SUMS.txt"
Write-Output $out
