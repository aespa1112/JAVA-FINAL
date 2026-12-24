#!/bin/sh
# 客戶伺服器後台（JavaFX） — Batch AZ 五單元拆分
# 連客戶伺服器（預設 ::1:8443），ADMIN／CHECKER 登入，不直連 DB
JAR="target/accountant-ledger-1.0.0-customer-admin.jar"
[ -f "$JAR" ] || JAR="accountant-ledger-1.0.0-customer-admin.jar"
if [ ! -f "$JAR" ]; then
    echo "[錯誤] 找不到 $JAR，請先執行 mvn -Prelease package -DskipTests 打包。" >&2
    exit 1
fi

exec java -jar "$JAR" "$@"
