# Run only after USB enrollment, successful probe and recovery of ordinary USB.
[CmdletBinding(SupportsShouldProcess)]
param([switch]$Install,[switch]$Remove)
$ErrorActionPreference = 'Stop'
if ($Install -and $Remove) { throw 'Choose one action' }
$base = Join-Path $env:LOCALAPPDATA 'LindaWifi'
$link = Join-Path ([Environment]::GetFolderPath('Startup')) 'Linda WiFi ADB.lnk'
$script = Join-Path $PSScriptRoot 'wifi_link.py'
$python = (Get-Command pyw.exe).Source
$arguments = "-3.12 -B `"$script`" run"
if (Test-Path -LiteralPath $link) {
    $old = (New-Object -ComObject WScript.Shell).CreateShortcut($link)
    if ($old.TargetPath -ne $python -or $old.Arguments -ne $arguments) { throw 'Existing shortcut belongs to another configuration' }
}
if ($Remove) {
    if ($PSCmdlet.ShouldProcess($link,'Stop Windows client and remove login shortcut')) {
        if (Test-Path -LiteralPath $base) { New-Item -ItemType File -Path "$base/stop" -Force | Out-Null }
        if (Test-Path -LiteralPath $link) { Remove-Item -LiteralPath $link }
    }
    return
}
if ($WhatIfPreference) { Write-Output "Client: $script, startup: $link";return }
foreach ($name in 'client.pem','server.der') {
    if (!(Test-Path -LiteralPath "$base/$name" -PathType Leaf)) { throw 'USB pairing is incomplete' }
}
if ($Install -and $PSCmdlet.ShouldProcess($link,'Create current user login shortcut')) {
    $item = (New-Object -ComObject WScript.Shell).CreateShortcut($link)
    $item.TargetPath = $python
    $item.Arguments = $arguments
    $item.WorkingDirectory = $PSScriptRoot
    $item.Save()
}
if ($PSCmdlet.ShouldProcess($script,'Start Wi-Fi companion')) {
    if (Test-Path -LiteralPath "$base/stop") { Remove-Item -LiteralPath "$base/stop" }
    Start-Process -FilePath $python -ArgumentList $arguments -WindowStyle Hidden -WorkingDirectory $PSScriptRoot
}
