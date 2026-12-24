package com.ledger.net;

import java.net.InetAddress;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PublicKey;
import java.util.Base64;

/**
 * 系統server 獨立啟動入口（Batch AZ 五單元拆分，headless）。
 * 用法：{@code SystemServerMain <port> <dbPath> <keyStorePath> [bindAddress]}
 * 或 {@code SystemServerMain --gen-release-key} 產生更新簽章金鑰對。
 *
 * <p>環境變數（密碼／私鑰不入命令列、不入 log）：
 * LEDGER_SYSTEM_KEYSTORE_PASSWORD（keystore 密碼，必填）、
 * LEDGER_SYSTEM_ADMIN_USER／LEDGER_SYSTEM_ADMIN_PASSWORD（初始系統
 * 管理員，僅首次建立時使用；既有 DB 不覆寫）、
 * LEDGER_RELEASE_PUBLIC_KEY（更新包 Ed25519 驗證公鑰 Base64，必填；
 * 私鑰離線保管於發布端，永不上系統server）、
 * LEDGER_SYSTEM_BIND（綁定位址，CLI 參數優先，未設定維持 ::1）。</p>
 *
 * <p>邊界寫死：本單元僅存租戶授權狀態、發布版本與節點心跳，
 * 不接收、不儲存任何帳務資料（見 {@link SystemServer}）。</p>
 */
public final class SystemServerMain {

    private SystemServerMain() {
    }

    /**
     * 解析更新驗證公鑰（Base64 X.509 Ed25519）；缺失或格式錯誤
     * 拋 IllegalArgumentException（訊息不回顯金鑰內容）。
     */
    static PublicKey parseReleasePublicKey(String base64) {
        if (base64 == null || base64.isBlank()) {
            throw new IllegalArgumentException(
                    "須設定環境變數 LEDGER_RELEASE_PUBLIC_KEY（更新驗證公鑰 Base64；"
                            + "可用 --gen-release-key 產生金鑰對）");
        }
        try {
            return UpdateManager.publicKeyFromBase64(base64.trim());
        } catch (Exception e) {
            throw new IllegalArgumentException(
                    "LEDGER_RELEASE_PUBLIC_KEY 格式錯誤（須為 Ed25519 公鑰 Base64）");
        }
    }

    /** 產生更新簽章金鑰對並印出（私鑰僅印至主控台供離線保管，不寫檔）。 */
    static String[] generateReleaseKeyPairBase64() throws Exception {
        KeyPair pair = UpdateManager.generateSigningKeyPair();
        return new String[]{
                UpdateManager.publicKeyBase64(pair.getPublic()),
                Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded())};
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "--gen-release-key".equals(args[0])) {
            String[] pair = generateReleaseKeyPairBase64();
            System.out.println("更新簽章公鑰（設 LEDGER_RELEASE_PUBLIC_KEY）: " + pair[0]);
            System.out.println("更新簽章私鑰（離線保管、發布簽署用，勿上傳任何伺服器）: " + pair[1]);
            return;
        }
        if (args.length < 3) {
            System.err.println("用法: SystemServerMain <port> <dbPath> <keyStorePath> [bindAddress]");
            System.err.println("  或: SystemServerMain --gen-release-key");
            System.exit(2);
        }
        int port = Integer.parseInt(args[0]);
        String dbPath = args[1];
        Path keyStore = Path.of(args[2]);
        String pw = System.getenv("LEDGER_SYSTEM_KEYSTORE_PASSWORD");
        if (pw == null || pw.isEmpty()) {
            System.err.println("須設定環境變數 LEDGER_SYSTEM_KEYSTORE_PASSWORD");
            System.exit(2);
        }
        String adminUser = System.getenv("LEDGER_SYSTEM_ADMIN_USER");
        String adminPassword = System.getenv("LEDGER_SYSTEM_ADMIN_PASSWORD");
        if (adminUser == null || adminUser.isBlank()
                || adminPassword == null || adminPassword.isEmpty()) {
            System.err.println("須設定環境變數 LEDGER_SYSTEM_ADMIN_USER 與 "
                    + "LEDGER_SYSTEM_ADMIN_PASSWORD（初始系統管理員）");
            System.exit(2);
        }
        PublicKey releasePublicKey;
        try {
            releasePublicKey = parseReleasePublicKey(System.getenv("LEDGER_RELEASE_PUBLIC_KEY"));
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.exit(2);
            return;
        }
        TlsSupport.ensureSelfSignedKeyStore(keyStore, pw.toCharArray());
        System.out.println("系統server 憑證指紋（系統後台首次連線核對用）: "
                + TlsSupport.keyStoreFingerprint(keyStore, pw.toCharArray()));
        SystemServer server = new SystemServer(
                TlsSupport.serverContext(keyStore, pw.toCharArray()),
                dbPath, releasePublicKey, adminUser.trim(), adminPassword);
        InetAddress bind = CustomerServerMain.resolveBindAddress(
                args.length > 3 ? args[3] : null, System.getenv("LEDGER_SYSTEM_BIND"));
        int bound = server.start(port, bind);
        System.out.println("系統server 已啟動（" + bind.getHostAddress() + ":" + bound
                + "），Ctrl+C 結束");
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }
}
