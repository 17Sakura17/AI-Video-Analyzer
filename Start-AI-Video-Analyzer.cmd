@echo off
setlocal
pushd "%~dp0" || exit /b 1
powershell.exe -NoProfile -ExecutionPolicy Bypass -File ".\scripts\windows-local.ps1" start
if errorlevel 1 (
  echo Start failed. Check Docker Desktop and the messages above.
  pause
  popd
  exit /b 1
)
echo Ready at http://127.0.0.1:5173/
start "" "http://127.0.0.1:5173/"
popd
