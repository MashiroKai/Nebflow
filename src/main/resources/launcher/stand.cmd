@echo off
rem ===========================================================================
rem stand CLI - Windows launcher (Authoritative bundled template)
rem
rem File discipline: ASCII only + CRLF line endings.
rem Supports both:
rem   (a) current-version pointer layout (<dir>\current-version)
rem   (b) flat winsort layout (<dir>\stand-assembly-*.jar)
rem ===========================================================================
setlocal EnableExtensions

rem --- 0) code page: switch to UTF-8 only when not already 65001 (residency rule)
set "_STAND_OLDCP="
for /f "tokens=2 delims=:" %%c in ('chcp') do set "_STAND_OLDCP=%%c"
set "_STAND_OLDCP=%_STAND_OLDCP: =%"
if "%_STAND_OLDCP%"=="65001" goto :stand_cp_ready
chcp 65001 >nul 2>&1
:stand_cp_ready

set "_STAND_RC=1"

rem --- 1) locate java (pinned jdk-21 -> Adoptium/Temurin -> JAVA_HOME -> PATH)
set "JAVA_DIR="
if exist "%LOCALAPPDATA%\.stand\jdk-21\bin\java.exe" set "JAVA_DIR=%LOCALAPPDATA%\.stand\jdk-21\bin"
if not defined JAVA_DIR for /d %%d in ("C:\Program Files\Eclipse Adoptium\jdk-21*") do if not defined JAVA_DIR if exist "%%~d\bin\java.exe" set "JAVA_DIR=%%~d\bin"
if not defined JAVA_DIR for /d %%d in ("C:\Program Files\Temurin\jdk-21*" "C:\Program Files\Java\jdk-21*") do if not defined JAVA_DIR if exist "%%~d\bin\java.exe" set "JAVA_DIR=%%~d\bin"
set "JAVA_EXE="
if defined JAVA_DIR set "JAVA_EXE=%JAVA_DIR%\java.exe"
if not defined JAVA_EXE if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
if not defined JAVA_EXE for /f "delims=" %%j in ('where java 2^>nul') do if not defined JAVA_EXE set "JAVA_EXE=%%j"
if not defined JAVA_EXE (
    echo ERROR: no java found - set JAVA_HOME or put a JDK 21+ on PATH 1>&2
    set "_STAND_RC=11"
    goto :stand_done
)

rem --- 2) locate jar (STAND_JAR -> current-version pointer -> flat winsort)
set "JAR="
if defined STAND_JAR if exist "%STAND_JAR%" set "JAR=%STAND_JAR%"
if not defined JAR call :stand_probe_pointer "%~dp0."
set "NB_JARKEY="
if not defined JAR for %%f in ("%~dp0nebflow-assembly-*.jar" "%~dp0stand-assembly-*.jar") do call :nebflow_pick_jar "%%~f"
if "%JAR%"=="" (
    echo ERROR: %~dp0 JAR not found 1>&2
    set "_STAND_RC=1"
    goto :stand_done
)

rem --- 3) run jar with UTF-8 stdout/stderr pinned
"%JAVA_EXE%" -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 --add-opens java.base/java.lang=ALL-UNNAMED -jar "%JAR%" %*
set "_STAND_RC=%ERRORLEVEL%"

:stand_done
if /i "%STAND_RESTORE_CP%"=="1" if defined _STAND_OLDCP chcp %_STAND_OLDCP% >nul 2>&1
endlocal & exit /b %_STAND_RC%

:stand_probe_pointer
set "_SD=%~1"
if not defined _SD goto :eof
if not exist "%_SD%\current-version" goto :eof
set "_SV="
for /f "usebackq delims=" %%v in ("%_SD%\current-version") do if not defined _SV set "_SV=%%v"
if not defined _SV goto :eof
if exist "%_SD%\versions\%_SV%\stand-assembly-%_SV%.jar" set "JAR=%_SD%\versions\%_SV%\stand-assembly-%_SV%.jar"
if not defined JAR for %%f in ("%_SD%\versions\%_SV%\*.jar") do if not defined JAR if exist "%%~ff" set "JAR=%%~ff"
if not defined JAR if exist "%_SD%\stand-assembly-%_SV%.jar" set "JAR=%_SD%\stand-assembly-%_SV%.jar"
goto :eof

:nebflow_pick_jar
rem >>> WINSORT-BEGIN v1 (version-order jar pick) >>>
set "NB_NAME=%~nx1"
set "NB_VER="
set "NB_CORE="
set "NB_TAIL="
set "NB_SEQ=0"
set "NB_SEQ4="
set "NB_Y="
set "NB_M="
set "NB_D="
set "NB_KEY="
set "NB_VER=%NB_NAME:*-assembly-=%"
if "%NB_VER%"=="%NB_NAME%" exit /b 0
set "NB_VER=%NB_VER:.jar=%"
for /f "tokens=1,* delims=-" %%a in ("%NB_VER%") do (
  set "NB_CORE=%%a"
  set "NB_TAIL=%%b"
)
if defined NB_TAIL (
  if /i not "%NB_TAIL:~0,5%"=="beta." exit /b 0
  set "NB_SEQ=%NB_TAIL:beta.=%"
)
for /f "tokens=1,2,3,4,* delims=." %%a in ("%NB_CORE%") do (
  if not "%%~e"=="" exit /b 0
  set "NB_Y=%%a"
  set "NB_M=%%b"
  set "NB_D=%%c"
  set "NB_SEQ4=%%d"
)
if defined NB_SEQ4 if not "%NB_SEQ4%"=="" for /f "delims=0123456789" %%z in ("%NB_SEQ4%") do set "NB_SEQ4="
if defined NB_SEQ4 if not "%NB_SEQ4%"=="" set "NB_SEQ=%NB_SEQ4%"
if not defined NB_Y exit /b 0
if not defined NB_M exit /b 0
if not defined NB_D exit /b 0
for /f "delims=0123456789" %%z in ("%NB_Y%") do exit /b 0
for /f "delims=0123456789" %%z in ("%NB_M%") do exit /b 0
for /f "delims=0123456789" %%z in ("%NB_D%") do exit /b 0
for /f "delims=0123456789" %%z in ("%NB_SEQ%") do exit /b 0
if not "%NB_Y:~4%"=="" exit /b 0
if not "%NB_M:~3%"=="" exit /b 0
if not "%NB_D:~3%"=="" exit /b 0
if not "%NB_SEQ:~6%"=="" exit /b 0
set "NB_YY=000%NB_Y%"
set "NB_MM=000%NB_M%"
set "NB_DD=000%NB_D%"
set "NB_SS=000000%NB_SEQ%"
set "NB_KEY=k%NB_YY:~-4%%NB_MM:~-3%%NB_DD:~-3%%NB_SS:~-6%"
if not defined NB_JARKEY (
  set "NB_JARKEY=%NB_KEY%"
  set "JAR=%~f1"
  exit /b 0
)
if "%NB_KEY%" GTR "%NB_JARKEY%" (
  set "NB_JARKEY=%NB_KEY%"
  set "JAR=%~f1"
)
exit /b 0
rem <<< WINSORT-END v1 <<<
