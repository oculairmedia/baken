; The Baken NSIS installer retires the per-user installs its earlier names left behind.
;
; electron-builder keys an NSIS install by a GUID derived from Nucleus's packageName (appId
; "com.app.<packageName>", GUID uuid5 of it): HKCU\Software\<GUID> holds InstallLocation and the
; shortcut names, Uninstall\<GUID> the Apps entry, and its old-version uninstall only looks there. The
; install directory is %LOCALAPPDATA%\Programs\<npm name of packageName>. packageName was "Letta Desktop"
; (Programs\letta-desktop), then "Meridian Desktop" (Programs\meridian-desktop, through 0.31), and is now
; "Baken" (Programs\baken), so the new installer cannot see either old install and would leave it, its
; shortcuts and its Apps entry beside Baken. This step finds each through its own GUID, stops it, runs its
; uninstaller silently the way electron-builder runs an old version's (app data is kept: it lives under
; ~/.letta-mobile, outside every install directory) and removes whatever is left. MSI installs need none of
; this: the MSI's UpgradeCode never changed, so Windows Installer upgrades them in place.
;
; Setting nsis.includeScript replaces the include Nucleus would generate, so this script also registers
; the baken:// URL handler (removing it on a real uninstall) and keeps the AOT cache's timestamp pinning
; (nucleusPinAotJarTimestamps, which Nucleus always defines).

!define BAKEN_LETTA_DESKTOP_GUID "bb124c75-2e11-580c-aebd-1e8abbf0d88b" ; uuid5(electron-builder NS, "com.app.Letta Desktop")
!define BAKEN_MERIDIAN_DESKTOP_GUID "e57a80aa-1fb8-551c-96f4-c79cf4b5c2d6" ; uuid5(electron-builder NS, "com.app.Meridian Desktop")

Var bakenRetiredAny

; Removes the install keyed by GUID whose launcher is NAME.exe. Runs inside the install section, after the
; new shortcuts exist: the old uninstaller keeps shortcuts (an old one may have the very name of a new one)
; and this macro deletes the old ones that are not also the new ones.
!macro bakenRetireInstall GUID NAME
  Push $R4
  Push $R5
  Push $R7
  Push $R8
  Push $R9
  ReadRegStr $R8 HKCU "Software\${GUID}" "InstallLocation"
  ReadRegStr $R7 HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\${GUID}" "UninstallString"
  ReadRegStr $R5 HKCU "Software\${GUID}" "ShortcutName"
  ReadRegStr $R4 HKCU "Software\${GUID}" "MenuDirectory"
  ${if} $R8 != ""
  ${orIf} $R7 != ""
    StrCpy $bakenRetiredAny "1"
    DetailPrint "Removing the previous ${NAME} install"
    ; The old app holds its files open: ask it to quit, then stop it.
    nsExec::Exec `"$SYSDIR\taskkill.exe" /IM "${NAME}.exe"`
    Pop $R9
    Sleep 1500
    nsExec::Exec `"$SYSDIR\taskkill.exe" /F /IM "${NAME}.exe"`
    Pop $R9
  ${endif}
  ; UninstallString is `"<dir>\Uninstall <product>.exe" /currentuser`: take the quoted path.
  !insertmacro GetInQuotes $R7 "$R7"
  ${if} $R8 != ""
  ${andIf} $R7 != ""
  ${andIf} ${FileExists} "$R7"
    ; As electron-builder's uninstallOldVersion: a copy outside the directory, _?= so ExecWait waits.
    ; --updated keeps app data and the baken:// key; --keep-shortcuts keeps a same-named new shortcut.
    CopyFiles /SILENT "$R7" "$PLUGINSDIR\retire-old-uninstaller.exe"
    ExecWait '"$PLUGINSDIR\retire-old-uninstaller.exe" /S /KEEP_APP_DATA /currentuser --updated --keep-shortcuts _?=$R8' $R9
    DetailPrint "${NAME} uninstaller exited with $R9"
    Delete "$PLUGINSDIR\retire-old-uninstaller.exe"
  ${endif}
  ; Whatever the uninstaller left (it cannot delete itself under _?=), but only an install under Programs.
  ${if} $R8 != ""
    StrLen $R9 "$LOCALAPPDATA\Programs\"
    StrCpy $R9 $R8 $R9
    ${if} $R9 == "$LOCALAPPDATA\Programs\"
      RMDir /r "$R8"
    ${endif}
  ${endif}
  ; The old shortcuts, unless the new install just wrote the same path.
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
  Pop $R9
  Pop $R8
  Pop $R7
  Pop $R5
  Pop $R4
!macroend

!macro bakenRetireOldInstalls
  StrCpy $bakenRetiredAny "0"
  ; An old install's in-app updater runs this installer as a "hot update" (NUCLEUS_HOT_UPDATE=1), which
  ; the old uninstaller would inherit and then keep its files. Retiring it must remove them.
  System::Call 'Kernel32::SetEnvironmentVariable(t "NUCLEUS_HOT_UPDATE", p 0)'
  !insertmacro bakenRetireInstall "${BAKEN_MERIDIAN_DESKTOP_GUID}" "Meridian Desktop"
  !insertmacro bakenRetireInstall "${BAKEN_LETTA_DESKTOP_GUID}" "Letta Desktop"
  ; Baken answers baken:// only.
  DeleteRegKey HKCU "Software\Classes\meridian"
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
  ; Baken in its place. An interactive install already offers to run it.
  ${if} $bakenRetiredAny == "1"
  ${andIf} ${Silent}
  ${andIf} ${isUpdated}
    Exec '"$INSTDIR\${APP_EXECUTABLE_FILENAME}"'
  ${endif}
!macroend

!macro customUnInstall
  ; Guard against auto-update: the new installer runs before the old uninstaller.
  ${ifNot} ${isUpdated}
    DeleteRegKey SHELL_CONTEXT "Software\Classes\baken"
  ${endIf}
!macroend
