# Keeps this laptop, and the phone if it's plugged in over USB, from going to sleep.
# Run it and leave the window open; Ctrl+C puts everything back.
#   powershell -ExecutionPolicy Bypass -File tools\keep-awake.ps1
# Closing the lid still sleeps the laptop (that is a separate Windows setting).

$adb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
if (-not (Test-Path $adb)) { $adb = "C:\Users\Dheer\Downloads\Shizuku-Setup\platform-tools\adb.exe" }
if (-not (Test-Path $adb)) {
    $found = Get-Command adb -ErrorAction SilentlyContinue
    $adb = if ($found) { $found.Source } else { $null }
}

Add-Type -Namespace Prism -Name Power -MemberDefinition '[DllImport("kernel32.dll")] public static extern uint SetThreadExecutionState(uint flags);'
# Windows takes these as unsigned numbers; written in decimal because PowerShell reads 0x80000000 as negative.
$continuous = [uint32]2147483648
$keepSystemOn = [uint32]2147483649

# What the phone was set to, so it can be put back.
$before = $null
if ($adb) {
    $read = & $adb shell settings get global stay_on_while_plugged_in 2>$null
    if ($LASTEXITCODE -eq 0) { $before = "$read".Trim() }
}

try {
    if ([Prism.Power]::SetThreadExecutionState($keepSystemOn) -eq 0) { Write-Warning "Windows refused; the laptop may still sleep." }
    else { Write-Host "Laptop: staying awake (the screen may still turn off)." }

    if ($null -ne $before) {
        & $adb shell svc power stayon true
        Write-Host "Phone: screen stays on while it's plugged in."
    } else { Write-Host "Phone: not found over USB, so left alone." }

    Write-Host "Press Ctrl+C to stop."
    while ($true) { Start-Sleep -Seconds 60 }
} finally {
    [void][Prism.Power]::SetThreadExecutionState($continuous)
    if ($null -ne $before) {
        if ($before -match '^\d+$') { & $adb shell settings put global stay_on_while_plugged_in $before }
        else { & $adb shell svc power stayon false }
    }
}
