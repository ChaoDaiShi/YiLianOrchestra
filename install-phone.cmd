@echo off
setlocal
cd /d "%~dp0"
set "ADB=adb.exe"
set "PHONE_APK=releases\v0.7.1\YiLian-Orchestra-0.7.1-Phone.apk"
if defined ANDROID_HOME if exist "%ANDROID_HOME%\platform-tools\adb.exe" set "ADB=%ANDROID_HOME%\platform-tools\adb.exe"
if "%ADB%"=="adb.exe" if exist "%~d0\AndroidDev\Sdk\platform-tools\adb.exe" set "ADB=%~d0\AndroidDev\Sdk\platform-tools\adb.exe"
"%ADB%" -d get-state
if errorlevel 1 (
    echo Connect one physical Android phone with USB debugging authorized.
    exit /b 1
)
if not exist "%PHONE_APK%" (
    echo Missing phone APK: %PHONE_APK%
    exit /b 1
)
"%ADB%" -d reverse tcp:8176 tcp:8176
if errorlevel 1 exit /b 1
"%ADB%" -d install -r "%PHONE_APK%"
if errorlevel 1 exit /b 1
"%ADB%" -d shell am start -W -n com.yilian.orchestra/.MainActivity
exit /b %errorlevel%
