Unicode true
!include "MUI2.nsh"
!ifndef VERSION
  !define VERSION "0.0.0"
!endif
!ifndef STAGE
  !define STAGE "..\..\build\package\burrowin-v${VERSION}-win64"
!endif
!define APP_NAME "burrowin"
!define APP_EXE "burrowin.exe"
!define UNINST_KEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\burrowin"

Name "burrowin ${VERSION}"
Caption "burrowin ${VERSION} 安装"
OutFile "..\..\dist\burrowin-v${VERSION}-win64-setup.exe"
InstallDir "$LOCALAPPDATA\Programs\burrowin"
InstallDirRegKey HKCU "${UNINST_KEY}" "InstallLocation"
RequestExecutionLevel user
SetCompressor /SOLID lzma

!define MUI_ICON "..\..\assets\icons\burrowin.ico"
!define MUI_UNICON "..\..\assets\icons\burrowin.ico"
!define MUI_ABORTWARNING
!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "SimpChinese"

VIProductVersion "${VERSION}.0"
VIAddVersionKey "ProductName" "burrowin"
VIAddVersionKey "FileDescription" "burrowin 端到端加密桌面聊天"
VIAddVersionKey "FileVersion" "${VERSION}"
VIAddVersionKey "ProductVersion" "${VERSION}"
VIAddVersionKey "CompanyName" "Burrow"
VIAddVersionKey "LegalCopyright" "GPL-3.0"

Section "burrowin" SecMain
  SetOutPath "$INSTDIR"
  File /r "${STAGE}\*.*"
  WriteUninstaller "$INSTDIR\uninstall.exe"
  CreateDirectory "$SMPROGRAMS\burrowin"
  CreateShortCut "$SMPROGRAMS\burrowin\burrowin.lnk" "$INSTDIR\burrowin.exe"
  CreateShortCut "$SMPROGRAMS\burrowin\卸载 burrowin.lnk" "$INSTDIR\uninstall.exe"
  CreateShortCut "$DESKTOP\burrowin.lnk" "$INSTDIR\burrowin.exe"
  WriteRegStr HKCU "${UNINST_KEY}" "DisplayName" "burrowin"
  WriteRegStr HKCU "${UNINST_KEY}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKCU "${UNINST_KEY}" "Publisher" "Burrow"
  WriteRegStr HKCU "${UNINST_KEY}" "InstallLocation" "$INSTDIR"
  WriteRegStr HKCU "${UNINST_KEY}" "UninstallString" "$INSTDIR\uninstall.exe"
  WriteRegStr HKCU "${UNINST_KEY}" "DisplayIcon" "$INSTDIR\burrowin.exe"
  WriteRegDWORD HKCU "${UNINST_KEY}" "NoModify" 1
  WriteRegDWORD HKCU "${UNINST_KEY}" "NoRepair" 1
SectionEnd

Section "Uninstall"
  Delete "$DESKTOP\burrowin.lnk"
  RMDir /r "$SMPROGRAMS\burrowin"
  RMDir /r "$INSTDIR"
  DeleteRegKey HKCU "${UNINST_KEY}"
  ; 用户身份、聊天记录和 outbox 位于 %APPDATA%\burrowin，卸载时保留。
SectionEnd
