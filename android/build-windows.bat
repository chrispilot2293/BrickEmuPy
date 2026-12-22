@echo off
setlocal
echo Launching BrickEmuPy Android one-click Windows build...
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0build-windows.ps1" %*
set EXIT_CODE=%ERRORLEVEL%
if %EXIT_CODE% NEQ 0 (
    echo.
    echo Build failed with exit code %EXIT_CODE%. Check the brickemupy_android_build_*.log file in this folder.
    pause
    exit /b %EXIT_CODE%
)
echo.
echo Build completed successfully! Look for BrickEmuPy-Android-signed.apk in this folder.
pause
