@echo off
rem rowdiff demo: start MySQL and Dameng with docker compose, seed the same
rem 100,000 rows on both sides (0.1 percent of the target rows changed),
rem compare them with rowdiff and open the html report in the default browser.
rem Prerequisites: JDK 21, Maven 3.9+, Docker with Compose v2 on the PATH.
rem Usage (repo root):
rem   scripts\demo.cmd
rem Exit code: rowdiff's own exit code. The demo data has differences, so 1 is
rem the expected outcome; 0 means consistent, 2 means rowdiff failed. A step
rem before the comparison failing also exits with 2.
rem This file is deliberately ASCII-only: cmd parses batch files in the active
rem code page and mis-splits UTF-8 comment lines when the code page cannot be
rem switched (e.g. no console attached).

setlocal

rem ================= settings: edit for your machine =================
rem repository root = the parent folder of this script's folder
for %%I in ("%~dp0..") do set "ROOT=%%~fI"
set "JAVA=java"
set "MVN=mvn"
set "COMPOSE=docker compose"
set "JAR=%ROOT%\target\rowdiff.jar"
rem The Dameng JDBC driver is not inside the fat jar: it goes on the classpath
rem next to it. Building rowdiff downloads it into the local Maven repository
rem (pom.xml declares it with scope provided); dependency:get fetches it without a build.
set "DM_DRIVER=%USERPROFILE%\.m2\repository\com\dameng\DmJdbcDriver18\8.1.3.140\DmJdbcDriver18-8.1.3.140.jar"
rem source (MySQL) and target (Dameng): ports, databases and passwords as in docker-compose.yml.
rem MySQL URL: the two parameters let the data generator insert in bulk. There is no
rem connectionTimeZone on purpose: timestamps are compared as wall-clock text, and with
rem the driver default the result is the same whichever time zone the JVM runs in.
set "SOURCE_URL=jdbc:mysql://localhost:3306/demo?useServerPrepStmts=false&rewriteBatchedStatements=true"
set "SOURCE_USER=root"
set "SOURCE_PASS=rowdiff"
set "TARGET_URL=jdbc:dm://localhost:5236"
set "TARGET_USER=SYSDBA"
set "TARGET_PASS=SYSDBA"
rem demo data: ROWS rows per side, a share of DIFF_RATE of the target rows changed
set "TABLE=orders"
set "ROWS=100000"
set "DIFF_RATE=0.001"
set "OUT=%ROOT%\target\demo-report"
rem how long to wait for a database to answer (seconds) and how often to ask again
set "DB_TIMEOUT=180"
set "POLL_SECONDS=5"
rem ====================================================================

rem ---- 1. start the two databases (the images are pulled on first use)
%COMPOSE% -f "%ROOT%\docker-compose.yml" up -d
if errorlevel 1 goto compose_failed

rem ---- 2. build the fat jar if it is not there yet
if exist "%JAR%" goto have_jar
echo Building %JAR% ...
call %MVN% -q --no-transfer-progress -f "%ROOT%\pom.xml" package -DskipTests
if errorlevel 1 goto build_failed
:have_jar
if not exist "%DM_DRIVER%" goto no_driver

rem ---- 3. wait until both databases accept connections
call :wait_db "Dameng" "%TARGET_URL%" "%TARGET_USER%" "%TARGET_PASS%"
if errorlevel 1 goto db_timeout
call :wait_db "MySQL" "%SOURCE_URL%" "%SOURCE_USER%" "%SOURCE_PASS%"
if errorlevel 1 goto db_timeout

