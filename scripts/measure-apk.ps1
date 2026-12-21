#requires -Version 5.1
<#
.SYNOPSIS
  Measures the built PocketFinder APK and prints an evidence report.

.DESCRIPTION
  Uses the Android SDK command-line tools (apkanalyzer, apksigner) plus a ZIP
  entry breakdown. Every number in docs/APK-SIZE-REPORT.md comes from running
  this script (or the identical commands) on android/app/build/outputs/apk/release/app-release.apk.

.PARAMETER Apk
  Path to the APK. Defaults to the release build output.

.PARAMETER OutFile
  Optional file to also write the report to.
#>
param(
    [string]$Apk = (Join-Path $PSScriptRoot '..\android\app\build\outputs\apk\release\app-release.apk'),
    [string]$OutFile = ''
)

$ErrorActionPreference = 'Stop'

# --- locate SDK + JDK (standard env vars, or the bootstrapped local toolchain) ---
$tc = Join-Path $env:LOCALAPPDATA 'Temp\opencode\toolchain'
if (-not $env:JAVA_HOME -and (Test-Path (Join-Path $tc 'jdk\bin\java.exe'))) {
    $env:JAVA_HOME = Join-Path $tc 'jdk'
}
$sdk = $env:ANDROID_HOME
if (-not $sdk -and (Test-Path (Join-Path $tc 'sdk'))) { $sdk = Join-Path $tc 'sdk' }
if (-not $sdk) { throw 'Android SDK not found. Set ANDROID_HOME or run scripts/bootstrap-toolchain.ps1.' }
if ($env:JAVA_HOME) { $env:PATH = "$env:JAVA_HOME\bin;$env:PATH" }

$apkanalyzer = Get-ChildItem -Path (Join-Path $sdk 'cmdline-tools') -Recurse -Filter 'apkanalyzer.bat' -ErrorAction SilentlyContinue |
    Select-Object -First 1 -ExpandProperty FullName
if (-not $apkanalyzer) { throw 'apkanalyzer.bat not found under cmdline-tools. Install cmdline-tools via sdkmanager.' }
$apksigner = Get-ChildItem -Path (Join-Path $sdk 'build-tools') -Recurse -Filter 'apksigner.bat' -ErrorAction SilentlyContinue |
    Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName

$Apk = (Resolve-Path $Apk).Path
$lines = New-Object System.Collections.Generic.List[string]
function Emit([string]$text = '') { $lines.Add($text); Write-Output $text }

Emit "# PocketFinder APK measurement"
Emit ("Generated: " + (Get-Date).ToString('yyyy-MM-dd HH:mm:ss zzz') + " (local time)")
Emit ("APK: " + $Apk)
Emit ("Bytes: " + (Get-Item $Apk).Length)
Emit ("SHA-256: " + (Get-FileHash $Apk -Algorithm SHA256).Hash.ToLowerInvariant())
Emit ""

Emit "## apkanalyzer"
Emit ("apk summary:     " + ((& $apkanalyzer apk summary $Apk) -join ' | '))
Emit ("apk file-size:   " + ((& $apkanalyzer apk file-size $Apk) -join ' '))
Emit ("apk download-size:" + ((& $apkanalyzer apk download-size $Apk) -join ' '))
Emit ("dex list:        " + ((& $apkanalyzer dex list $Apk) -join ' '))
Emit ("dex references:  " + ((& $apkanalyzer dex references $Apk) -join ' '))
Emit ""

if ($apksigner) {
    Emit "## Signature (apksigner verify --print-certs)"
    Emit ((& $apksigner verify --print-certs $Apk) -join "`n")
    Emit ""
}

Emit "## Entry breakdown (ZIP compressed / uncompressed bytes)"
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::OpenRead($Apk)
$rows = foreach ($e in $zip.Entries) {
    $name = $e.FullName.TrimStart('/')
    $cat =
        if ($name -match '^classes\d*\.dex$') { 'DEX' }
        elseif ($name -eq 'resources.arsc') { 'resources.arsc' }
        elseif ($name -match '^res/') { 'res/* (compiled resources)' }
        elseif ($name -eq 'AndroidManifest.xml') { 'AndroidManifest.xml' }
        elseif ($name -match '^META-INF/') { 'META-INF/*' }
        elseif ($name -match '^lib/') { 'lib/*' }
        elseif ($name -match '^assets/') { 'assets/*' }
        else { 'other' }
    [pscustomobject]@{ Name = $name; Cat = $cat; Comp = $e.CompressedLength; Raw = $e.Length }
}
$zip.Dispose()

$rows | Group-Object Cat | ForEach-Object {
    [pscustomobject]@{
        Category         = $_.Name
        Files            = $_.Count
        CompressedBytes  = ($_.Group | Measure-Object Comp -Sum).Sum
        UncompressedBytes = ($_.Group | Measure-Object Raw -Sum).Sum
    }
} | Sort-Object CompressedBytes -Descending | Format-Table -AutoSize | Out-String -Width 200 | ForEach-Object { Emit $_.TrimEnd() }

Emit ("TOTAL entries={0} compressed={1} uncompressed={2}" -f $rows.Count, (($rows | Measure-Object Comp -Sum).Sum), (($rows | Measure-Object Raw -Sum).Sum))
Emit ""
Emit "Largest 10 entries:"
$rows | Sort-Object Comp -Descending | Select-Object -First 10 | Format-Table Name, Comp, Raw -AutoSize | Out-String -Width 200 | ForEach-Object { Emit $_.TrimEnd() }

if ($OutFile) {
    $dir = Split-Path -Parent $OutFile
    if ($dir -and -not (Test-Path $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }
    Set-Content -Path $OutFile -Value $lines -Encoding UTF8
}
