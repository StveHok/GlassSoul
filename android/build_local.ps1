param(
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$GradleArgs
)

if (-not $env:JAVA_HOME -and -not (Get-Command java -ErrorAction SilentlyContinue)) {
    throw "Set JAVA_HOME to a local JDK (tested with JDK 21)."
}
if (-not $env:ANDROID_HOME -and $env:ANDROID_SDK_ROOT) {
    $env:ANDROID_HOME = $env:ANDROID_SDK_ROOT
}
if (-not $env:ANDROID_HOME -and -not (Test-Path "$PSScriptRoot\local.properties")) {
    throw "Set ANDROID_HOME or define sdk.dir in android/local.properties."
}
$proxyFlags = @()
if ($env:HTTP_PROXY -and ($env:HTTP_PROXY -match '^https?://([^:/]+):(\d+)')) {
    $proxyFlags += "-Dhttp.proxyHost=$($Matches[1])"
    $proxyFlags += "-Dhttp.proxyPort=$($Matches[2])"
}
if ($env:HTTPS_PROXY -and ($env:HTTPS_PROXY -match '^https?://([^:/]+):(\d+)')) {
    $proxyFlags += "-Dhttps.proxyHost=$($Matches[1])"
    $proxyFlags += "-Dhttps.proxyPort=$($Matches[2])"
}
if ($proxyFlags.Count -gt 0) {
    $proxyFlagStr = $proxyFlags -join " "
    if ([string]::IsNullOrWhiteSpace($env:GRADLE_OPTS)) {
        $env:GRADLE_OPTS = $proxyFlagStr
    } elseif ($env:GRADLE_OPTS -notmatch 'proxyHost=') {
        $env:GRADLE_OPTS = "$($env:GRADLE_OPTS) $proxyFlagStr"
    }
}

$tasks = if ($GradleArgs -and $GradleArgs.Count -gt 0) {
    $GradleArgs
} else {
    @("testDebugUnitTest", "assembleDebug")
}

Push-Location $PSScriptRoot
try {
    & "$PSScriptRoot\gradlew.bat" --console=plain @proxyFlags @tasks
    $exitCode = $LASTEXITCODE
} finally {
    Pop-Location
}

exit $exitCode
