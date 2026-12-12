Unicode true
RequestExecutionLevel user
ManifestDPIAware true
SetCompressor /SOLID lzma
!include "MUI2.nsh"
!include "LogicLib.nsh"
!include "x64.nsh"
!define APP "GlassSoul-PC"
!define TITLE "镜灵 PC"
!define UNKEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\GlassSoul-PC"
!define RUNKEY "Software\Microsoft\Windows\CurrentVersion\Run"
!define MUI_ICON "..\build\mirror.ico"
!define MUI_UNICON "..\build\mirror.ico"
Name "${TITLE} ${VERSION}"
OutFile "..\dist\GlassSoul-PC-Setup-x64.exe"
InstallDir "$LOCALAPPDATA\Programs\GlassSoul-PC"
VIProductVersion "${VERSION}.0"
VIAddVersionKey "ProductName" "GlassSoul 镜灵"
VIAddVersionKey "ProductVersion" "${VERSION}"
VIAddVersionKey "FileDescription" "镜灵 PC 安装程序"
VIAddVersionKey "FileVersion" "${VERSION}"
VIAddVersionKey "LegalCopyright" "GlassSoul"
!define MUI_WELCOMEPAGE_TITLE "安装镜灵 PC"
!define MUI_WELCOMEPAGE_TEXT "让小米 AI 眼镜和手机访问你授权的电脑资料。$\r$\n$\r$\n安装仅对当前 Windows 用户生效。升级前请在系统托盘退出旧版镜灵，原有配对和授权目录会保留。"
!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_COMPONENTS
!insertmacro MUI_PAGE_INSTFILES
!define MUI_FINISHPAGE_RUN "$INSTDIR\GlassSoul-PC.exe"
!define MUI_FINISHPAGE_RUN_TEXT "打开镜灵 PC"
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "SimpChinese"

Function .onInit
  ${IfNot} ${RunningX64}
    MessageBox MB_ICONSTOP "请使用 64 位 Windows 系统。" /SD IDOK
    Abort
  ${EndIf}
FunctionEnd

!macro CheckRunning
  retryCheck:
  IfFileExists "$INSTDIR\GlassSoul-PC.exe" 0 ready
  ClearErrors
  FileOpen $0 "$INSTDIR\GlassSoul-PC.exe" a
  IfErrors blocked
  FileClose $0
  Goto ready
  blocked:
    MessageBox MB_RETRYCANCEL|MB_ICONEXCLAMATION "请先从系统托盘退出镜灵 PC，再点重试。" /SD IDCANCEL IDRETRY retryCheck
    Abort
  ready:
!macroend

Section "镜灵 PC 主程序与开始菜单" Main
  SectionIn RO
  SetShellVarContext current
  !insertmacro CheckRunning
  SetOutPath "$INSTDIR"
  File /r "..\build\bundle\GlassSoul-PC\*"
  WriteUninstaller "$INSTDIR\Uninstall.exe"
  CreateShortcut "$SMPROGRAMS\镜灵 PC.lnk" "$INSTDIR\GlassSoul-PC.exe"
  WriteRegStr HKCU "${UNKEY}" "DisplayName" "GlassSoul 镜灵 PC"
  WriteRegStr HKCU "${UNKEY}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKCU "${UNKEY}" "Publisher" "GlassSoul"
  WriteRegStr HKCU "${UNKEY}" "InstallLocation" "$INSTDIR"
  WriteRegStr HKCU "${UNKEY}" "DisplayIcon" "$INSTDIR\GlassSoul-PC.exe"
  WriteRegStr HKCU "${UNKEY}" "UninstallString" '"$INSTDIR\Uninstall.exe"'
  WriteRegDWORD HKCU "${UNKEY}" "NoModify" 1
  WriteRegDWORD HKCU "${UNKEY}" "NoRepair" 1
SectionEnd

Section "创建桌面快捷方式" Shortcut
  CreateShortcut "$DESKTOP\镜灵 PC.lnk" "$INSTDIR\GlassSoul-PC.exe"
SectionEnd

!insertmacro MUI_FUNCTION_DESCRIPTION_BEGIN
  !insertmacro MUI_DESCRIPTION_TEXT ${Main} "安装到当前用户的应用目录，自带运行环境。"
  !insertmacro MUI_DESCRIPTION_TEXT ${Shortcut} "从桌面直接打开镜灵 PC。"
!insertmacro MUI_FUNCTION_DESCRIPTION_END

Section "Uninstall"
  SetShellVarContext current
  !insertmacro CheckRunning
  ReadRegStr $1 HKCU "${RUNKEY}" "GlassSoulLink"
  ${If} $1 == '"$INSTDIR\GlassSoul-PC.exe" --tray'
    DeleteRegValue HKCU "${RUNKEY}" "GlassSoulLink"
  ${EndIf}
  Delete "$DESKTOP\镜灵 PC.lnk"
  Delete "$SMPROGRAMS\镜灵 PC.lnk"
  DeleteRegKey HKCU "${UNKEY}"
  !include "..\build\files.nsh"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"
SectionEnd
