param(
    [string]$InstallDirectory = (Join-Path $env:LOCALAPPDATA 'YiLianOrchestra/TaskBridge'),
    [string]$Python = 'python',
    [switch]$StartAtLogon,
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'
$installPath = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($InstallDirectory)
$pythonPath = (Get-Command -Name $Python -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
$configPath = Join-Path $installPath 'agent.json'
$taskName = 'YiLian-Orchestra-TaskBridge'

& $pythonPath -c 'import sys; sys.exit(sys.version_info < (3, 11))'
if ($LASTEXITCODE -ne 0) { throw 'Python 3.11 or newer is required.' }

Write-Output "Install directory: $installPath"
Write-Output "Configuration: $configPath"
if ($StartAtLogon) {
    Write-Output "Start at logon: $taskName"
}
if ($DryRun) {
    return
}

New-Item -ItemType Directory -Force -Path $installPath | Out-Null
foreach ($source in @('Install-TaskBridge.ps1', 'Manage-TaskBridge.ps1', 'Run-TaskBridge.ps1', 'taskbridge.py', 'taskbridge_agent.py', 'taskbridge_credentials.py')) {
    $sourcePath = Join-Path $PSScriptRoot $source
    $destination = Join-Path $installPath $source
    if ($sourcePath -ne $destination) {
        Copy-Item -LiteralPath $sourcePath -Destination $destination
    }
}

$product = Join-Path $PSScriptRoot 'product-release.json'
if (!(Test-Path -LiteralPath $product -PathType Leaf)) { $product = Join-Path $PSScriptRoot '../contracts/product-release.json' }
$installedProduct = Join-Path $installPath 'product-release.json'
if ((Resolve-Path -LiteralPath $product).Path -ne $installedProduct) {
    Copy-Item -LiteralPath $product -Destination $installedProduct
}
$sourceBuild = Join-Path $PSScriptRoot 'build-info.json'
$installedBuild = Join-Path $installPath 'build-info.json'
if ((Test-Path -LiteralPath $sourceBuild -PathType Leaf) -and $sourceBuild -ne $installedBuild) {
    Copy-Item -LiteralPath $sourceBuild -Destination $installedBuild
} elseif (!(Test-Path -LiteralPath $sourceBuild -PathType Leaf)) {
    $manifest = Get-Content -LiteralPath $product -Raw | ConvertFrom-Json
    @{version=$manifest.version; environment='development'; commit_sha=$null; protocol=$manifest.protocol} |
        ConvertTo-Json -Compress | Set-Content -LiteralPath $installedBuild -Encoding ascii
}
@{python=$pythonPath} | ConvertTo-Json -Compress | Set-Content -LiteralPath (Join-Path $installPath 'installation.json') -Encoding UTF8

if ($StartAtLogon) {
    & (Join-Path $installPath 'Manage-TaskBridge.ps1') -Action EnableAtLogon
}
