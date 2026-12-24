@echo off
chcp 65001 >nul
cd /d "%~dp0"

echo [1/5] kill aapt2.exe ...
taskkill /F /IM aapt2.exe >nul 2>&1
if errorlevel 1 (
    echo       no aapt2 process found
) else (
    echo       aapt2 killed
)

echo [2/5] gradlew clean ...
call gradlew.bat clean
if errorlevel 1 goto :failed

echo [3/5] assembleFullRelease ...
call gradlew.bat assembleFullRelease
if errorlevel 1 goto :failed

echo [4/5] assembleX86Release ...
call gradlew.bat assembleX86Release
if errorlevel 1 goto :failed

echo [5/5] assembleArm7Release ...
call gradlew.bat assembleArm7Release
if errorlevel 1 goto :failed

echo.
echo BUILD OK, apk in app\release
exit /b 0

:failed
echo.
echo BUILD FAILED
exit /b 1
