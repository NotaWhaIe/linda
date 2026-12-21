$ErrorActionPreference = 'Stop'
$file = Join-Path $PSScriptRoot 'desk_link.py'
Start-Process -FilePath (Get-Command pythonw.exe).Source -WindowStyle Hidden -ArgumentList "-B `"$file`""
