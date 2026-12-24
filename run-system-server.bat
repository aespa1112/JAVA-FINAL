@echo off
chcp 65001 > nul
REM 系統server（headless） — Batch AZ 五單元拆分
REM 須先設定環境變數 LEDGER_SYSTEM_KEYSTORE_PASSWORD、LEDGER_SYSTEM_ADMIN_USER、
REM LEDGER_SYSTEM_ADMIN_PASSWORD、LEDGER_RELEASE_PUBLIC_KEY（見 docs/deployment-units.md）
set JAR=target\accountant-ledger-1.0.0-system-server.jar
if not exist "%JAR%" set JAR=accountant-ledger-1.0.0-system-server.jar
if not exist "%JAR%" (
    echo [錯誤] 找不到 %JAR%，請先執行 mvn -Prelease package -DskipTests 打包。
    pause
    exit /b 1
)
if "%~1"=="" ( set ARGS=8444 data/system.db data/system-server.p12 ) else ( set ARGS=%* )
java -jar "%JAR%" %ARGS%
