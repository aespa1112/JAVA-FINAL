package com.ledger.net;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.function.Predicate;

/**
 * 客戶伺服器啟動入口（Batch AK 骨架、AZ 五單元拆分 headless 單元）。
 * 用法：{@code CustomerServerMain <port> <dbPath> <keyStorePath> [bindAddress]}
 * keystore 密碼由環境變數 LEDGER_SERVER_KEYSTORE_PASSWORD 提供（不入 log）；
 * keystore 不存在時產生自簽憑證並印出指紋供工作站首次釘選核對。
 * Batch AU 第 2 項：綁定位址可由第 4 個 CLI 參數或環境變數
 * LEDGER_SERVER_BIND 指定（區網部署填伺服器區網 IP）；未設定維持
 * loopback ::1（fail-safe，不預設對外開放）。
 *
 * <p>Batch AZ 系統伺服器連結（選配，全部設定才啟用心跳）：
 * LEDGER_SYSTEM_HOST／LEDGER_SYSTEM_PORT／LEDGER_TENANT_ID／
 * LEDGER_NODE_TOKEN（系統後台核發，不入 log）／LEDGER_CURRENT_VERSION
 * （預設 1.0.0）。系統server 憑證指紋以 PinnedFingerprints 釘選
 * （首次連線自動釘選並印出指紋供核對，變更即拒絕——headless 無
 * 人工確認介面，首次釘選須由管理員核對主控台指紋與系統server
 * 顯示一致；不一致時刪除釘選檔後重啟）。僅交換租戶／版本，
 * 帳務資料不上系統server。</p>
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

    /**
     * 系統連結設定解析（Batch AZ）：host／tenant／token 任一缺失回
     * null（未設定，不啟用心跳）；port 缺失預設 8444、version 預設
     * 1.0.0。token 僅存於設定物件，不印出。
     */
    static CustomerServer.SystemLinkConfig systemLinkConfig(
            String host, String portText, String tenantId, String nodeToken,
            String currentVersion, Predicate<String> fingerprintAcceptor) {
        return systemLinkConfig(host, portText, tenantId, nodeToken, currentVersion,
                fingerprintAcceptor, null);
    }

    /**
     * 同上，另可指定離線寬限狀態檔（Batch BA，env
     * LEDGER_GRACE_STATE_FILE）；未指定用預設
     * ~/.ledger_security/system-link-grace-&lt;tenant&gt;.txt。
     */
    static CustomerServer.SystemLinkConfig systemLinkConfig(
            String host, String portText, String tenantId, String nodeToken,
            String currentVersion, Predicate<String> fingerprintAcceptor,
            String graceStateFile) {
        if (host == null || host.isBlank() || tenantId == null || tenantId.isBlank()
                || nodeToken == null || nodeToken.isBlank()) {
            return null;
        }
        int port = 8444;
        if (portText != null && !portText.isBlank()) {
            port = Integer.parseInt(portText.trim());
        }
        String version = (currentVersion == null || currentVersion.isBlank())
                ? "1.0.0" : currentVersion.trim();
        if (graceStateFile == null || graceStateFile.isBlank()) {
            return new CustomerServer.SystemLinkConfig(host.trim(), port, tenantId.trim(),
                    nodeToken, version, fingerprintAcceptor);
        }
        return new CustomerServer.SystemLinkConfig(host.trim(), port, tenantId.trim(),
                nodeToken, version, fingerprintAcceptor,
                Path.of(graceStateFile.trim()));
    }

    /** 系統server 指紋釘選判斷（首次自動釘選並印出、變更拒絕）。 */
    static Predicate<String> systemFingerprintAcceptor(String host, int port) {
        PinnedFingerprints pins = new PinnedFingerprints();
        return fp -> {
            try {
                PinnedFingerprints.Verdict verdict = pins.verify(host, port, fp);
                if (verdict == PinnedFingerprints.Verdict.MATCH) return true;
                if (verdict == PinnedFingerprints.Verdict.MISMATCH) {
                    System.err.println("警告：系統server 憑證指紋與釘選不符，"
                            + "疑似中間人攻擊，已拒絕連線");
                    return false;
                }
                pins.pin(host, port, fp);
                System.out.println("系統server 憑證指紋（首次釘選，請與系統server "
                        + "主控台顯示核對）: " + fp);
                return true;
            } catch (Exception e) {
                return false;
            }
        };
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
        String fingerprint = TlsSupport.keyStoreFingerprint(keyStore, pw.toCharArray());
        System.out.println("伺服器憑證指紋（工作站首次連線核對用）: " + fingerprint);
        CustomerServer server = new CustomerServer(
                TlsSupport.serverContext(keyStore, pw.toCharArray()), dbPath);
        server.setCertFingerprint(fingerprint);
        InetAddress bind = resolveBindAddress(args.length > 3 ? args[3] : null,
                System.getenv("LEDGER_SERVER_BIND"));
        int bound = server.start(port, bind);
        System.out.println("客戶伺服器已啟動（" + bind.getHostAddress() + ":" + bound + "），Ctrl+C 結束");
        String systemHost = System.getenv("LEDGER_SYSTEM_HOST");
        String systemPort = System.getenv("LEDGER_SYSTEM_PORT");
        int systemPortNum = (systemPort == null || systemPort.isBlank())
                ? 8444 : Integer.parseInt(systemPort.trim());
        CustomerServer.SystemLinkConfig link = systemLinkConfig(
                systemHost, systemPort, System.getenv("LEDGER_TENANT_ID"),
                System.getenv("LEDGER_NODE_TOKEN"), System.getenv("LEDGER_CURRENT_VERSION"),
                systemHost == null ? fp -> false
                        : systemFingerprintAcceptor(systemHost.trim(), systemPortNum),
                System.getenv("LEDGER_GRACE_STATE_FILE"));
        if (link != null) {
            server.configureSystemLink(link);
            System.out.println("系統伺服器連結已啟用（租戶 " + link.tenantId()
                    + "，每 60 秒心跳）");
        }
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }
}
