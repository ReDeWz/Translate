@echo off
setlocal
set "CSC=%SystemRoot%\Microsoft.NET\Framework64\v4.0.30319\csc.exe"
if not exist "%CSC%" (
    echo .NET Framework x64 csc.exe was not found. 1>&2
    exit /b 1
)
if not exist "%~dp0bin\." mkdir "%~dp0bin" || exit /b 1
"%CSC%" /nologo /target:exe /platform:x64 /optimize+ /r:System.Web.Extensions.dll /out:"%~dp0bin\UiaProbe.exe" "%~dp0UiaProbe.cs"
exit /b %errorlevel%

