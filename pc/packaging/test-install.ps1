# Runs only on a clean, ephemeral Windows Actions runner.
$ErrorActionPreference = 'Stop'
if ($env:GITHUB_ACTIONS -ne 'true' -or $env:RUNNER_ENVIRONMENT -ne 'github-hosted') {
    throw 'Use a clean hosted runner for install and uninstall checks.'
}
function Invoke-CheckedExe([string]$File, [string]$Argument) {
    $process = Start-Process -FilePath $File -ArgumentList $Argument -WindowStyle Hidden -PassThru
    if (!$process.WaitForExit(90000) -or $process.ExitCode -ne 0) {
        throw "Failed to run $File $Argument"
    }
}
$installDir = Join-Path $env:LOCALAPPDATA 'Programs\GlassSoul-PC'
$state = Join-Path $env:LOCALAPPDATA 'GlassSoul\Link'
$desktop = Join-Path ([Environment]::GetFolderPath('DesktopDirectory')) '镜灵 PC.lnk'
$menu = Join-Path ([Environment]::GetFolderPath('Programs')) '镜灵 PC.lnk'
if (Test-Path -LiteralPath $installDir,$state,$desktop,$menu | Where-Object { $_ }) {
    throw 'Expected a fresh runner.'
}
$portable = Join-Path $env:RUNNER_TEMP '镜灵 解压测试'
Expand-Archive -LiteralPath 'dist\GlassSoul-PC-Portable-x64.zip' -DestinationPath $portable
Invoke-CheckedExe "$portable\GlassSoul-PC\GlassSoul-PC.exe" '--self-test'
$installer = (Resolve-Path 'dist\GlassSoul-PC-Setup-x64.exe').Path
Invoke-CheckedExe $installer '/S'
foreach ($item in @($desktop, $menu, "$installDir\Uninstall.exe")) {
    if (!(Test-Path -LiteralPath $item)) { throw "Missing $item" }
}
Invoke-CheckedExe "$installDir\GlassSoul-PC.exe" '--self-test'
New-Item -ItemType Directory -Path $state -Force | Out-Null
$sentinel = Join-Path $state 'keep-test.txt'
Set-Content -LiteralPath $sentinel -Value 'keep'
Invoke-CheckedExe $installer '/S'
Invoke-CheckedExe "$installDir\GlassSoul-PC.exe" '--self-test'
Invoke-CheckedExe "$installDir\Uninstall.exe" '/S'
for ($i = 0; $i -lt 30 -and (Test-Path -LiteralPath $installDir); $i++) {
    Start-Sleep -Seconds 1
}
if (Test-Path -LiteralPath $installDir,$desktop,$menu | Where-Object { $_ }) {
    throw 'Found leftover installation files or shortcuts.'
}
if ((Get-Content -LiteralPath $sentinel) -ne 'keep') { throw 'User state changed' }
Write-Output 'ZIP, installation, shortcuts, upgrade, uninstall and data retention verified.'
