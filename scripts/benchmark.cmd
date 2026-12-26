@echo off
rem rowdiff benchmark: compare the bench tables, REPEAT runs per diff rate.
rem Every run leaves report\, console.log, gc.log and exitcode.txt under
rem   %BENCH_OUT%\rate-<rate>\run-<n>   and records its elapsed ms in times.csv (a re-run rate replaces its rows); exit code 2 if a run fails.
rem Usage (repo root; run "mvn package -DskipTests" and prepare the data first,
rem see docs/benchmark.md):
rem   scripts\benchmark.cmd            all three rates: 0, 0.001, 0.05
rem   scripts\benchmark.cmd 0.001      only the rates given
rem The rate only picks the output subfolder: the diff data must already be in
rem the target tables (docs/benchmark.md, "reproduce" section).
rem Default output folder is target\benchmark; set BENCH_OUT to override.
rem This file is deliberately ASCII-only: cmd parses batch files in the active
rem code page and mis-splits UTF-8 Chinese comment lines when the code page
rem cannot be switched (e.g. no console attached).

setlocal EnableDelayedExpansion

rem ================= settings: edit for your machine =================
set "JAVA=java"
rem JVM options: fixed 512m heap; stdout/stderr written as UTF-8 (goes to console.log)
set "JAVA_OPTS=-Xms512m -Xmx512m -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8"
set "JAR=%~dp0..\target\rowdiff.jar"
rem the Dameng JDBC driver is not inside the fat jar: put it on the classpath next to it
set "DM_DRIVER=%USERPROFILE%\.m2\repository\com\dameng\DmJdbcDriver18\8.1.3.140\DmJdbcDriver18-8.1.3.140.jar"
rem source (MySQL)
set "SOURCE_URL=jdbc:mysql://localhost:3307/demo?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai"
set "SOURCE_USER=root"
set "SOURCE_PASS=rowdiff"
rem target (Dameng)
set "TARGET_URL=jdbc:dm://localhost:5236"
set "TARGET_USER=SYSDBA"
set "TARGET_PASS=SYSDBA"
rem tables and run parameters
set "TABLES=bench_orders,bench_orders2,bench_orders3"
set "CHUNK_SIZE=5000"
set "PARALLEL=3"
set "MAX_CONNECTIONS=8"
rem runs per rate; override with the REPEAT environment variable (e.g. REPEAT=1 for a warm-up run)
if not defined REPEAT set "REPEAT=3"
if not defined BENCH_OUT set "BENCH_OUT=%~dp0..\target\benchmark"
rem ====================================================================

rem self-invocation entry: the loop below calls this script again through
rem PowerShell Measure-Command (same environment variables) to time one run
if "%~1"==":once" goto once

if not exist "%JAR%" (
    echo %JAR% not found, run "mvn package -DskipTests" first
    exit /b 2
)
if not exist "%DM_DRIVER%" (
    echo Dameng driver %DM_DRIVER% not found, fix DM_DRIVER in the settings block
    exit /b 2
)

set "RATES=%*"
if not defined RATES set "RATES=0 0.001 0.05"
set "SELF=%~f0"
set "FAILED=0"
if not exist "%BENCH_OUT%" mkdir "%BENCH_OUT%"
set "TIMES=%BENCH_OUT%\times.csv"
if not exist "%TIMES%" > "%TIMES%" echo rate,run,elapsed_ms,exit_code

for %%r in (%RATES%) do (
    findstr /v /b /c:"%%r," "%TIMES%" > "%TIMES%.tmp"
    move /y "%TIMES%.tmp" "%TIMES%" >nul
    for /l %%i in (1,1,%REPEAT%) do (
        set "RUN_OUT=%BENCH_OUT%\rate-%%r\run-%%i"
        if exist "!RUN_OUT!" rmdir /s /q "!RUN_OUT!"
        mkdir "!RUN_OUT!"
        set "ELAPSED=" & set "RC="
        for /f %%t in ('powershell -NoProfile -Command "[int](Measure-Command { & $env:SELF :once }).TotalMilliseconds"') do set "ELAPSED=%%t"
        set /p RC=<"!RUN_OUT!\exitcode.txt"
        if not defined ELAPSED set "RC=NO-TIMING"
        if not "!RC!"=="0" if not "!RC!"=="1" set "FAILED=2"
        echo rate %%r run %%i/%REPEAT%: !ELAPSED! ms, exit code !RC!, output in !RUN_OUT!
        >> "%TIMES%" echo %%r,%%i,!ELAPSED!,!RC!
    )
)
exit /b !FAILED!

:once
rem One timed run. Settings arrive as environment variables; elapsed = wall
rem clock of this whole section (cmd start-up + JVM start-up included).
rem Console output (progress + summary) goes to console.log, GC log to gc.log,
rem reports to the report folder.
"%JAVA%" %JAVA_OPTS% "-Xlog:gc*:file=%RUN_OUT%\gc.log" -cp "%JAR%;%DM_DRIVER%" io.github.brucekp.rowdiff.CliMain --source-url "%SOURCE_URL%" --source-user %SOURCE_USER% --source-pass "%SOURCE_PASS%" --target-url "%TARGET_URL%" --target-user %TARGET_USER% --target-pass "%TARGET_PASS%" -t %TABLES% --chunk-size %CHUNK_SIZE% --parallel %PARALLEL% --max-connections %MAX_CONNECTIONS% --out "%RUN_OUT%\report" > "%RUN_OUT%\console.log" 2>&1
> "%RUN_OUT%\exitcode.txt" echo %errorlevel%
exit /b 0
