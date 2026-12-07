param(
    [string]$InstallDirectory = (Join-Path $env:LOCALAPPDATA 'YiLianOrchestra/TaskBridge'),
    [string]$Python = 'python',
    [switch]$StartAtLogon,
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'
$installPath = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($InstallDirectory)
$pythonPath = (Get-Command -Name $Python -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
$agentPath = Join-Path $installPath 'taskbridge_agent.py'
$configPath = Join-Path $installPath 'agent.json'
$taskName = 'YiLian-Orchestra-TaskBridge'

Write-Output "Install directory: $installPath"
Write-Output "Configuration: $configPath"
if ($StartAtLogon) {
    Write-Output "Start at logon: $taskName"
}
if ($DryRun) {
    return
}

New-Item -ItemType Directory -Force -Path $installPath | Out-Null
foreach ($source in @('taskbridge.py', 'taskbridge_agent.py', 'taskbridge_credentials.py')) {
    $sourcePath = Join-Path $PSScriptRoot $source
    $destination = Join-Path $installPath $source
    if ($sourcePath -ne $destination) {
        Copy-Item -LiteralPath $sourcePath -Destination $destination
    }
}

if ($StartAtLogon) {
    $user = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
    $pythonwPath = Join-Path (Split-Path -Parent $pythonPath) 'pythonw.exe'
    if (Test-Path -LiteralPath $pythonwPath) {
        $pythonPath = $pythonwPath
    }
    $actionOptions = @{
        Execute = $pythonPath
        WorkingDirectory = $installPath
        Argument = ('"{0}" run --config "{1}"' -f $agentPath, $configPath)
    }
    $taskOptions = @{
        TaskName = $taskName
        Action = New-ScheduledTaskAction @actionOptions
        Trigger = New-ScheduledTaskTrigger -AtLogOn -User $user
        Principal = New-ScheduledTaskPrincipal -UserId $user -LogonType Interactive -RunLevel Limited
        Settings = New-ScheduledTaskSettingsSet -ExecutionTimeLimit ([TimeSpan]::Zero) -MultipleInstances IgnoreNew -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries
    }
    Register-ScheduledTask @taskOptions -Force | Out-Null
}
