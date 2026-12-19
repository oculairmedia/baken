# Run by retire-meridian-desktop.nsh while the Baken installer retires the desktop installs its earlier
# names left behind. Every action is scoped to those installs' directories:
#   %LOCALAPPDATA%\Programs\letta-desktop, \meridian-desktop and \Baken-native-*, plus any -OldDirs.
# Programs\letta-code (the Letta app) and the new install (-NewDir, Programs\baken) are never touched.
#
#   -Action Stop       stops every process whose executable lives in an old install directory, and waits
#                      (bounded) until they are gone, so the old uninstaller finds no file in use.
#   -Action Shortcuts  deletes every .lnk under -Places (Start Menu Programs, Desktop) whose target lives in
#                      an old install directory, whatever the shortcut is called.
# It never prompts and always exits; the installer also bounds it with a timeout.
param(
    [string]$Action = '',
    [string]$OldDirs = '',
    [string]$NewDir = '',
    [string]$Places = ''
)
$ErrorActionPreference = 'SilentlyContinue'

function Rooted([string]$path) {
    if (-not $path) { return $null }
    return $path.Trim().Trim('"').TrimEnd('\') + '\'
}

$programs = Join-Path $env:LOCALAPPDATA 'Programs'
$keep = @((Rooted (Join-Path $programs 'letta-code')), (Rooted (Join-Path $programs 'baken')))
if ($NewDir) { $keep += Rooted $NewDir }

$roots = @()
foreach ($dir in ($OldDirs -split ';')) { if ($dir.Trim()) { $roots += Rooted $dir } }
foreach ($name in @('letta-desktop', 'meridian-desktop')) { $roots += Rooted (Join-Path $programs $name) }
Get-ChildItem -LiteralPath $programs -Directory -Filter 'Baken-native-*' | ForEach-Object { $roots += Rooted $_.FullName }
$roots = @($roots | Where-Object { $root = $_; -not ($keep | Where-Object { $root -ieq $_ }) } | Select-Object -Unique)

function Test-OldInstallPath([string]$path) {
    if (-not $path) { return $false }
    foreach ($k in $keep) { if ($path.StartsWith($k, [StringComparison]::OrdinalIgnoreCase)) { return $false } }
    foreach ($r in $roots) { if ($path.StartsWith($r, [StringComparison]::OrdinalIgnoreCase)) { return $true } }
    return $false
}

function Get-OldProcesses {
    @(Get-CimInstance -ClassName Win32_Process | Where-Object { Test-OldInstallPath $_.ExecutablePath })
}

switch ($Action) {
    'Stop' {
        foreach ($process in (Get-OldProcesses)) {
            Write-Output "stopping $($process.ProcessId) $($process.ExecutablePath)"
            Stop-Process -Id $process.ProcessId -Force
        }
        $deadline = (Get-Date).AddSeconds(15)
        while ((Get-OldProcesses).Count -gt 0 -and (Get-Date) -lt $deadline) { Start-Sleep -Milliseconds 250 }
    }
    'Shortcuts' {
        $shell = New-Object -ComObject WScript.Shell
        foreach ($place in ($Places -split ';')) {
            if (-not $place.Trim() -or -not (Test-Path -LiteralPath $place)) { continue }
            Get-ChildItem -LiteralPath $place -Recurse -File -Filter '*.lnk' | ForEach-Object {
                $target = $shell.CreateShortcut($_.FullName).TargetPath
                if (Test-OldInstallPath $target) {
                    Write-Output "removing $($_.FullName) -> $target"
                    Remove-Item -LiteralPath $_.FullName -Force
                    $parent = $_.Directory
                    if ($parent.FullName -ne (Rooted $place).TrimEnd('\') -and -not (Get-ChildItem -LiteralPath $parent.FullName -Force)) {
                        Remove-Item -LiteralPath $parent.FullName -Force
                    }
                }
            }
        }
    }
}
exit 0
