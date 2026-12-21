param($Cache = "$env:TEMP\RedmiCamBuild", [switch]$DirectShow)
$ErrorActionPreference = 'Stop'
$vc = & "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe" -prerelease -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
if (!$vc) { throw 'MSVC x64 required' }
$vc = (Get-ChildItem "$vc\VC\Tools\MSVC" -Directory | Sort-Object Name -Descending | Select-Object -First 1).FullName
New-Item $Cache -ItemType Directory -Force | Out-Null
foreach ($n in 'microsoft.windows.sdk.cpp','microsoft.windows.sdk.cpp.x64','microsoft.windows.implementationlibrary') {
    $wil = $n.EndsWith('library')
    $v = if ($wil) {'1.0.260126.7'} else {'10.0.26100.8249'}
    $path = if ($wil) {"$Cache\wil"} else {"$Cache\$n"}
    if (!(Test-Path $path)) {
        Invoke-WebRequest "https://api.nuget.org/v3-flatcontainer/$n/$v/$n.$v.nupkg" -OutFile "$path.zip"
        [IO.Compression.ZipFile]::ExtractToDirectory("$path.zip",$path)
    }
}
$inc = "$Cache\microsoft.windows.sdk.cpp\c\Include\10.0.26100.0"
$lib = "$Cache\microsoft.windows.sdk.cpp.x64\c"
$env:INCLUDE = "$vc\include;$inc\cppwinrt;$inc\ucrt;$inc\um;$inc\shared;$inc\winrt;$Cache\wil\include"
$env:LIB = "$vc\lib\x64;$lib\um\x64;$lib\ucrt\x64"
$cl = "$vc\bin\Hostx64\x64\cl.exe"
$options = '/nologo','/std:c++20','/EHsc','/utf-8','/O2','/MT','/DUNICODE','/D_UNICODE','/DNOMINMAX','/D_WIN32_WINNT=0x0A00','/DWINVER=0x0A00','/guard:cf'
$out = "$Cache\bin"
New-Item $out -ItemType Directory -Force | Out-Null
Push-Location $out
try {
    if ($DirectShow) {
        $rev = '9f249cf8620a52f4f43a18fb91c8120aeeee5b3b'
        if (!(Test-Path "$Cache\softcam")) {
            git clone https://github.com/tshino/softcam.git "$Cache\softcam"
            git -C "$Cache\softcam" checkout --detach $rev
        }
        if ((git -C "$Cache\softcam" rev-parse HEAD) -ne $rev) { throw 'Unexpected BaseClasses version' }
        $base = "$Cache\softcam\src\baseclasses"
        $sources = (Get-ChildItem $base -Filter *.cpp).FullName
        & $cl @options /UNOMINMAX /Zc:strictStrings- /permissive /DNDEBUG /DWIN32 /MP4 /LD "/I$base" @sources "$PSScriptRoot\dshow\Redmi.cpp" /Fe:RedmiDirect.dll /link "/DEF:$PSScriptRoot\dshow\Redmi.def" winmm.lib strmiids.lib ole32.lib oleaut32.lib advapi32.lib user32.lib gdi32.lib uuid.lib
        if ($LASTEXITCODE) {throw 'DirectShow build failed'}
        return
    }
    $sources = (Get-ChildItem $PSScriptRoot -Filter *.cpp | Where-Object Name -ne 'Host.cpp').FullName
    & $cl @options /MP4 /LD @sources /Fe:RedmiSource.dll /link "/DEF:$PSScriptRoot\VCamSampleSource.def" windowsapp.lib advapi32.lib ole32.lib mfplat.lib mfuuid.lib mf.lib propsys.lib shlwapi.lib user32.lib
    if ($LASTEXITCODE) {throw 'RedmiSource build failed'}
    & $cl @options "$PSScriptRoot\Host.cpp" /Fe:RedmiHost.exe /link windowsapp.lib ole32.lib mfplat.lib mfuuid.lib
    if ($LASTEXITCODE) {throw 'RedmiHost build failed'}
} finally { Pop-Location }
