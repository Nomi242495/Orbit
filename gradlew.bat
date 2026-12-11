@echo off
setlocal
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0gradle-bootstrap.ps1"
if errorlevel 1 exit /b 1
if defined GRADLE_USER_HOME (set "ORBIT_CACHE=%GRADLE_USER_HOME%") else (set "ORBIT_CACHE=%USERPROFILE%\.gradle")
call "%ORBIT_CACHE%\orbit-bootstrap\gradle-8.9\bin\gradle.bat" -p "%~dp0." %*
exit /b %errorlevel%
