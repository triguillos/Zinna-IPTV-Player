@echo off
cd /d "%~dp0"
set "LOG=%~dp0build_log.txt"
echo === %date% %time% > "%LOG%"
set "SDK=%LOCALAPPDATA%\Android\Sdk"

set "JAVA_HOME=C:\Program Files\Microsoft\jdk-11.0.16.101-hotspot"
set "PATH=%JAVA_HOME%\bin;%PATH%"
if not defined JAVA_HOME if exist "C:\Program Files\Android\Android Studio\jbr\bin\java.exe" set "JAVA_HOME=C:\Program Files\Android\Android Studio\jbr"
if not defined JAVA_HOME if exist "C:\Program Files\Android\Android Studio\jre\bin\java.exe" set "JAVA_HOME=C:\Program Files\Android\Android Studio\jre"
echo JAVA_HOME=%JAVA_HOME% >> "%LOG%"
where java >> "%LOG%" 2>&1
if defined JAVA_HOME ("%JAVA_HOME%\bin\java.exe" -version >> "%LOG%" 2>&1) else (java -version >> "%LOG%" 2>&1)
echo --- SDK >> "%LOG%"
dir /b "%SDK%" >> "%LOG%" 2>&1
dir /b "%SDK%\platforms" >> "%LOG%" 2>&1
dir /b "%SDK%\build-tools" >> "%LOG%" 2>&1
echo --- ADB >> "%LOG%"
"%SDK%\platform-tools\adb.exe" devices -l >> "%LOG%" 2>&1
echo --- BUILD >> "%LOG%"
echo Compilando la app IPTV, espera unos minutos...
call gradlew.bat assembleRelease --no-daemon --console=plain >> "%LOG%" 2>&1
echo BUILD_EXIT=%ERRORLEVEL% >> "%LOG%"
if not exist "app\build\outputs\apk\release\app-release.apk" goto end
copy /y "app\build\outputs\apk\release\app-release.apk" "Zinna-IPTV-Player.apk" >> "%LOG%" 2>&1
echo --- INSTALL >> "%LOG%"
"%SDK%\platform-tools\adb.exe" install -r "Zinna-IPTV-Player.apk" >> "%LOG%" 2>&1
echo INSTALL_EXIT=%ERRORLEVEL% >> "%LOG%"
"%SDK%\platform-tools\adb.exe" shell monkey -p com.triguisoft.iptvplayer -c android.intent.category.LAUNCHER 1 >> "%LOG%" 2>&1
:end
echo DONE >> "%LOG%"
