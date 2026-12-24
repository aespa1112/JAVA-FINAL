package com.ledger.net;

import java.net.InetAddress;
import java.nio.file.Path;

/**
 * 客戶伺服器啟動入口（Batch AK 骨架）。
 * 用法：{@code CustomerServerMain <port> <dbPath> <keyStorePath> [bindAddress]}
 * keystore 密碼由環境變數 LEDGER_SERVER_KEYSTORE_PASSWORD 提供（不入 log）；
 * keystore 不存在時產生自簽憑證並印出指紋供工作站首次釘選核對。
 * Batch AU 第 2 項：綁定位址可由第 4 個 CLI 參數或環境變數
 * LEDGER_SERVER_BIND 指定（區網部署填伺服器區網 IP）；未設定維持
 * loopback ::1（fail-safe，不預設對外開放）。
 */
public final class CustomerServerMain {

    private CustomerServerMain() {
    }

    /**
     * 綁定位址解析（Batch AU 第 2 項）：CLI 參數優先，其次環境變數
     * LEDGER_SERVER_BIND，皆未設定回 loopback ::1（fail-safe）。
     * 位址字串以 InetAddress.getByName 解析（IP 字面值為主）。
     */
    static InetAddress resolveBindAddress(String cliArg, String envValue) throws Exception {
        String chosen = (cliArg != null && !cliArg.isBlank()) ? cliArg.trim()
                : (envValue != null && !envValue.isBlank()) ? envValue.trim() : null;
        return chosen == null ? InetAddress.getByName("::1") : InetAddress.getByName(chosen);
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("用法: CustomerServerMain <port> <dbPath> <keyStorePath> [bindAddress]");
            System.exit(2);
        }
        int port = Integer.parseInt(args[0]);
        String dbPath = args[1];
        Path keyStore = Path.of(args[2]);
        String pw = System.getenv("LEDGER_SERVER_KEYSTORE_PASSWORD");
        if (pw == null || pw.isEmpty()) {
            System.err.println("須設定環境變數 LEDGER_SERVER_KEYSTORE_PASSWORD");
            System.exit(2);
        }
        TlsSupport.ensureSelfSignedKeyStore(keyStore, pw.toCharArray());
        System.out.println("伺服器憑證指紋（工作站首次連線核對用）: "
                + TlsSupport.keyStoreFingerprint(keyStore, pw.toCharArray()));
        CustomerServer server = new CustomerServer(
                TlsSupport.serverContext(keyStore, pw.toCharArray()), dbPath);
        InetAddress bind = resolveBindAddress(args.length > 3 ? args[3] : null,
                System.getenv("LEDGER_SERVER_BIND"));
        int bound = server.start(port, bind);
        System.out.println("客戶伺服器已啟動（" + bind.getHostAddress() + ":" + bound + "），Ctrl+C 結束");
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }
}
