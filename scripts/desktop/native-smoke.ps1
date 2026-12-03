<#
.SYNOPSIS
  Launches the desktop's GraalVM native executable on Windows and fails unless it opens its main
  window and reaches its ready state: an Iroh endpoint bound and its native callback delivered
  (IrohReadinessProbe, through -Dletta.desktop.readyFile).
.PARAMETER Exe
  The native executable (letta-desktop.exe) inside the native distributable.
.PARAMETER Evidence
  Directory that receives the marker, the flight record and any crash log.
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
Remove-Item -Force -ErrorAction SilentlyContinue $marker
New-Item -ItemType Directory -Force -Path $home_ | Out-Null

# A separate app id, so a smoke run never forwards to (or locks out) an installed copy.
$arguments = @(
    "-Duser.home=$home_",
    "-Dletta.desktop.readyFile=$marker",
    '-Dnucleus.app.id=ca.oculair.meridian.native-smoke'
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
    $seconds = [math]::Round(((Get-Date) - $started).TotalSeconds, 1)
    Write-Host "Native app ready in $seconds s: window '$($p.MainWindowTitle)', $ready, working set $([math]::Round($p.WorkingSet64 / 1MB)) MB"
} finally {
    if (-not $p.HasExited) { Stop-Process -Id $p.Id -Force }
    Get-ChildItem -Path (Join-Path $home_ '.letta-mobile') -Recurse -File -Include '*.log', '*crash*' -ErrorAction SilentlyContinue |
        Copy-Item -Destination $Evidence -Force
}
