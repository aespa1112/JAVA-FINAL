@echo off
chcp 65001 > nul
REM 客戶伺服器（headless） — Batch AZ 五單元拆分
REM 須先設定環境變數 LEDGER_SERVER_KEYSTORE_PASSWORD；區網部署設 LEDGER_SERVER_BIND
set JAR=target\accountant-ledger-1.0.0-customer-server.jar
if not exist "%JAR%" set JAR=accountant-ledger-1.0.0-customer-server.jar
if not exist "%JAR%" (
    echo [錯誤] 找不到 %JAR%，請先執行 mvn -Prelease package -DskipTests 打包。
    pause
    exit /b 1
)
if "%~1"=="" ( set ARGS=8443 data/ledger.db data/customer-server.p12 ) else ( set ARGS=%* )
java -jar "%JAR%" %ARGS%
