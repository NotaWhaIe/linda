# Separate user-scoped key. Never reuse an ADB identity or approve debugging.
[CmdletBinding(DefaultParameterSetName='Sign')]
param(
    [Parameter(Mandatory,ParameterSetName='Sign')][ValidatePattern('\ALindaUSB1\.(stock|usb)\.[A-Za-z0-9_-]{32}\.[A-Za-z0-9_-]{32}\z')][string]$Challenge,
    [Parameter(Mandatory,ParameterSetName='Pair')][switch]$CreateKey
)
$ErrorActionPreference = 'Stop'
$name = 'Linda.Jarvis.USB.v1'
$pub = Join-Path $env:LOCALAPPDATA 'JarvisUSB\jarvis-usb.pub'
if ($CreateKey) {
    if ([Security.Cryptography.CngKey]::Exists($name) -or (Test-Path -LiteralPath $pub)) { throw 'Existing key or pin' }
    $options = [Security.Cryptography.CngKeyCreationParameters]::new()
    $options.KeyUsage = [Security.Cryptography.CngKeyUsages]::Signing
    $options.Parameters.Add([Security.Cryptography.CngProperty]::new('Length',[BitConverter]::GetBytes(2048),0))
    $key = [Security.Cryptography.CngKey]::Create([Security.Cryptography.CngAlgorithm]::Rsa,$name,$options)
} else {
    $key = [Security.Cryptography.CngKey]::Open($name)
}
try {
    $rsa = [Security.Cryptography.RSACng]::new($key)
    $pin = [BitConverter]::ToString($rsa.ExportParameters($false).Modulus).Replace('-','').ToLowerInvariant()
    if ($pin.Length -ne 512) { throw 'Invalid key size' }
    if ($CreateKey) {
        [void][IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($pub))
        [IO.File]::WriteAllText($pub,$pin,[Text.Encoding]::ASCII)
        return
    }
    if ([IO.File]::ReadAllText($pub) -cne $pin) { throw 'Pin mismatch' }
    $signature = $rsa.SignData([Text.Encoding]::ASCII.GetBytes($Challenge),
        [Security.Cryptography.HashAlgorithmName]::SHA256,[Security.Cryptography.RSASignaturePadding]::Pkcs1)
    [Convert]::ToBase64String($signature)
} finally {
    if ($rsa) { $rsa.Dispose() }
    $key.Dispose()
}
