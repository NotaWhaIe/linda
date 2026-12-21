param([switch]$Restore)
$ErrorActionPreference = 'Stop'
$serial = (Get-Content -Raw -LiteralPath "$PSScriptRoot/redmi.serial").Trim()
if ($serial -cnotmatch '^[A-Za-z0-9_-]+$') { throw 'Invalid Redmi serial' }
$adb = 'C:\android_dev\platform-tools\adb.exe'
$fastboot = 'C:\android_dev\platform-tools\fastboot.exe'
if (!(Test-Path $fastboot)) { throw 'Fastboot missing' }
function Test-RedmiFastboot {
    return [bool]((& $fastboot devices) -match "^$serial\s+fastboot")
}
if (!(Test-RedmiFastboot)) {
    $model = & $adb -s $serial shell getprop ro.product.device
    if ($LASTEXITCODE -ne 0 -or $model -ne 'angelican') { throw 'Expected Redmi angelican' }
    & $adb -s $serial reboot bootloader
    if ($LASTEXITCODE -ne 0) { throw 'Failed to enter bootloader' }
    $deadline = (Get-Date).AddSeconds(60)
    while (!(Test-RedmiFastboot)) {
        if ((Get-Date) -gt $deadline) { throw 'Redmi not detected. Check Fastboot driver. Hold Power to restart.' }
        Start-Sleep -Seconds 1
    }
}
try {
    $value = if ($Restore) { '1' } else { '0' }
    & $fastboot -s $serial oem off-mode-charge $value
    if ($LASTEXITCODE -ne 0) { throw 'Bootloader rejected off-mode-charge' }
    Write-Output 'Command accepted. Cold boot with USB still needs a physical test.'
} finally {
    if (Test-RedmiFastboot) {
        & $fastboot -s $serial reboot
        if ($LASTEXITCODE -ne 0) { throw 'Reboot failed' }
    }
}
