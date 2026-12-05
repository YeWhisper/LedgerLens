@echo off
setlocal
set "PS7=%ProgramFiles%\PowerShell\7\pwsh.exe"
if not exist "%PS7%" set "PS7=pwsh.exe"
"%PS7%" -NoLogo -NoProfile -File "%~dp0scripts\start-product.ps1" -ChooseRole
if errorlevel 1 pause
