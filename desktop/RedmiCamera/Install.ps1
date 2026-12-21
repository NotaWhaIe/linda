#Requires -RunAsAdministrator
param([string]$Bin = "$env:TEMP\RedmiCamBuild\bin", [switch]$Uninstall)
$ErrorActionPreference = 'Stop'
if (![Environment]::Is64BitProcess) { throw 'Use x64 PowerShell' }
$target = "$env:ProgramFiles\LindaRedmi"
$clsid = 'HKLM:\SOFTWARE\Classes\CLSID\{356BC143-0D39-4508-B6D8-780DF093B583}'
$key = "$clsid\InprocServer32"
if ((Test-Path $key) -and (Get-Item $key).GetValue('') -ne "$target\RedmiSource.dll") {
    throw 'Another COM class already owns this ID'
}
if ($Uninstall) {
    if (Test-Path $key) { Remove-Item -LiteralPath $key; Remove-Item -LiteralPath $clsid }
    foreach ($file in 'RedmiHost.exe','RedmiSource.dll','LICENSE') {
        if (Test-Path "$target\$file") { Remove-Item -LiteralPath "$target\$file" }
    }
    return
}
New-Item $target -ItemType Directory -Force | Out-Null
if ((Get-Item $target).Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Unexpected target' }
foreach ($file in 'RedmiHost.exe','RedmiSource.dll') {
    Copy-Item -LiteralPath "$Bin\$file" -Destination $target -Force
}
Copy-Item -LiteralPath "$PSScriptRoot\LICENSE" -Destination $target -Force
New-Item $key -Force | Out-Null
Set-Item -LiteralPath $key -Value "$target\RedmiSource.dll"
New-ItemProperty $key -Name ThreadingModel -Value Both -Force | Out-Null
