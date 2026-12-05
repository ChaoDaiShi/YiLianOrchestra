@echo off
setlocal
cd /d "%~dp0"
set "ADB=adb.exe"
if defined ANDROID_HOME if exist "%ANDROID_HOME%\platform-tools\adb.exe" set "ADB=%ANDROID_HOME%\platform-tools\adb.exe"
if exist "..\..\Sdk\platform-tools\adb.exe" set "ADB=%CD%\..\..\Sdk\platform-tools\adb.exe"
"%ADB%" -d get-state
if errorlevel 1 (
    echo Connect one physical Android phone with USB debugging authorized.
    exit /b 1
)
if not exist "releases\v0.7\YiLian-Orchestra-0.7.0-Phone.apk" (
    echo Missing phone APK in releases\v0.7.
    exit /b 1
)
"%ADB%" -d reverse tcp:8176 tcp:8176
if errorlevel 1 exit /b 1
"%ADB%" -d install -r "releases\v0.7\YiLian-Orchestra-0.7.0-Phone.apk"
if errorlevel 1 exit /b 1
"%ADB%" -d shell am start -W -n com.yilian.orchestra/.MainActivity
exit /b %errorlevel%
