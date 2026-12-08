$ErrorActionPreference = 'Stop'
$settings = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'installation.json') -Raw | ConvertFrom-Json
$agent = Join-Path $PSScriptRoot 'taskbridge_agent.py'
$config = Join-Path $PSScriptRoot 'agent.json'
$log = Join-Path $PSScriptRoot 'taskbridge.log'
$ErrorActionPreference = 'Continue'
& $settings.python '-B' '-X' 'utf8' $agent 'run' '--config' $config 2>&1 | Out-File -LiteralPath $log -Encoding utf8 -Append
exit $LASTEXITCODE
