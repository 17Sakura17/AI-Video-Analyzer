@echo off
setlocal
pushd "%~dp0" || exit /b 1
choice /C YN /N /M "Stop AI-Video-Analyzer now? Wait for uploads and analysis to finish first. [Y/N] "
if not "%errorlevel%"=="1" exit /b 0
powershell.exe -NoProfile -ExecutionPolicy Bypass -File ".\scripts\windows-local.ps1" stop
if errorlevel 1 (
  echo Stop failed. Check the messages above.
  pause
  popd
  exit /b 1
)
popd
