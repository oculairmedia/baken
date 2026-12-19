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

function ConvertTo-RootedDir([string]$path) {
    if (-not $path) { return $null }
    return $path.Trim().Trim('"').TrimEnd('\') + '\'
}

function Split-PathList([string]$list) {
    return @($list -split ';' | Where-Object { $_.Trim() })
}

function Get-ProgramsDir {
    return Join-Path $env:LOCALAPPDATA 'Programs'
}

# The directories that are never touched: Letta Code, the new Baken install and -NewDir.
function Get-KeptDirs([string]$newDir) {
    $programs = Get-ProgramsDir
    $keep = @((ConvertTo-RootedDir (Join-Path $programs 'letta-code')), (ConvertTo-RootedDir (Join-Path $programs 'baken')))
    if ($newDir) { $keep += ConvertTo-RootedDir $newDir }
    return $keep
}

function Test-StartsWithAny([string]$path, [string[]]$prefixes) {
    $match = $prefixes | Where-Object { $path.StartsWith($_, [StringComparison]::OrdinalIgnoreCase) }
    return [bool]$match
}

# The old install directories: -OldDirs plus the known names under Programs, minus the kept ones.
function Get-OldInstallDirs([string]$oldDirs, [string[]]$keep) {
    $programs = Get-ProgramsDir
    $native = Get-ChildItem -LiteralPath $programs -Directory -Filter 'Baken-native-*' | ForEach-Object { $_.FullName }
    $candidates = @(Split-PathList $oldDirs) + @('letta-desktop', 'meridian-desktop' | ForEach-Object { Join-Path $programs $_ }) + @($native)
    $roots = $candidates | ForEach-Object { ConvertTo-RootedDir $_ } | Where-Object { $_ -and -not ($keep -icontains $_) }
    return @($roots | Select-Object -Unique)
}

# True for a path inside an old install directory; the kept directories win.
function Test-OldInstallPath([string]$path, [string[]]$keep, [string[]]$roots) {
    if (-not $path) { return $false }
    if (Test-StartsWithAny $path $keep) { return $false }
    return Test-StartsWithAny $path $roots
}

function Get-OldInstallProcesses([string[]]$keep, [string[]]$roots) {
    return @(Get-CimInstance -ClassName Win32_Process | Where-Object { Test-OldInstallPath $_.ExecutablePath $keep $roots })
}

function Stop-OldInstallProcesses([string[]]$keep, [string[]]$roots) {
    foreach ($process in (Get-OldInstallProcesses $keep $roots)) {
        Write-Output "stopping $($process.ProcessId) $($process.ExecutablePath)"
        Stop-Process -Id $process.ProcessId -Force
    }
    $deadline = (Get-Date).AddSeconds(15)
    while ((Get-OldInstallProcesses $keep $roots).Count -gt 0 -and (Get-Date) -lt $deadline) {
        Start-Sleep -Milliseconds 250
    }
}

function Remove-EmptyShortcutDir([System.IO.DirectoryInfo]$dir, [string]$place) {
    if ($dir.FullName -eq (ConvertTo-RootedDir $place).TrimEnd('\')) { return }
    if (Get-ChildItem -LiteralPath $dir.FullName -Force) { return }
    Remove-Item -LiteralPath $dir.FullName -Force
}

function Remove-StaleShortcutsIn([string]$place, $shell, [string[]]$keep, [string[]]$roots) {
    if (-not (Test-Path -LiteralPath $place)) { return }
    $links = Get-ChildItem -LiteralPath $place -Recurse -File -Filter '*.lnk'
    foreach ($link in $links) {
        $target = $shell.CreateShortcut($link.FullName).TargetPath
        if (-not (Test-OldInstallPath $target $keep $roots)) { continue }
        Write-Output "removing $($link.FullName) -> $target"
        Remove-Item -LiteralPath $link.FullName -Force
        Remove-EmptyShortcutDir $link.Directory $place
    }
}

function Remove-StaleShortcuts([string]$places, [string[]]$keep, [string[]]$roots) {
    $shell = New-Object -ComObject WScript.Shell
    foreach ($place in (Split-PathList $places)) {
        Remove-StaleShortcutsIn $place $shell $keep $roots
    }
}

function Main {
    $keep = Get-KeptDirs $NewDir
    $roots = Get-OldInstallDirs $OldDirs $keep
    switch ($Action) {
        'Stop' { Stop-OldInstallProcesses $keep $roots }
        'Shortcuts' { Remove-StaleShortcuts $Places $keep $roots }
    }
}

Main
exit 0
