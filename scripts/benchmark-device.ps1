#requires -Version 5.1
<#
.SYNOPSIS
  Runs the on-device battery / wakeup / lookup-duration benchmark procedure on a
  real Android phone connected over adb.

.DESCRIPTION
  NOT YET RUN AGAINST A PHYSICAL DEVICE in this repository: no Android device or
  emulator was available in the build environment. This script automates the
  procedure described in docs/BENCHMARKING.md so the numbers can be reproduced.

  It does two things on the phone (identified by -Serial when several are attached):
    1. Idle baseline: resets batterystats, leaves the phone locked and untouched
       for -IdleMinutes, then dumps batterystats for the app.
    2. Lookup: polls `dumpsys activity services dev.pocketfinder` every 500 ms
       while you press "Find my phone" in the dashboard, and reports how long
       LocationSessionService stayed alive. Also captures meminfo at start.

  The phone must already have PocketFinder installed, set up and claimed, with
  the dashboard open in a browser and the backend reachable.

  Raw dumps are written next to the report in -OutDir (default docs/evidence).
#>
param(
    [string]$Serial = '',
    [int]$IdleMinutes = 10,
    [int]$LookupTimeoutSeconds = 120,
    [string]$OutDir = (Join-Path (Split-Path -Parent $PSScriptRoot) 'docs\evidence')
)

$ErrorActionPreference = 'Stop'
$pkg = 'dev.pocketfinder'

# --- locate adb ---
$adb = $null
$cmd = Get-Command adb.exe -ErrorAction SilentlyContinue
if ($cmd) { $adb = $cmd.Source }
if (-not $adb) {
    $sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $env:LOCALAPPDATA 'Temp\opencode\toolchain\sdk' }
    $candidate = Join-Path $sdk 'platform-tools\adb.exe'
    if (Test-Path $candidate) { $adb = $candidate }
}
if (-not $adb) { throw 'adb.exe not found. Install Android platform-tools or set ANDROID_HOME.' }

function Invoke-Adb {
    param([Parameter(ValueFromRemainingArguments = $true)][string[]]$AdbArgs)
    $all = @()
    if ($Serial) { $all += @('-s', $Serial) }
    $all += $AdbArgs
    $out = & $adb @all 2>&1
    return ($out | ForEach-Object { "$_" })
}

# --- pick a device ---
$devices = @(Invoke-Adb devices | Select-Object -Skip 1 | Where-Object { $_ -match '\sdevice$' } | ForEach-Object { ($_ -split '\s+')[0] })
if ($devices.Count -eq 0) { throw 'No adb device in "device" state found. Connect and authorise the phone first.' }
if (-not $Serial) {
    if ($devices.Count -gt 1) { throw "Multiple devices attached ($($devices -join ', ')). Pass -Serial." }
    $Serial = $devices[0]
}

if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Path $OutDir -Force | Out-Null }
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$reportPath = Join-Path $OutDir "device-benchmark-$stamp.txt"
$lines = New-Object System.Collections.Generic.List[string]
function Emit([string]$text = '') { $lines.Add($text); Write-Output $text }

Emit '# PocketFinder on-device benchmark'
Emit ("Date: " + (Get-Date).ToString('yyyy-MM-dd HH:mm:ss zzz'))
Emit ("adb: $adb | serial: $Serial")
Emit ''

Emit '## Device'
foreach ($prop in @('ro.product.manufacturer', 'ro.product.model', 'ro.build.version.release', 'ro.build.version.sdk', 'ro.build.display.id')) {
    Emit ("{0}: {1}" -f $prop, ((Invoke-Adb shell getprop $prop) -join ' '))
}
$pkgDump = Invoke-Adb shell dumpsys package $pkg
$ver = ($pkgDump | Select-String -Pattern 'versionName=' | Select-Object -First 1)
Emit ("app: " + $(if ($ver) { $ver.Line.Trim() } else { 'NOT INSTALLED' }))
if (-not $ver) { throw "PocketFinder ($pkg) is not installed on $Serial" }
$granted = $pkgDump | Select-String -Pattern 'ACCESS_FINE_LOCATION|ACCESS_COARSE_LOCATION|ACCESS_BACKGROUND_LOCATION|POST_NOTIFICATIONS|FOREGROUND_SERVICE' | Select-Object -First 8
Emit ''
Emit 'Permission lines from dumpsys package:'
$granted | ForEach-Object { Emit ("  " + $_.Line.Trim()) }

