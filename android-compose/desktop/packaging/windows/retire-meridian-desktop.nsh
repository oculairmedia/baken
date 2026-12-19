; The Baken NSIS installer retires the per-user installs its earlier names left behind.
;
; electron-builder keys an NSIS install by a GUID derived from Nucleus's packageName (appId
; "com.app.<packageName>", GUID uuid5 of it): HKCU\Software\<GUID> holds InstallLocation and the
; shortcut names, Uninstall\<GUID> the Apps entry, and its old-version uninstall only looks there. The
; install directory is %LOCALAPPDATA%\Programs\<npm name>: packageName was "Letta Desktop", then
; "Meridian Desktop" (through 0.31), whose native builds installed as Programs\letta-desktop with
; letta-desktop.exe; it is now "Baken" (Programs\baken). The new installer cannot see those installs and
; would leave them, their shortcuts and their Apps entries beside Baken. This step finds each through its
; own GUID, stops everything running from it (retire-old-installs.ps1, scoped to the old directories, with
; a by-name taskkill fallback), runs its uninstaller silently with a timeout, deletes what is left, then
; removes every Start Menu or Desktop shortcut pointing into an old install, whatever its name. App data
; lives under ~/.letta-mobile, outside every install directory, and is kept. Every wait is bounded, so the
; installer always exits. MSI installs need none of this: the MSI's UpgradeCode never changed.
;
; Setting nsis.includeScript replaces the include Nucleus would generate, so this script also registers
; the baken:// URL handler (removing it on a real uninstall) and keeps the AOT cache's timestamp pinning
; (nucleusPinAotJarTimestamps, which Nucleus always defines).

!define BAKEN_LETTA_DESKTOP_GUID "bb124c75-2e11-580c-aebd-1e8abbf0d88b" ; uuid5(electron-builder NS, "com.app.Letta Desktop")
!define BAKEN_MERIDIAN_DESKTOP_GUID "e57a80aa-1fb8-551c-96f4-c79cf4b5c2d6" ; uuid5(electron-builder NS, "com.app.Meridian Desktop")
; Upper bounds of every external step (ms). nsExec terminates a step that runs past its timeout.
!define BAKEN_POWERSHELL_TIMEOUT 60000
!define BAKEN_TASKKILL_TIMEOUT 15000
!define BAKEN_UNINSTALL_TIMEOUT 120000
; Where retire-old-installs.ps1 sits beside this file, fixed when the include is read.
!define BAKEN_RETIRE_DIR "${__FILEDIR__}"

Var bakenRetiredAny
Var bakenOldDirs
Var bakenStoppedCurrent

!macro bakenRetirePs ACTION
  nsExec::Exec /TIMEOUT=${BAKEN_POWERSHELL_TIMEOUT} `"$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -NonInteractive -ExecutionPolicy Bypass -File "$PLUGINSDIR\retire-old-installs.ps1" -Action ${ACTION} -OldDirs "$bakenOldDirs" -NewDir "$INSTDIR" -Places "$SMPROGRAMS;$DESKTOP"`
  Pop $R9
  DetailPrint "retire-old-installs ${ACTION}: $R9"
!macroend

; By-name fallback for when PowerShell cannot run. Never /T: during an in-app update the installer itself
; descends from the old app. Not baken.exe: the path-scoped stop handles an old baken build, and the name
; alone would also match the new install.
!macro bakenTaskkill EXE
  nsExec::Exec /TIMEOUT=${BAKEN_TASKKILL_TIMEOUT} `"$SYSDIR\taskkill.exe" /F /IM "${EXE}"`
  Pop $R9
!macroend

; Records the install keyed by GUID, if any, in $bakenOldDirs.
!macro bakenFindInstall GUID
  ReadRegStr $R8 HKCU "Software\${GUID}" "InstallLocation"
  ReadRegStr $R7 HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\${GUID}" "UninstallString"
  ${if} $R8 != ""
  ${orIf} $R7 != ""
    StrCpy $bakenRetiredAny "1"
    ${if} $R8 != ""
      StrCpy $bakenOldDirs "$bakenOldDirs$R8;"
    ${endif}
  ${endif}
