param(
    [ValidateSet('Status', 'Pair', 'Configure', 'Start', 'Stop', 'EnableAtLogon', 'DisableAtLogon', 'Uninstall')]
    [string]$Action = 'Status',
    [string]$ApiUrl,
    [string]$PairingCode,
    [string]$DeviceName = $env:COMPUTERNAME,
    [string]$Directory,
    [string]$Blender
)

$ErrorActionPreference = 'Stop'
$taskName = 'YiLian-Orchestra-TaskBridge'
$agent = Join-Path $PSScriptRoot 'taskbridge_agent.py'
$config = Join-Path $PSScriptRoot 'agent.json'
$settings = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'installation.json') -Raw | ConvertFrom-Json
$python = $settings.python
$launcher = Join-Path $PSScriptRoot 'Run-TaskBridge.ps1'

function Invoke-Agent([string[]]$AgentArguments) {
    & $python '-B' '-X' 'utf8' $agent @AgentArguments
    if ($LASTEXITCODE -ne 0) { throw "TaskBridge exited with code $LASTEXITCODE." }
}

function Set-AgentTask([bool]$AtLogon) {
    $user = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
    $options = @{
        TaskName = $taskName
        Action = New-ScheduledTaskAction -Execute 'powershell.exe' -WorkingDirectory $PSScriptRoot `
            -Argument ('-NoProfile -NonInteractive -ExecutionPolicy Bypass -File "{0}"' -f $launcher)
        Principal = New-ScheduledTaskPrincipal -UserId $user -LogonType Interactive -RunLevel Limited
        Settings = New-ScheduledTaskSettingsSet -ExecutionTimeLimit ([TimeSpan]::Zero) `
            -MultipleInstances IgnoreNew -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries
    }
    if ($AtLogon) { $options.Trigger = New-ScheduledTaskTrigger -AtLogOn -User $user }
    Register-ScheduledTask @options -Force | Out-Null
}

$scheduled = Get-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue
$ownedTask = $scheduled -and ($scheduled.Actions | Where-Object {
    $_.WorkingDirectory -eq $PSScriptRoot -and ($_.Arguments.Contains($launcher) -or $_.Arguments.Contains($agent))
})
if ($scheduled -and !$ownedTask -and $Action -in @('Start', 'Stop', 'EnableAtLogon', 'DisableAtLogon', 'Uninstall')) {
    throw 'The Windows background task is registered to a different installation directory.'
}

switch ($Action) {
    'Status' {
        Invoke-Agent @('status', '--config', $config)
        Write-Output "Background task: $($scheduled.State)"
        Write-Output "Log: $(Join-Path $PSScriptRoot 'taskbridge.log')"
    }
    'Pair' {
        if (!$ApiUrl) { $ApiUrl = Read-Host 'HTTPS API address' }
        if (!$PairingCode) { $PairingCode = Read-Host 'One-time pairing code' }
        if (!$Directory) { $Directory = Read-Host 'Authorized project directory' }
        $arguments = @('pair', '--config', $config, '--api-url', $ApiUrl, '--code', $PairingCode,
            '--name', $DeviceName, '--directory', $Directory)
        if ($Blender) { $arguments += @('--blender', $Blender) }
        Invoke-Agent $arguments
    }
    'Configure' {
        if (!$Directory -and !$Blender) { throw 'Specify -Directory or -Blender.' }
        $arguments = @('configure', '--config', $config)
        if ($Directory) { $arguments += @('--directory', $Directory) }
        if ($Blender) { $arguments += @('--blender', $Blender) }
        Invoke-Agent $arguments
    }
    'Start' {
        if (!(Test-Path -LiteralPath $config -PathType Leaf)) { throw 'Pair this computer before starting the agent.' }
        if (!$ownedTask) { Set-AgentTask $false }
        Start-ScheduledTask -TaskName $taskName
    }
    'Stop' {
        if ($ownedTask) { Stop-ScheduledTask -TaskName $taskName }
    }
    'EnableAtLogon' { Set-AgentTask $true }
    'DisableAtLogon' { Set-AgentTask $false }
    'Uninstall' {
        if ($ownedTask) {
            Stop-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue
            Unregister-ScheduledTask -TaskName $taskName -Confirm:$false
        }
        foreach ($name in @('Install-TaskBridge.ps1', 'Manage-TaskBridge.ps1', 'Run-TaskBridge.ps1',
            'taskbridge.py', 'taskbridge_agent.py', 'taskbridge_credentials.py', 'product-release.json', 'build-info.json', 'installation.json')) {
            $file = Join-Path $PSScriptRoot $name
            if (Test-Path -LiteralPath $file -PathType Leaf) { Remove-Item -LiteralPath $file }
        }
        Write-Output "Agent removed. Account configuration, outbox and logs retained in $PSScriptRoot."
    }
}
