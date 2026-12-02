@echo off
setlocal EnableExtensions
chcp 65001 >nul
title Camera Pro - Debug APK Build

set "REQUIRED_GRADLE=8.11.1"
set "GRADLE_HOME_LOCAL=%USERPROFILE%\.gradle\manual\gradle-%REQUIRED_GRADLE%"
set "GRADLE_EXE=%GRADLE_HOME_LOCAL%\bin\gradle.bat"
set "DIST_ZIP=%TEMP%\gradle-%REQUIRED_GRADLE%-bin.zip"
set "DIST_URL=https://services.gradle.org/distributions/gradle-%REQUIRED_GRADLE%-bin.zip"
set "REQUIRED_PLATFORM=android-36"

echo.
echo  ================================================
echo       CAMERA PRO - DEBUG APK BUILD
echo  ================================================
echo.

cd /d "%~dp0"
if errorlevel 1 goto :fatal

if not exist "settings.gradle" if not exist "settings.gradle.kts" goto :project_not_found
if not exist "app\build.gradle" if not exist "app\build.gradle.kts" goto :app_not_found

where java >nul 2>&1
if errorlevel 1 goto :java_not_found
echo [INFO] Java detected:
java -version
echo.

REM Individua Android SDK da variabili ambiente o percorso standard.
set "ANDROID_SDK="
if defined ANDROID_HOME if exist "%ANDROID_HOME%\platforms" set "ANDROID_SDK=%ANDROID_HOME%"
if not defined ANDROID_SDK if defined ANDROID_SDK_ROOT if exist "%ANDROID_SDK_ROOT%\platforms" set "ANDROID_SDK=%ANDROID_SDK_ROOT%"
if not defined ANDROID_SDK if defined LOCALAPPDATA if exist "%LOCALAPPDATA%\Android\Sdk\platforms" set "ANDROID_SDK=%LOCALAPPDATA%\Android\Sdk"
if not defined ANDROID_SDK if exist "%USERPROFILE%\AppData\Local\Android\Sdk\platforms" set "ANDROID_SDK=%USERPROFILE%\AppData\Local\Android\Sdk"

if not defined ANDROID_SDK goto :sdk_not_found

set "ANDROID_HOME=%ANDROID_SDK%"
set "ANDROID_SDK_ROOT=%ANDROID_SDK%"
echo [INFO] Android SDK: %ANDROID_SDK%

if exist "%ANDROID_SDK%\platforms\%REQUIRED_PLATFORM%\android.jar" goto :sdk_platform_ready

echo.
echo [INFO] Android SDK Platform 36 is missing. Looking for sdkmanager with PowerShell...
powershell -NoProfile -ExecutionPolicy Bypass -Command "$ErrorActionPreference='Stop'; $root=$env:ANDROID_SDK_ROOT; $sm=Join-Path $root 'cmdline-tools\latest\bin\sdkmanager.bat'; if (!(Test-Path -LiteralPath $sm)) { $found=Get-ChildItem -LiteralPath (Join-Path $root 'cmdline-tools') -Filter 'sdkmanager.bat' -File -Recurse -ErrorAction SilentlyContinue | Select-Object -First 1; if ($found) { $sm=$found.FullName } }; if (!(Test-Path -LiteralPath $sm)) { Write-Host '[ERROR] sdkmanager.bat not found.'; exit 20 }; Write-Host ('[INFO] sdkmanager: ' + $sm); & $sm ('--sdk_root=' + $root) 'platforms;android-36' 'platform-tools'; exit $LASTEXITCODE"
set "SDKMANAGER_EXIT=%ERRORLEVEL%"
if not "%SDKMANAGER_EXIT%"=="0" goto :sdk_install_failed
if not exist "%ANDROID_SDK%\platforms\%REQUIRED_PLATFORM%\android.jar" goto :sdk_still_missing