!macroend

; Uninstalls and removes the install keyed by GUID. Its processes are already stopped.
!macro bakenRetireInstall GUID
  ReadRegStr $R8 HKCU "Software\${GUID}" "InstallLocation"
  ReadRegStr $R7 HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\${GUID}" "UninstallString"
  ReadRegStr $R5 HKCU "Software\${GUID}" "ShortcutName"
  ReadRegStr $R4 HKCU "Software\${GUID}" "MenuDirectory"
  ; UninstallString is `"<dir>\Uninstall <product>.exe" /currentuser`: take the quoted path.
  !insertmacro GetInQuotes $R7 "$R7"
  ${if} $R8 != ""
  ${andIf} $R7 != ""
  ${andIf} ${FileExists} "$R7"
    DetailPrint "Uninstalling the previous install in $R8"
    ; As electron-builder's uninstallOldVersion (a copy outside the directory, _?= so it runs in place and
    ; the wait covers it), but bounded: a stuck uninstaller is terminated and the folder deleted below.
    ; --updated keeps app data and the baken:// key; --keep-shortcuts keeps a same-named new shortcut.
    CopyFiles /SILENT "$R7" "$PLUGINSDIR\retire-old-uninstaller.exe"
    nsExec::Exec /TIMEOUT=${BAKEN_UNINSTALL_TIMEOUT} `"$PLUGINSDIR\retire-old-uninstaller.exe" /S /KEEP_APP_DATA /currentuser --updated --keep-shortcuts _?=$R8`
    Pop $R9
    DetailPrint "Old uninstaller: $R9"
    Delete "$PLUGINSDIR\retire-old-uninstaller.exe"
  ${endif}
  ; Whatever the uninstaller left, but only an install under Programs and never the new one.
  ${if} $R8 != ""
  ${andIf} $R8 != $INSTDIR
    StrLen $R9 "$LOCALAPPDATA\Programs\"
    StrCpy $R9 $R8 $R9
    ${if} $R9 == "$LOCALAPPDATA\Programs\"
      RMDir /r "$R8"
    ${endif}
  ${endif}
  ; The old shortcuts by their recorded names, unless the new install just wrote the same path.
  ${if} $R5 != ""
    StrCpy $R9 "$DESKTOP\$R5.lnk"
    ${if} $R9 != $newDesktopLink
      Delete "$R9"
    ${endif}
    ${if} $R4 != ""
      StrCpy $R9 "$SMPROGRAMS\$R4\$R5.lnk"
    ${else}
      StrCpy $R9 "$SMPROGRAMS\$R5.lnk"
    ${endif}
    ${if} $R9 != $newStartMenuLink
      Delete "$R9"
      ${if} $R4 != ""
        RMDir "$SMPROGRAMS\$R4"
      ${endif}
    ${endif}
  ${endif}
  DeleteRegKey HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\${GUID}"
  DeleteRegKey HKCU "Software\${GUID}"
!macroend

!macro bakenRetireOldInstalls
  Push $R4
  Push $R5
  Push $R7
  Push $R8
  Push $R9
  StrCpy $bakenRetiredAny "0"
  StrCpy $bakenOldDirs ""
  File "/oname=$PLUGINSDIR\retire-old-installs.ps1" "${BAKEN_RETIRE_DIR}\retire-old-installs.ps1"
  ; An old install's in-app updater runs this installer as a "hot update" (NUCLEUS_HOT_UPDATE=1), which
  ; the old uninstaller would inherit and then keep its files. Retiring it must remove them.
  System::Call 'Kernel32::SetEnvironmentVariable(t "NUCLEUS_HOT_UPDATE", p 0)'
  !insertmacro bakenFindInstall "${BAKEN_MERIDIAN_DESKTOP_GUID}"
  !insertmacro bakenFindInstall "${BAKEN_LETTA_DESKTOP_GUID}"
  ${if} $bakenRetiredAny == "1"
    ; Stop the old app first (in any session): a running copy keeps its files in use, and its uninstaller
    ; would wait on it.
    !insertmacro bakenRetirePs Stop
    !insertmacro bakenTaskkill "letta-desktop.exe"
    !insertmacro bakenTaskkill "Letta Desktop.exe"
    !insertmacro bakenTaskkill "Meridian Desktop.exe"
    Sleep 500
    !insertmacro bakenRetireInstall "${BAKEN_MERIDIAN_DESKTOP_GUID}"
    !insertmacro bakenRetireInstall "${BAKEN_LETTA_DESKTOP_GUID}"
  ${endif}
  ; Any shortcut into an old install directory, whatever it is called, including ones an earlier
  ; uninstall left behind.
  !insertmacro bakenRetirePs Shortcuts
  ; Baken answers baken:// only.
  DeleteRegKey HKCU "Software\Classes\meridian"
  Pop $R9
  Pop $R8
  Pop $R7
  Pop $R5
  Pop $R4
