@echo off
setlocal
title Instalar Curtain Translator en Movil Android (USB)
set ADB=D:\Android\sdk\platform-tools\adb.exe
set APK=D:\Translator\apk\CurtainTranslator.apk
if not exist "%APK%" (
  echo No se encuentra %APK%. Compila primero el APK.
  pause
  exit /b 1
)
echo Buscando movil Android conectado por USB (Depuracion USB activa)...
set FOUND=
for /f "skip=1 tokens=1,2" %%a in ('"%ADB%" devices') do (
  if "%%b"=="device" (
    echo %%a | findstr /b "emulator-" >nul || set FOUND=%%a
  )
)
if "%FOUND%"=="" (
  echo.
  echo No se detecto ningun movil fisico por USB.
  echo - Activa Depuracion USB en Ajustes ^> Opciones de desarrollador y conecta el cable.
  echo - O simplemente copia el archivo %APK% a tu movil y pulsa para instalarlo.
  pause
  exit /b 1
)
echo Instalando en %FOUND%...
"%ADB%" -s %FOUND% install -r "%APK%"
if errorlevel 1 (
  echo Error instalando el APK.
  pause
  exit /b 1
)
echo.
echo Listo! Curtain Translator instalado correctamente en %FOUND%.
pause
endlocal
