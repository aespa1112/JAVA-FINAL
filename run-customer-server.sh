#!/bin/sh
# 客戶伺服器（headless） — Batch AZ 五單元拆分
# 須先設定環境變數 LEDGER_SERVER_KEYSTORE_PASSWORD；區網部署設 LEDGER_SERVER_BIND
JAR="target/accountant-ledger-1.0.0-customer-server.jar"
[ -f "$JAR" ] || JAR="accountant-ledger-1.0.0-customer-server.jar"
if [ ! -f "$JAR" ]; then
    echo "[錯誤] 找不到 $JAR，請先執行 mvn -Prelease package -DskipTests 打包。" >&2
    exit 1
fi
if [ $# -eq 0 ]; then set -- 8443 data/ledger.db data/customer-server.p12; fi
exec java -jar "$JAR" "$@"
