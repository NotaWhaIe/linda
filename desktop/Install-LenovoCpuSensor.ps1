# Run once from an elevated PowerShell. Only the inline sensor reader runs elevated.
$ErrorActionPreference = 'Stop'
$name = 'Jarvis Lenovo CPU'
$user = [Security.Principal.WindowsIdentity]::GetCurrent().Name
$reader = {
    $ErrorActionPreference = 'Stop'
    $key = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey('Volatile Environment\JarvisSensors', $true, [Microsoft.Win32.RegistryOptions]::Volatile)
    function Get-LegionCpuTemperature {
        $device = Get-CimInstance -Namespace root/wmi -ClassName LENOVO_FAN_METHOD
        $result = Invoke-CimMethod -InputObject $device -MethodName Fan_GetCurrentSensorTemperature -Arguments @{SensorID=[uint32]3}
        $temp = [int]$result.CurrentSensorTemperature
        if ($temp -lt 1 -or $temp -gt 125) { throw "Invalid Lenovo CPU reading $temp" }
        $key.SetValue('CPU', "$([DateTimeOffset]::UtcNow.ToUnixTimeSeconds()) $temp")
    }
    function Get-LegionMode {
        $device = Get-CimInstance -Namespace root/wmi -ClassName LENOVO_GAMEZONE_DATA
        $result = Invoke-CimMethod -InputObject $device -MethodName GetSmartFanMode
        $mode = [int]$result.Data
        if (!$result.ReturnValue -or $mode -notin 1,2,3) { $mode = 0 }
        $key.SetValue('LegionMode', "$([DateTimeOffset]::UtcNow.ToUnixTimeSeconds()) $mode")
    }
    if ($probe) { Get-LegionCpuTemperature; Get-LegionMode; return }
    while ($true) {
        # Read independently. Jarvis drops stale samples after 15 seconds.
        try { Get-LegionCpuTemperature } catch {}
        try { Get-LegionMode } catch {}
        Start-Sleep -Seconds 5
    }
}
if ((Get-CimInstance Win32_ComputerSystem).Model -ne "82K6") { throw "CPU sensor 3 verified only on Lenovo 82K6" }
$probe = $true
& $reader
$encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($reader.ToString()))
$action = New-ScheduledTaskAction -Execute "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" -Argument "-NoProfile -NonInteractive -WindowStyle Hidden -EncodedCommand $encoded"
$trigger = New-ScheduledTaskTrigger -AtLogOn -User $user
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit ([TimeSpan]::Zero)
Register-ScheduledTask -TaskName $name -Action $action -Trigger $trigger -Settings $settings -User $user -RunLevel Highest -Description 'Read Lenovo CPU temperature and thermal mode for Jarvis every five seconds.' -Force | Out-Null
if ((Get-ScheduledTask -TaskName $name).State -eq 'Running') {
    Stop-ScheduledTask -TaskName $name
    Start-Sleep -Seconds 1
}
Start-ScheduledTask -TaskName $name