!macroend

!macro customInit
  Push $R0
  Push $R9
  StrCpy $bakenStoppedCurrent "0"
  ReadEnvStr $R0 NUCLEUS_HOT_UPDATE
  ; Stop a running baken.exe inside $INSTDIR before overwriting files on a non-hot-update upgrade.
  ; Scoped strictly to $INSTDIR (never a global taskkill on baken.exe) with a bounded wait.
  ${if} $R0 != "1"
    InitPluginsDir
    File "/oname=$PLUGINSDIR\retire-old-installs.ps1" "${BAKEN_RETIRE_DIR}\retire-old-installs.ps1"
    Delete "$PLUGINSDIR\baken-stopped.flag"
    nsExec::Exec /TIMEOUT=${BAKEN_POWERSHELL_TIMEOUT} `"$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -NonInteractive -ExecutionPolicy Bypass -File "$PLUGINSDIR\retire-old-installs.ps1" -Action StopCurrent -NewDir "$INSTDIR" -StoppedMarker "$PLUGINSDIR\baken-stopped.flag"`
    Pop $R9
    DetailPrint "retire-old-installs StopCurrent: $R9"
    ${if} ${FileExists} "$PLUGINSDIR\baken-stopped.flag"
      StrCpy $bakenStoppedCurrent "1"
      Delete "$PLUGINSDIR\baken-stopped.flag"
    ${endif}
  ${endif}
  Pop $R9
  Pop $R0
!macroend

!macro customInstall
  !insertmacro nucleusPinAotJarTimestamps
  !insertmacro bakenRetireOldInstalls
  DetailPrint "Registering baken:// URL handler"
  DeleteRegKey SHELL_CONTEXT "Software\Classes\baken"
  WriteRegStr SHELL_CONTEXT "Software\Classes\baken" "" "URL:Baken"
  WriteRegStr SHELL_CONTEXT "Software\Classes\baken" "URL Protocol" ""
  WriteRegStr SHELL_CONTEXT "Software\Classes\baken\DefaultIcon" "" "$INSTDIR\${APP_EXECUTABLE_FILENAME},0"
  WriteRegStr SHELL_CONTEXT "Software\Classes\baken\shell\open\command" "" '"$INSTDIR\${APP_EXECUTABLE_FILENAME}" "%1"'
  ; The old app's updater ran this silently and will relaunch the launcher it knew, which is gone: start
  ; Baken in its place. On a silent Baken-to-Baken upgrade where a running Baken in $INSTDIR was stopped,
  ; relaunch the upgraded Baken too. An interactive install already offers to run it.
  ${if} $bakenRetiredAny == "1"
  ${andIf} ${Silent}
  ${andIf} ${isUpdated}
    Exec '"$INSTDIR\${APP_EXECUTABLE_FILENAME}"'
  ${elseIf} $bakenStoppedCurrent == "1"
  ${andIf} ${Silent}
    Exec '"$INSTDIR\${APP_EXECUTABLE_FILENAME}"'
  ${endif}
!macroend

!macro customUnInstall
  ; Guard against auto-update: the new installer runs before the old uninstaller.
  ${ifNot} ${isUpdated}
    DeleteRegKey SHELL_CONTEXT "Software\Classes\baken"
  ${endIf}
!macroend
