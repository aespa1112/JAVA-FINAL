@echo off
chcp 65001 > nul
REM 客戶伺服器後台（JavaFX） — Batch AZ 五單元拆分
REM 連客戶伺服器（預設 ::1:8443），ADMIN／CHECKER 登入，不直連 DB
set JAR=target\accountant-ledger-1.0.0-customer-admin.jar
if not exist "%JAR%" set JAR=accountant-ledger-1.0.0-customer-admin.jar
if not exist "%JAR%" (
    echo [錯誤] 找不到 %JAR%，請先執行 mvn -Prelease package -DskipTests 打包。
    pause
    exit /b 1
)
set ARGS=%*
java -jar "%JAR%" %ARGS%
