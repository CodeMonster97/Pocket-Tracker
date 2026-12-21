#requires -Version 5.1
<#
  Bootstrap a local, self-contained Android build toolchain (JDK 21 + SDK + Gradle).
  Used only for producing real build/measurement artifacts; nothing here is required
  to develop the project with Android Studio.
#>
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

$root = Join-Path $env:LOCALAPPDATA 'Temp\opencode\toolchain'
$sdk  = Join-Path $root 'sdk'
New-Item -ItemType Directory -Force -Path $root, $sdk | Out-Null

function Fetch($url, $out) {
  if (Test-Path $out) { Write-Host "cached: $out"; return }
  Write-Host "download: $url"
  Invoke-WebRequest -Uri $url -OutFile $out -UseBasicParsing -TimeoutSec 900
}

# ---------- JDK 21 ----------
$jdkDir = Join-Path $root 'jdk'
if (-not (Test-Path (Join-Path $jdkDir 'bin\java.exe'))) {
  $jdkZip = Join-Path $root 'jdk21.zip'
  Fetch 'https://api.adoptium.net/v3/binary/latest/21/ga/windows/x64/jdk/hotspot/normal/eclipse' $jdkZip
  New-Item -ItemType Directory -Force -Path $jdkDir | Out-Null
  tar -xf $jdkZip -C $jdkDir
  $inner = Get-ChildItem $jdkDir -Directory | Select-Object -First 1
  if ($inner -and -not (Test-Path (Join-Path $jdkDir 'bin\java.exe'))) {
    Get-ChildItem $inner.FullName | Move-Item -Destination $jdkDir -Force
    Remove-Item $inner.FullName -Recurse -Force -ErrorAction SilentlyContinue
  }
}
$env:JAVA_HOME = $jdkDir
$env:PATH = "$jdkDir\bin;$env:PATH"
Write-Host "java: $(& "$jdkDir\bin\java.exe" -version 2>&1 | Select-Object -First 1)"

# ---------- Android command-line tools ----------
$cmdTools = Join-Path $sdk 'cmdline-tools\latest'
if (-not (Test-Path (Join-Path $cmdTools 'bin\sdkmanager.bat'))) {
  $zip = Join-Path $root 'cmdline-tools.zip'
  Fetch 'https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip' $zip
  $tmp = Join-Path $root 'cmdline-tools-extract'
  New-Item -ItemType Directory -Force -Path $tmp | Out-Null
  tar -xf $zip -C $tmp
  New-Item -ItemType Directory -Force -Path (Split-Path $cmdTools) | Out-Null
  Move-Item (Join-Path $tmp 'cmdline-tools') $cmdTools
}
$env:ANDROID_HOME = $sdk
$env:ANDROID_SDK_ROOT = $sdk

$sdkmanager = Join-Path $cmdTools 'bin\sdkmanager.bat'
$yes = ("y`n" * 40)
$yes | & $sdkmanager --sdk_root=$sdk --licenses 2>&1 | Out-Null
& $sdkmanager --sdk_root=$sdk 'platform-tools' 'platforms;android-36' 'build-tools;36.0.0' 2>&1 |
  Select-Object -Last 5

# ---------- Gradle ----------
$gradleVersion = '8.13'
$gradleHome = Join-Path $root "gradle-$gradleVersion"
if (-not (Test-Path (Join-Path $gradleHome 'bin\gradle.bat'))) {
  $zip = Join-Path $root "gradle-$gradleVersion-bin.zip"
  Fetch "https://services.gradle.org/distributions/gradle-$gradleVersion-bin.zip" $zip
  tar -xf $zip -C $root
}
Write-Host "gradle: $(& "$gradleHome\bin\gradle.bat" --version 2>&1 | Select-String 'Gradle ')"

Write-Host 'TOOLCHAIN_READY'
Write-Host "JAVA_HOME=$jdkDir"
Write-Host "ANDROID_HOME=$sdk"
Write-Host "GRADLE_HOME=$gradleHome"
