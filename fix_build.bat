@echo off
cd /d "%~dp0"
echo Stopping Gradle daemons ...
call gradlew.bat --stop >nul 2>&1
taskkill /F /IM aapt2.exe >nul 2>&1
echo Done. Now build again from Android Studio.
