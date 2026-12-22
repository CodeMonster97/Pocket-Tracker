#requires -Version 5.1
# Builds a release APK using the bootstrapped local toolchain (or standard env vars).
#   app   -> Compass phone agent      (android/app/build/outputs/apk/release/app-release.apk)
#   owner -> PocketFinder Owner app   (android/owner/build/outputs/apk/release/owner-release.apk)
param(
    [ValidateSet('app', 'owner')]
    [string]$Module = 'app'
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$tc = Join-Path $env:LOCALAPPDATA 'Temp\opencode\toolchain'
if (Test-Path (Join-Path $tc 'jdk\bin\java.exe')) { $env:JAVA_HOME = Join-Path $tc 'jdk' }
if (-not $env:ANDROID_HOME -and (Test-Path (Join-Path $tc 'sdk'))) { $env:ANDROID_HOME = Join-Path $tc 'sdk' }
$gradle = if (Test-Path (Join-Path $tc 'gradle-8.13\bin\gradle.bat')) { Join-Path $tc 'gradle-8.13\bin\gradle.bat' } else { 'gradle' }
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"

Push-Location (Join-Path $root 'android')
try {
    & $gradle wrapper --gradle-version 8.13 --distribution-type bin
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    & $gradle ":$Module`:assembleRelease" --stacktrace
    exit $LASTEXITCODE
} finally {
    Pop-Location
}
