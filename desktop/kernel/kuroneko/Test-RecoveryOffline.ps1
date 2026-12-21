param([Parameter(Mandatory)][string]$Recovery, [string]$FastbootLog)
$ErrorActionPreference='Stop'
$root=(Resolve-Path -LiteralPath $Recovery).Path
# The original ZIP is immutable. The working folder and the v2 export use the revised checker.
$archive="$root.zip"
if (Test-Path -LiteralPath "$root-v2.zip") {
    if ((Get-FileHash -LiteralPath $archive).Hash -ne '382B71C5B253E3E56562C826F19CD28389BA760D6867719143228EB90D4DC10C') { throw 'original archive hash' }
    $archive="$root-v2.zip"
}
if ((Get-FileHash -LiteralPath $archive).Hash -ne '59ABE333C7ACD376500211729A9A4E003A5ACBB5A644E4BCC745EDD9194CCA5D') {throw 'v2 archive hash'}
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip=[IO.Compression.ZipFile]::OpenRead($archive)
try {
    foreach ($entry in $zip.Entries) {
        $s=$entry.Open()
        $sha=[Security.Cryptography.SHA256]::Create()
        try { $h=[BitConverter]::ToString($sha.ComputeHash($s)).Replace('-','') }
        finally { $s.Dispose(); $sha.Dispose() }
        if ($h -ne (Get-FileHash -LiteralPath (Join-Path $root $entry.Name)).Hash) {throw $entry.Name}
    }
    if ($zip.Entries.Count -ne 12) { throw 'archive entries' }
} finally { $zip.Dispose() }
$checker=Join-Path $root 'Check-Recovery.ps1'
& $checker
$code=[IO.File]::ReadAllText($checker)
$code=$code.Substring($code.IndexOf('$devices =')).Replace('& $fastboot','Invoke-FakeLoader')
if ($code.Replace('2>&1','').Contains('&')) {throw 'unexpected command'}
$simulate=[scriptblock]::Create($code)
$serial=(Get-Content -Raw -LiteralPath "$PSScriptRoot/../../redmi.serial").Trim()
if ($serial -cnotmatch '^[A-Za-z0-9_-]+$') { throw 'Invalid Redmi serial' }
function Invoke-FakeLoader {
    $global:LASTEXITCODE=0
    if ($args[0] -eq 'devices') {
        if ($fault -eq 'missing') {return}
        if ($fault -eq 'other') {return 'wrong fastboot'}
        if ($fault -eq 'two') {'wrong fastboot'}
        if ($fault -eq 'replay') {return $recorded['devices']}
        return "$serial fastboot"
    }
    if ($args[0] -ne '-s' -or $args[1] -ne $serial -or $args[2] -ne 'getvar') {throw 'unknown command'}
    $key=$args[3]
    if ($fault -eq 'replay') {return $recorded[$key]}
    $val=@{product='angelican'; unlocked='yes'; 'partition-size:boot'=$testSize}[$key]
    if ($fault -eq $key) {$val='wrong'}
    if ($fault -eq 'error') {$global:LASTEXITCODE=1}
    if ($fault -eq 'ambiguous') {"(bootloader) $($key): wrong"}
    if ($key -eq 'partition-size:boot') {
        if ($fault -eq 'duplicate') {"$($key): 4000000"}
        if ($fault -eq 'mixed') {"$($key): 4000000 invalid"}
        if ($fault -eq 'empty') {return}
        if ($fault -eq 'split') {"$($key):"; '4000000'; return}
    }
    "(bootloader) $($key): $val"
}
function Test-LindaResponse([string]$fault,[string]$testSize,[bool]$expected) {
    $pass=$true
    try { & $simulate | Out-Null } catch { if ($expected) {throw}; $pass=$false }
    if ($pass -ne $expected) {throw "unexpected verdict $fault [$testSize]"}
}
$valid=@('4000000','04000000','0x04000000','0x4000000','0X0004000000','67108864')
$invalid=@('0','400000','4000001','3ffffff','0x3FFFFFF','0x4000001','0x67108864','67108863','67108865','-4000000','+4000000','4000000h','4000000 extra','0x','')
$faults=@('missing','other','two','product','unlocked','partition-size:boot','error','ambiguous','duplicate','mixed','empty','split')
foreach ($token in $valid) {Test-LindaResponse 'size' $token $true}
foreach ($token in $invalid) {Test-LindaResponse 'size' $token $false}
foreach ($case in $faults) {Test-LindaResponse $case '4000000' $false}
"Archive and $($valid.Count+$invalid.Count+$faults.Count) offline bootloader cases passed."
if ($FastbootLog) {
    # Replay only the timestamped device responses as data, never as commands.
    $recorded=@{}
    foreach ($line in Get-Content -LiteralPath $FastbootLog) {
        if ($line -match '^\d{4}-\d\d-\d\dT\S+ fastboot devices (.+)$') {
            $recorded['devices']+=@($Matches[1])
        } elseif ($line -match '^\d{4}-\d\d-\d\dT\S+ ((product|unlocked|partition-size:boot):.*)$') {
            $recorded[$Matches[2]]+=@($Matches[1])
        }
    }
    Test-LindaResponse 'replay' '' $true
    'Recorded device identity, product, lock state and boot size passed.'
}
