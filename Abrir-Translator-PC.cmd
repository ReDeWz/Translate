@echo off
setlocal
set "ROOT=%~dp0"
if "%ROOT:~-1%"=="\" set "ROOT=%ROOT:~0,-1%"
set "DIST=%ROOT%\desktopApp\build\install\desktopApp"
set "OCR_EXE=%DIST%\bin\win-ocr-helper.exe"
set "LIB_DIR=%DIST%\lib"

if not exist "%LIB_DIR%\desktopApp.jar" goto :build_first
if not exist "%OCR_EXE%" goto :build_first
goto :launch

:build_first
echo Compilando Curtain Translator para PC por primera vez...
set "GRADLE_USER_HOME=D:\Android\gradle-home"
set "TEMP=D:\Android\tmp"
set "TMP=D:\Android\tmp"
pushd "%ROOT%"
call "%ROOT%\gradlew.bat" :desktopApp:installDist --console=plain
set "ERR=%ERRORLEVEL%"
popd
if not "%ERR%"=="0" (
    echo.
    echo Error al compilar Curtain Translator PC.
    pause
    exit /b %ERR%
)

:launch
set "JAVAW="
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\javaw.exe" set "JAVAW=%JAVA_HOME%\bin\javaw.exe"
if not defined JAVAW for /f "delims=" %%I in ('where javaw.exe 2^>nul') do if not defined JAVAW set "JAVAW=%%I"
if not defined JAVAW if exist "C:\Program Files\Eclipse Adoptium\jdk-21.0.13.9-hotspot\bin\javaw.exe" set "JAVAW=C:\Program Files\Eclipse Adoptium\jdk-21.0.13.9-hotspot\bin\javaw.exe"
if not defined JAVAW (
    echo No se encontro Java ^(javaw.exe^). Instala JDK 17+ o configura JAVA_HOME.
    pause
    exit /b 1
)

start "Curtain Translator PC" "%JAVAW%" -Dfile.encoding=UTF-8 -Dsun.java2d.noddraw=true -Dcurtain.ocr.helper="%OCR_EXE%" -cp "%LIB_DIR%\*" com.curtaintranslator.desktop.MainKt
exit /b 0
