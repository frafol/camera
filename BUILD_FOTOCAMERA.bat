@echo off
setlocal EnableExtensions
chcp 65001 >nul
title Fotocamera - Build APK Debug

set "REQUIRED_GRADLE=8.11.1"
set "GRADLE_HOME_LOCAL=%USERPROFILE%\.gradle\manual\gradle-%REQUIRED_GRADLE%"
set "GRADLE_EXE=%GRADLE_HOME_LOCAL%\bin\gradle.bat"
set "DIST_ZIP=%TEMP%\gradle-%REQUIRED_GRADLE%-bin.zip"
set "DIST_URL=https://services.gradle.org/distributions/gradle-%REQUIRED_GRADLE%-bin.zip"
set "REQUIRED_PLATFORM=android-36"

echo.
echo  ================================================
echo       FOTOCAMERA - BUILD APK DEBUG
echo  ================================================
echo.

cd /d "%~dp0"
if errorlevel 1 goto :fatal

if not exist "settings.gradle" if not exist "settings.gradle.kts" goto :project_not_found
if not exist "app\build.gradle" if not exist "app\build.gradle.kts" goto :app_not_found

where java >nul 2>&1
if errorlevel 1 goto :java_not_found
echo [INFO] Java rilevato:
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
echo [INFO] Android SDK Platform 36 mancante. Cerco sdkmanager con PowerShell...
powershell -NoProfile -ExecutionPolicy Bypass -Command "$ErrorActionPreference='Stop'; $root=$env:ANDROID_SDK_ROOT; $sm=Join-Path $root 'cmdline-tools\latest\bin\sdkmanager.bat'; if (!(Test-Path -LiteralPath $sm)) { $found=Get-ChildItem -LiteralPath (Join-Path $root 'cmdline-tools') -Filter 'sdkmanager.bat' -File -Recurse -ErrorAction SilentlyContinue | Select-Object -First 1; if ($found) { $sm=$found.FullName } }; if (!(Test-Path -LiteralPath $sm)) { Write-Host '[ERRORE] sdkmanager.bat non trovato.'; exit 20 }; Write-Host ('[INFO] sdkmanager: ' + $sm); & $sm ('--sdk_root=' + $root) 'platforms;android-36' 'platform-tools'; exit $LASTEXITCODE"
set "SDKMANAGER_EXIT=%ERRORLEVEL%"
if not "%SDKMANAGER_EXIT%"=="0" goto :sdk_install_failed
if not exist "%ANDROID_SDK%\platforms\%REQUIRED_PLATFORM%\android.jar" goto :sdk_still_missing

:sdk_platform_ready
REM local.properties: gli slash normali evitano escaping errato delle backslash.
set "SDK_FOR_PROPERTIES=%ANDROID_SDK:\=/%"
>local.properties echo sdk.dir=%SDK_FOR_PROPERTIES%
echo [INFO] local.properties configurato.

REM Scarica Gradle 8.11.1 nella cartella utente se non esiste.
if exist "%GRADLE_EXE%" goto :gradle_ready

echo.
echo [INFO] Gradle %REQUIRED_GRADLE% non presente. Download...
if not exist "%USERPROFILE%\.gradle\manual" mkdir "%USERPROFILE%\.gradle\manual"
powershell -NoProfile -ExecutionPolicy Bypass -Command "$ErrorActionPreference='Stop'; Invoke-WebRequest -Uri '%DIST_URL%' -OutFile '%DIST_ZIP%'"
if errorlevel 1 goto :gradle_download_failed

echo [INFO] Estrazione Gradle...
powershell -NoProfile -ExecutionPolicy Bypass -Command "$ErrorActionPreference='Stop'; Expand-Archive -LiteralPath '%DIST_ZIP%' -DestinationPath '%USERPROFILE%\.gradle\manual' -Force"
if errorlevel 1 goto :gradle_extract_failed
if not exist "%GRADLE_EXE%" goto :gradle_exe_missing

:gradle_ready
echo.
echo [INFO] Gradle selezionato:
call "%GRADLE_EXE%" --version
if errorlevel 1 goto :gradle_failed

echo.
echo [INFO] Pulizia build precedente...
call "%GRADLE_EXE%" --no-daemon clean
if errorlevel 1 goto :build_failed

echo.
echo [INFO] Compilazione APK debug...
call "%GRADLE_EXE%" --no-daemon assembleDebug
if errorlevel 1 goto :build_failed

set "APK_PATH=%CD%\app\build\outputs\apk\debug\app-debug.apk"
if not exist "%APK_PATH%" goto :apk_missing

echo.
echo  ================================================
echo       BUILD COMPLETATA CON SUCCESSO!
echo  ================================================
echo.
echo APK creato:
echo %APK_PATH%
echo.
explorer /select,"%APK_PATH%"
pause
exit /b 0

:project_not_found
echo [ERRORE] settings.gradle non trovato. Metti il BAT nella cartella principale del progetto.
goto :fatal
:app_not_found
echo [ERRORE] app\build.gradle non trovato.
goto :fatal
:java_not_found
echo [ERRORE] Java non trovato nel PATH. Installa JDK 17 o superiore.
goto :fatal
:sdk_not_found
echo [ERRORE] Android SDK non trovato.
echo Percorso standard controllato: %%LOCALAPPDATA%%\Android\Sdk
echo Installa Android SDK da Android Studio - More Actions - SDK Manager.
goto :fatal
:sdk_install_failed
echo [ERRORE] sdkmanager non e' riuscito a installare Android SDK Platform 36.
echo Controlla la connessione Internet e le licenze Android SDK.
echo In alternativa installa "Android SDK Platform 36" da Android Studio - SDK Manager.
goto :fatal
:sdk_still_missing
echo [ERRORE] Installazione terminata ma android-36\android.jar non e' presente.
echo Apri Android Studio - SDK Manager e verifica Android SDK Platform 36.
goto :fatal
:gradle_download_failed
echo [ERRORE] Download Gradle non riuscito.
goto :fatal
:gradle_extract_failed
echo [ERRORE] Estrazione Gradle non riuscita.
goto :fatal
:gradle_exe_missing
echo [ERRORE] Eseguibile Gradle %REQUIRED_GRADLE% non trovato dopo l'estrazione.
goto :fatal
:gradle_failed
echo [ERRORE] Gradle %REQUIRED_GRADLE% non si avvia correttamente.
goto :fatal
:build_failed
echo.
echo [ERRORE] Build fallita. Leggi il messaggio Gradle precedente.
echo SDK: %ANDROID_SDK%
echo Gradle: %REQUIRED_GRADLE%
goto :fatal
:apk_missing
echo [ERRORE] Build terminata ma APK non trovato nel percorso previsto.
goto :fatal
:fatal
echo.
echo [OPERAZIONE INTERROTTA]
pause
exit /b 1
