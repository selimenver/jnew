@echo off
setlocal DisableDelayedExpansion

if not exist "%~dp0jnew.jar" (
    echo jnew: Cannot find jnew.jar beside this launcher: "%~dp0jnew.jar" 1>&2
    endlocal & exit /b 1
)

if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" goto use_java_home

where java.exe >nul 2>&1
if errorlevel 1 goto java_missing

java -cp "%~dp0jnew.jar" RuntimeCheck %*
set "JNEW_EXIT=%ERRORLEVEL%"
endlocal & exit /b %JNEW_EXIT%

:use_java_home
"%JAVA_HOME%\bin\java.exe" -cp "%~dp0jnew.jar" RuntimeCheck %*
set "JNEW_EXIT=%ERRORLEVEL%"
endlocal & exit /b %JNEW_EXIT%

:java_missing
echo jnew: Java was not found. Set JAVA_HOME to a Java 17 or newer installation, or add java.exe to PATH. 1>&2
endlocal & exit /b 127
