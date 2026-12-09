@echo off
setlocal
echo ============================================
echo   WaveLink Desktop - Windows .EXE Builder
echo ============================================
echo.

where dotnet >nul 2>nul
if %errorlevel% neq 0 (
    echo [ERROR] .NET 8 SDK is not installed on this PC.
    echo Download it from: https://dotnet.microsoft.com/download/dotnet/8.0
    echo After installing, double-click this script again.
    pause
    exit /b 1
)

cd /d "%~dp0WaveLink.Desktop"
echo Publishing standalone WaveLink.Desktop.exe...
dotnet publish -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -o "%~dp0dist"

if %errorlevel% neq 0 (
    echo.
    echo [ERROR] Build failed. Check the messages above.
    pause
    exit /b 1
)

echo.
echo [SUCCESS] Built: %~dp0dist\WaveLink.Desktop.exe
explorer "%~dp0dist"
pause
