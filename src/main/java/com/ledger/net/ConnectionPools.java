package com.ledger.net;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 伺服器連線池共用工具（Batch BB 物理隔離抽離）：原 SystemServer
 * 的 boundedPool 被 CustomerServer 共用，會把系統 server 類別拉進
 * 客戶伺服器 jar；抽至此供兩伺服器共用，參數不變（Batch AV）。
 */
final class ConnectionPools {

    /** 連線池上限：超過即拒絕新連線，防殭屍連線耗盡執行緒。 */
    static final int MAX_CONNECTIONS = 64;
    /** 讀取逾時毫秒：搭配 client 60 秒心跳保活，殭屍連線自動釋放。 */
    static final int READ_TIMEOUT_MILLIS = 180_000;

    private ConnectionPools() {
    }

    /** 有上限連線池：64 執行緒＋64 佇列，超過拒絕。 */
    static ExecutorService boundedPool(String name) {
        return new ThreadPoolExecutor(
                MAX_CONNECTIONS, MAX_CONNECTIONS, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(MAX_CONNECTIONS),
                r -> {
                    Thread t = new Thread(r, name);
                    t.setDaemon(true);
                    return t;
                });
    }
}
