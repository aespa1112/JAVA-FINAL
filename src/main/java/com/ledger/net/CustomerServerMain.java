package com.ledger.net;

import java.nio.file.Path;

/**
 * 客戶伺服器啟動入口（Batch AK 骨架）。
 * 用法：{@code CustomerServerMain <port> <dbPath> <keyStorePath>}
 * keystore 密碼由環境變數 LEDGER_SERVER_KEYSTORE_PASSWORD 提供（不入 log）；
 * keystore 不存在時產生自簽憑證並印出指紋供工作站首次釘選核對。
 * 僅綁定 loopback（第一期回環驗證）；區網部署綁定位址屬後續批次。
 */
public final class CustomerServerMain {

    private CustomerServerMain() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("用法: CustomerServerMain <port> <dbPath> <keyStorePath>");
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
        int bound = server.start(port);
        System.out.println("客戶伺服器已啟動（loopback:" + bound + "），Ctrl+C 結束");
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }
}
