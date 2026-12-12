@echo off
chcp 65001 >nul
setlocal
set "LAUNCHER=%~dp0manga_translator\launch.ps1"
if not exist "%LAUNCHER%" set "LAUNCHER=%~dp0launch.ps1"
powershell -NoProfile -ExecutionPolicy Bypass -File "%LAUNCHER%"
pause