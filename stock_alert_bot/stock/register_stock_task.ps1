$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$afterMarketScript = Join-Path $root "stock\run_after_market.ps1"

$preCloseAction = New-ScheduledTaskAction -Execute "PowerShell.exe" -Argument "-WindowStyle Hidden -NoProfile -ExecutionPolicy Bypass -File `"$afterMarketScript`""
$preCloseTrigger = New-ScheduledTaskTrigger -Weekly -DaysOfWeek Monday,Tuesday,Wednesday,Thursday,Friday -At 15:15
$taskSettings = New-ScheduledTaskSettingsSet -ExecutionTimeLimit (New-TimeSpan -Hours 1) -StartWhenAvailable -MultipleInstances IgnoreNew -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries
Register-ScheduledTask -TaskName "Stock Alert Bot - 315 PM BTST Scan" -Action $preCloseAction -Trigger $preCloseTrigger -Settings $taskSettings -Description "Run 3:15 PM IST Top-3 BTST scan on weekdays." -Force -ErrorAction Stop | Out-Null

$afterMarketAction = New-ScheduledTaskAction -Execute "PowerShell.exe" -Argument "-WindowStyle Hidden -NoProfile -ExecutionPolicy Bypass -File `"$afterMarketScript`""
$afterMarketTrigger = New-ScheduledTaskTrigger -Weekly -DaysOfWeek Monday,Tuesday,Wednesday,Thursday,Friday -At 16:00
Register-ScheduledTask -TaskName "Stock Alert Bot - After Market Scan" -Action $afterMarketAction -Trigger $afterMarketTrigger -Settings $taskSettings -Description "Run evening verified Top-3 BTST scan after market close." -Force -ErrorAction Stop | Out-Null

foreach ($legacyTask in @("Stock Alert Bot - Intraday Live Scan", "Stock Alert Bot - Sign-In Live Scan")) {
    if (Get-ScheduledTask -TaskName $legacyTask -ErrorAction SilentlyContinue) {
        Unregister-ScheduledTask -TaskName $legacyTask -Confirm:$false
    }
}

Write-Host "Registered stock tasks: 3:15 PM IST BTST scan and 4:00 PM IST evening verified scan (weekdays)."