:sdk_platform_ready
REM local.properties: gli slash normali evitano escaping errato delle backslash.
set "SDK_FOR_PROPERTIES=%ANDROID_SDK:\=/%"
>local.properties echo sdk.dir=%SDK_FOR_PROPERTIES%
echo [INFO] local.properties configured.

REM Download Gradle 8.11.1 into the user folder if it does not exist.
if exist "%GRADLE_EXE%" goto :gradle_ready

echo.
echo [INFO] Gradle %REQUIRED_GRADLE% not found. Downloading...
if not exist "%USERPROFILE%\.gradle\manual" mkdir "%USERPROFILE%\.gradle\manual"
powershell -NoProfile -ExecutionPolicy Bypass -Command "$ErrorActionPreference='Stop'; Invoke-WebRequest -Uri '%DIST_URL%' -OutFile '%DIST_ZIP%'"
if errorlevel 1 goto :gradle_download_failed

echo [INFO] Extracting Gradle...
powershell -NoProfile -ExecutionPolicy Bypass -Command "$ErrorActionPreference='Stop'; Expand-Archive -LiteralPath '%DIST_ZIP%' -DestinationPath '%USERPROFILE%\.gradle\manual' -Force"
if errorlevel 1 goto :gradle_extract_failed
if not exist "%GRADLE_EXE%" goto :gradle_exe_missing

:gradle_ready
echo.
echo [INFO] Gradle selected:
call "%GRADLE_EXE%" --version
if errorlevel 1 goto :gradle_failed

echo.
echo [INFO] Cleaning previous build...
call "%GRADLE_EXE%" --no-daemon clean
if errorlevel 1 goto :build_failed

echo.
echo [INFO] Building debug APK...
call "%GRADLE_EXE%" --no-daemon assembleDebug
if errorlevel 1 goto :build_failed

set "APK_PATH=%CD%\app\build\outputs\apk\debug\app-debug.apk"
if not exist "%APK_PATH%" goto :apk_missing

echo.
echo  ================================================
echo       BUILD COMPLETED SUCCESSFULLY!
echo  ================================================
echo.
echo APK created:
echo %APK_PATH%
echo.
explorer /select,"%APK_PATH%"
pause
exit /b 0

:project_not_found
echo [ERROR] settings.gradle not found. Put this BAT file in the project root folder.
goto :fatal
:app_not_found
echo [ERROR] app\build.gradle not found.
goto :fatal
:java_not_found
echo [ERROR] Java not found in PATH. Install JDK 17 or newer.
goto :fatal
:sdk_not_found
echo [ERROR] Android SDK not found.
echo Standard path checked: %%LOCALAPPDATA%%\Android\Sdk
echo Install the Android SDK from Android Studio - More Actions - SDK Manager.
goto :fatal
:sdk_install_failed
echo [ERROR] sdkmanager could not install Android SDK Platform 36.
echo Check your internet connection and the Android SDK licenses.
echo Alternatively, install "Android SDK Platform 36" from Android Studio - SDK Manager.
goto :fatal
:sdk_still_missing
echo [ERROR] Installation finished but android-36\android.jar is missing.
echo Open Android Studio - SDK Manager and check Android SDK Platform 36.
goto :fatal
:gradle_download_failed
echo [ERROR] Gradle download failed.
goto :fatal
:gradle_extract_failed
echo [ERROR] Gradle extraction failed.
goto :fatal
:gradle_exe_missing
echo [ERROR] Gradle %REQUIRED_GRADLE% executable not found after extraction.
goto :fatal
:gradle_failed
echo [ERROR] Gradle %REQUIRED_GRADLE% does not start correctly.
goto :fatal
:build_failed
echo.
echo [ERROR] Build failed. Read the Gradle message above.
echo SDK: %ANDROID_SDK%
echo Gradle: %REQUIRED_GRADLE%
goto :fatal
:apk_missing
echo [ERROR] Build finished but the APK was not found at the expected path.
goto :fatal
:fatal
echo.
echo [OPERATION ABORTED]
pause
exit /b 1