$idleWhitelist = Invoke-Adb shell dumpsys deviceidle whitelist | Select-String -Pattern $pkg
if ($idleWhitelist) { Emit ("Doze whitelist: " + (($idleWhitelist | ForEach-Object { $_.Line.Trim() }) -join '; ')) }
else { Emit 'Doze whitelist: app is NOT battery-optimisation exempt (expected default)' }
Emit ''

# ---------------------------------------------------------------- idle phase
Emit "## Phase 1: idle baseline ($IdleMinutes min)"
Emit 'Resetting batterystats. Lock the phone and do NOT touch it until the next line appears.'
Invoke-Adb shell dumpsys batterystats --reset | Out-Null
Start-Sleep -Seconds ($IdleMinutes * 60)
$idleDumpFile = Join-Path $OutDir "device-benchmark-$stamp-idle-batterystats.txt"
Invoke-Adb shell dumpsys batterystats --charged $pkg | Set-Content -Path $idleDumpFile -Encoding UTF8
Emit "Idle batterystats dump written to: $idleDumpFile"
$idleLines = Get-Content $idleDumpFile
$idleLines | Select-String -Pattern 'Estimated battery capacity|Uid u0a|Foreground services|Wake lock|Jobs|Sync|^  \+' | Select-Object -First 40 | ForEach-Object { Emit ("  " + $_.Line) }
Emit ''
Emit 'Interpretation: compare "Uid u0aNNN" CPU time and wake-lock lines against a run of the same phone WITHOUT PocketFinder installed, following docs/BENCHMARKING.md.'
Emit ''

# -------------------------------------------------------------- lookup phase
Emit "## Phase 2: one lookup"
Emit "Press 'Find my phone' in the dashboard as soon as this line appears. Polling for LocationSessionService (timeout ${LookupTimeoutSeconds}s)..."
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$firstSeen = $null
$lastSeen = $null
$meminfoAtStart = $null
$found = $false
while ($sw.Elapsed.TotalSeconds -lt $LookupTimeoutSeconds) {
    $svc = (Invoke-Adb shell dumpsys activity services $pkg) -join "`n"
    $alive = $svc -match 'LocationSessionService'
    if ($alive) {
        if ($null -eq $firstSeen) {
            $firstSeen = $sw.Elapsed.TotalSeconds
            $meminfoAtStart = Invoke-Adb shell dumpsys meminfo $pkg
        }
        $lastSeen = $sw.Elapsed.TotalSeconds
        $found = $true
    } elseif ($found) {
        break
    }
    Start-Sleep -Milliseconds 500
}
$sw.Stop()

if (-not $found) {
    Emit "LocationSessionService was NOT observed within ${LookupTimeoutSeconds}s. Check that the phone received the push (screen-off battery restrictions can delay FCM) and that the lookup was sent."
} else {
    Emit ("Service first observed at {0:N1}s after polling started (this includes your reaction time)." -f $firstSeen)
    Emit ("Service alive for approximately {0:N1}s (last seen {1:N1}s after polling started; 500 ms poll granularity)." -f ($lastSeen - $firstSeen), $lastSeen)
    if ($meminfoAtStart) {
        $meminfoAtStart | Select-String -Pattern 'TOTAL PSS|TOTAL RSS|Java Heap|Native Heap|App Summary|TOTAL:' | Select-Object -First 8 | ForEach-Object { Emit ("  " + $_.Line.Trim()) }
    }
}
Emit ''

# --------------------------------------------------------------- post dump
Start-Sleep -Seconds 5
$postDumpFile = Join-Path $OutDir "device-benchmark-$stamp-after-lookup-batterystats.txt"
Invoke-Adb shell dumpsys batterystats --charged $pkg | Set-Content -Path $postDumpFile -Encoding UTF8
Emit "Post-lookup batterystats dump written to: $postDumpFile"
Emit ''
Emit 'Notes:'
Emit ' - Measurement starts when you press the button, so firstSeen includes FCM delivery + your reaction time.'
Emit ' - Service lifetime is an upper bound on the 30 s acquisition cap because it includes upload and stop teardown.'
Emit ' - batterystats counters are per-UID and include Firebase/Play Services work done in the app process.'
Emit ' - Repeat each phase at least 3 times, screen off, and also once with the phone unplugged for > 1 h first.'

Set-Content -Path $reportPath -Value $lines -Encoding UTF8
Write-Output ''
Write-Output "Report written to: $reportPath"
