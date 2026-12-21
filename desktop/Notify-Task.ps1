param([Parameter(Mandatory)][ValidateLength(1,140)][string]$Message)
$ErrorActionPreference = 'Stop'
$voice = New-Object -ComObject SAPI.SpVoice
try {
    $voices = $voice.GetVoices('Language=419')
    if ($voices.Count -gt 0) { $voice.Voice = $voices.Item(0) }
    # SVSFIsNotXML keeps the task title plain text.
    [void]$voice.Speak($Message, 16)
} finally {
    [void][Runtime.InteropServices.Marshal]::ReleaseComObject($voice)
}
