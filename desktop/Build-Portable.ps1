param($Cache = "$env:TEMP\RedmiCamBuild", $Adb = 'C:\android_dev\platform-tools')
$ErrorActionPreference = 'Stop'
$env:PYTHONPATH = "$Cache\pack"
$out = "$Cache\dist\webCameraRedmi"
python -m PyInstaller --clean --noconfirm --onedir --name webCameraRedmi --workpath "$Cache\work" --specpath $Cache --distpath "$Cache\dist" --exclude-module pyvirtualcam --exclude-module tkinter --exclude-module scipy --exclude-module matplotlib --exclude-module pandas "$PSScriptRoot\portable.py" *> "$Cache\portable.log"
if ($LASTEXITCODE) {throw 'PyInstaller failed'}
foreach ($f in 'adb.exe','AdbWinApi.dll','AdbWinUsbApi.dll','NOTICE.txt') {
    Copy-Item "$Adb\$f" $out
}
Copy-Item "$Cache\bin\RedmiDirect.dll" $out
Copy-Item "$Cache\softcam\LICENSE" "$out\BaseClasses-LICENSE.txt"
Copy-Item "$PSScriptRoot\redmi.serial" $out
Copy-Item "$PSScriptRoot\Portable.md" $out
Compress-Archive -LiteralPath $out -DestinationPath "$Cache\webCameraRedmi.zip" -Force
