@echo off
setlocal
pushd "%~dp0" || exit /b 1
set "fx=%SystemRoot%\Microsoft.NET\Framework64\v4.0.30319"
set "md=%SystemRoot%\System32\WinMetadata"
if not exist bin mkdir bin
"%fx%\csc.exe" /nologo /optimize+ /target:exe /platform:x64 /out:bin\WgcProbe.exe ^
 /r:"%fx%\System.Runtime.dll" /r:"%fx%\System.Runtime.WindowsRuntime.dll" ^
 /r:"%fx%\System.Runtime.InteropServices.WindowsRuntime.dll" ^
 /r:"%md%\Windows.Foundation.winmd" /r:"%md%\Windows.Graphics.winmd" ^
 /r:"%md%\Windows.Storage.winmd" /r:System.Windows.Forms.dll /r:System.Drawing.dll /r:System.Web.Extensions.dll WgcProbe.cs
set "rc=%errorlevel%"
popd
exit /b %rc%