rem ---- 4. seed the demo data: same seed on both sides, only the target side changes rows
echo Seeding %ROWS% rows into MySQL ...
"%JAVA%" -cp "%JAR%;%DM_DRIVER%" io.github.brucekp.rowdiff.demo.DemoDataGenerator --url "%SOURCE_URL%" --user "%SOURCE_USER%" --pass "%SOURCE_PASS%" --table %TABLE% --rows %ROWS% --diff-rate 0
if errorlevel 1 goto seed_failed
echo Seeding %ROWS% rows into Dameng, diff rate %DIFF_RATE% ...
"%JAVA%" -cp "%JAR%;%DM_DRIVER%" io.github.brucekp.rowdiff.demo.DemoDataGenerator --url "%TARGET_URL%" --user "%TARGET_USER%" --pass "%TARGET_PASS%" --table %TABLE% --rows %ROWS% --diff-rate %DIFF_RATE%
if errorlevel 1 goto seed_failed

rem ---- 5. compare the two sides
rem a report left by an earlier run must not pass for this run's result: it is
rem removed here, so rowdiff either writes a new one or nothing gets opened
if exist "%OUT%\report.html" del /q "%OUT%\report.html"
echo Comparing table %TABLE% ...
"%JAVA%" -cp "%JAR%;%DM_DRIVER%" io.github.brucekp.rowdiff.CliMain --source-url "%SOURCE_URL%" --source-user "%SOURCE_USER%" --source-pass "%SOURCE_PASS%" --target-url "%TARGET_URL%" --target-user "%TARGET_USER%" --target-pass "%TARGET_PASS%" -t %TABLE% --out "%OUT%"
set "RC=%errorlevel%"
if "%RC%"=="0" echo Exit code 0: the two sides are consistent.
if "%RC%"=="1" echo Exit code 1: differences found, as the demo data intends.
if "%RC%"=="2" echo Exit code 2: rowdiff itself failed, this is not a data difference. See the messages above.
if not exist "%OUT%\report.html" goto no_report

rem ---- 6. open the report
start "" "%OUT%\report.html"
exit /b %RC%

:compose_failed
echo docker compose could not start the databases. Ports 3306 and 5236 must be free.
exit /b 2

:build_failed
echo Building rowdiff failed.
exit /b 2

:no_driver
echo Dameng JDBC driver not found: %DM_DRIVER%
echo Fetch it with: mvn dependency:get -Dartifact=com.dameng:DmJdbcDriver18:8.1.3.140
echo or point DM_DRIVER in the settings block at your DmJdbcDriver18 jar.
exit /b 2

:db_timeout
echo The database did not answer within %DB_TIMEOUT% seconds. Output of the last attempt:
type "%PROBE_LOG%"
echo Check the containers with: %COMPOSE% ps
exit /b 2

:seed_failed
echo Seeding the demo data failed.
exit /b 2

:no_report
echo No report was written to %OUT%.
exit /b 2

rem Wait until a database accepts logins. Arguments, in order: name, JDBC URL,
rem user, password. rowdiff itself is the probe: asked to compare a table
rem that does not exist, it exits with 1 as soon as the database answers and
rem with 2 while it does not. The probe report goes to a separate folder, and
rem the output of the last attempt is kept in a log file so that a timeout
rem can show why (the target folder exists: it holds the fat jar).
:wait_db
set "PROBE_OUT=%ROOT%\target\demo-probe"
set "PROBE_LOG=%ROOT%\target\demo-last-probe.log"
set /a WAITED=0
set /a PINGS=%POLL_SECONDS%+1
echo Waiting for %~1 to accept connections, up to %DB_TIMEOUT% seconds ...
:wait_again
"%JAVA%" -cp "%JAR%;%DM_DRIVER%" io.github.brucekp.rowdiff.CliMain --source-url "%~2" --source-user "%~3" --source-pass "%~4" --target-url "%~2" --target-user "%~3" --target-pass "%~4" -t rowdiff_is_waiting --out "%PROBE_OUT%" > "%PROBE_LOG%" 2>&1
if not errorlevel 2 exit /b 0
if %WAITED% geq %DB_TIMEOUT% exit /b 1
rem ping as a sleep: timeout.exe stops at once when stdin is redirected
ping -n %PINGS% 127.0.0.1 >nul
set /a WAITED+=%POLL_SECONDS%
goto wait_again
