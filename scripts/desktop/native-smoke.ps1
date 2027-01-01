<#
.SYNOPSIS
  Launches the desktop's GraalVM native executable on Windows and fails unless it opens its main
  window, reaches its ready state (an Iroh endpoint bound and its native callback delivered:
  IrohReadinessProbe, through -Dletta.desktop.readyFile) and every native probe passes
  (DesktopNativeProbes, through -Dletta.desktop.probeFile): the clipboard, the DPAPI vault, ImageIO,
  the touch keyboard pane, the foreground window title, the file dialogs (each opened and cancelled)
  and java.awt.Desktop.
.DESCRIPTION
  The clipboard is checked both ways with the OS's own tools: a nonce put there with Set-Clipboard
  must be what the app reads (the report carries only its SHA-256), and the token the app writes must
  be what Get-Clipboard returns. The clipboard's earlier text is put back afterwards.
.PARAMETER Exe
  The native executable (baken.exe) inside the native distributable.
.PARAMETER Evidence
  Directory that receives the marker, the probe report, the flight record and any crash log.
#>
param(
    [Parameter(Mandatory = $true)][string]$Exe,
    [Parameter(Mandatory = $true)][string]$Evidence,
    [int]$TimeoutSeconds = 150
)
$ErrorActionPreference = 'Stop'
$exePath = (Resolve-Path $Exe).Path
New-Item -ItemType Directory -Force -Path $Evidence | Out-Null
$home_ = Join-Path $Evidence 'home'
$marker = Join-Path $Evidence 'ready.txt'
$probes = Join-Path $Evidence 'probes.txt'
Remove-Item -Force -ErrorAction SilentlyContinue $marker, $probes
New-Item -ItemType Directory -Force -Path $home_ | Out-Null
# Whatever was on the clipboard goes back afterwards; it is held in memory only, never written out.
$savedClipboard = Get-Clipboard -Raw -ErrorAction SilentlyContinue
$nonce = "letta-smoke-$([guid]::NewGuid())"
Set-Clipboard -Value $nonce

# A separate app id, so a smoke run never forwards to (or locks out) an installed copy.
$arguments = @(
    "-Duser.home=$home_",
    "-Dletta.desktop.readyFile=$marker",
    "-Dletta.desktop.probeFile=$probes",
    '-Dnucleus.app.id=ca.oculair.baken.native-smoke'
)
$started = Get-Date
$p = Start-Process -FilePath $exePath -WorkingDirectory (Split-Path $exePath) -ArgumentList $arguments -PassThru
$failure = $null
$ready = $null
try {
    while (((Get-Date) - $started).TotalSeconds -lt $TimeoutSeconds) {
        Start-Sleep -Seconds 1
        $p.Refresh()
        if ($p.HasExited) { $failure = "the native executable exited with code $($p.ExitCode)"; break }
        if (-not (Test-Path $marker)) { continue }
        $text = (Get-Content -Raw $marker).Trim()
        if ($text -like 'failed*') { $failure = "the Iroh readiness probe failed: $text"; break }
        if ($text -like 'ready *' -and $p.MainWindowHandle -ne 0) { $ready = $text; break }
    }
    if (-not $failure -and -not $ready) {
        $state = if (Test-Path $marker) { 'Iroh ready, but no main window' } else { 'no ready marker' }
        $failure = "not ready after $TimeoutSeconds s ($state)"
    }
    if ($failure) { throw $failure }

    # The probes run before the Iroh probe, so their report is complete once the app is ready.
    $report = if (Test-Path $probes) { @(Get-Content $probes) } else { @() }
    if ($report -notcontains 'done') { throw "the native probe report is missing or unfinished: $($report -join '; ')" }
    $report | ForEach-Object { Write-Host "  probe: $_" }
    $failed = @($report | Where-Object { $_ -like 'fail *' })
    if ($failed) { throw "native probes failed: $($failed -join '; ')" }
    if (-not ($report | Where-Object { $_ -like 'pass https-url *' })) { throw 'https URL probe is missing' }
    if (-not ($report | Where-Object { $_ -like 'pass speech-library *' })) { throw 'speech library probe is missing' }
    if (-not ($report | Where-Object { $_ -like 'pass recognition-library *' })) { throw 'Recognition library probe is missing' }
    if (-not ($report | Where-Object { $_ -like 'pass speaking-library *' })) { throw 'speaking library probe is missing' }
    if (-not ($report | Where-Object { $_ -like 'pass baken-core-identity *' })) { throw 'baken_core identity probe is missing' }
    $clip = @($report | Where-Object { $_ -like 'pass clipboard-text *' })
    if (-not $clip -or $clip[0] -notmatch '^pass clipboard-text read (\S*) wrote (\S+)$') { throw "no clipboard round-trip in the probe report" }
    $sha = [System.Security.Cryptography.SHA256]::Create()
    $expected = 'sha256:' + (($sha.ComputeHash([System.Text.Encoding]::UTF8.GetBytes($nonce)) | ForEach-Object { $_.ToString('x2') }) -join '')
    if ($Matches[1] -ne $expected) { throw "the app read $($Matches[1]) from the clipboard, not the $expected of the nonce Set-Clipboard put there" }
    $written = $Matches[2]
    $seen = (Get-Clipboard -Raw).Trim()
    if ($seen -ne $written) { throw "Get-Clipboard returned '$seen', not the '$written' the app copied" }

    $seconds = [math]::Round(((Get-Date) - $started).TotalSeconds, 1)
    Write-Host "Native app ready in $seconds s: window '$($p.MainWindowTitle)', $ready, $($report.Count - 1) native probes passed, working set $([math]::Round($p.WorkingSet64 / 1MB)) MB"
} finally {
    if (-not $p.HasExited) { Stop-Process -Id $p.Id -Force }
    if ($null -ne $savedClipboard) { Set-Clipboard -Value $savedClipboard }
    Get-ChildItem -Path (Join-Path $home_ '.baken') -Recurse -File -Include '*.log', '*crash*' -ErrorAction SilentlyContinue |
        Copy-Item -Destination $Evidence -Force
}
