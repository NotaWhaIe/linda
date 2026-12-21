param([switch]$Restore)
$ErrorActionPreference = 'Stop'
# Change only the current user's DirectShow display name. Keep the OBS filter and its CLSID.
$clsid = '{A3FCE0F5-3493-419F-958A-ABA1250EC20B}'
$path = "Software\Classes\CLSID\{860BB310-5D01-11d0-BD3B-00A0C911CE86}\Instance\$clsid"
foreach ($view in 'Registry64','Registry32') {
    $machine = [Microsoft.Win32.RegistryKey]::OpenBaseKey('LocalMachine', $view)
    $user = [Microsoft.Win32.RegistryKey]::OpenBaseKey('CurrentUser', $view)
    $obs = $machine.OpenSubKey($path)
    $local = $user.OpenSubKey($path)
    try {
        if ($local -and ($local.GetValue('FriendlyName') -ne 'webCameraRedmi' -or
                $local.GetValue('CLSID') -ne $clsid -or $local.ValueCount -ne 3)) {
            throw "В $view уже есть пользовательские настройки камеры."
        }
        if ($Restore) {
            if ($local) {
                $local.Close()
                $user.DeleteSubKey($path)
            }
        } elseif ($obs -and $obs.GetValue('CLSID') -eq $clsid) {
            $target = $user.CreateSubKey($path)
            try {
                $target.SetValue('CLSID', $clsid)
                $target.SetValue('FilterData', $obs.GetValue('FilterData'), 'Binary')
                $target.SetValue('FriendlyName', 'webCameraRedmi')
            } finally { $target.Close() }
        }
        $merged = [Microsoft.Win32.RegistryKey]::OpenBaseKey('ClassesRoot', $view)
        $key = $merged.OpenSubKey($path.Substring(17))
        if ($key) {
            Write-Output "$view $($key.GetValue('FriendlyName'))"
            $key.Close()
        }
        $merged.Close()
    } finally {
        if ($obs) { $obs.Close() }
        if ($local) { $local.Close() }
        $user.Close()
        $machine.Close()
    }
}
