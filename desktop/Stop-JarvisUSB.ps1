$state = Join-Path $env:LOCALAPPDATA 'JarvisUSB'
New-Item -ItemType Directory -Force -Path $state | Out-Null
New-Item -ItemType File -Force -Path (Join-Path $state 'stop') | Out-Null
