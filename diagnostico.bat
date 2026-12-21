@echo off
cd /d "%~dp0"
set "ADB=%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe"
echo Capturando pantalla y registro de la tablet...
"%ADB%" exec-out screencap -p > pantalla.png
"%ADB%" logcat -d -v time -t 3000 > logcat_full.txt 2>&1
findstr /i /c:"iptvplayer" /c:"AndroidRuntime" /c:"FATAL" /c:"libvlc" /c:"VLC" logcat_full.txt > logcat.txt
echo Hecho.
