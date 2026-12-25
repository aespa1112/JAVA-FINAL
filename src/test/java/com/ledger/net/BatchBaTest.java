package com.ledger.net;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.exception.BusinessException;
import com.ledger.model.OperatorRole;
import com.ledger.service.AuthService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Batch BA：CI actions 升版＋打包驗證 job（靜態檢查）、
 * GraceTracker 離線寬限接入連線流程（寬限內允許登入、
 * 逾寬限拒絕新登入、既有 session 不受影響、後台狀態可見）。
 */
public class BatchBaTest {

    private static final String TEST_DB_PATH = "data/test_batch_ba.db";
    private static final String SYS_DB = "data/test_ba_system.db";
    private static final Path KEYSTORE = Paths.get("data/test_ba_keystore.p12");
    private static final Path GRACE_FILE = Paths.get("data/test_ba_grace.txt");
    private static final char[] KS_PW = "ba-test-password".toCharArray();
    private static final Instant NOW = Instant.parse("2026-12-24T00:00:00Z");

    private CustomerServer server;
    private SystemServer systemServer;
    private int port;
    private String fingerprint;

    @BeforeEach
    void setUp() throws Exception {
        DbManager.closeCurrent();
        for (String suffix : new String[]{"", "-wal", "-shm"}) {
            Files.deleteIfExists(Paths.get(TEST_DB_PATH + suffix));
        }
        Files.deleteIfExists(Paths.get(SYS_DB));
        Files.deleteIfExists(KEYSTORE);
        Files.deleteIfExists(GRACE_FILE);
        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        AuthService auth = new AuthService();
        ensureUser(auth, "ba_checker", "BaChecker123", OperatorRole.CHECKER);
        SessionContext.clear();

        TlsSupport.ensureSelfSignedKeyStore(KEYSTORE, KS_PW);
        fingerprint = TlsSupport.keyStoreFingerprint(KEYSTORE, KS_PW);
        server = new CustomerServer(TlsSupport.serverContext(KEYSTORE, KS_PW), TEST_DB_PATH);
        server.setClockForTest(() -> NOW);
        port = server.start(0);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.close();
        if (systemServer != null) systemServer.close();
        SessionContext.clear();
    }

    private static void ensureUser(AuthService auth, String user, String pw, OperatorRole role) {
        try {
            auth.createUser(user, pw, user + " (BA 測試)", role, "admin");
        } catch (BusinessException e) {
            auth.resetPassword(user, pw, "admin");
            auth.setEnabled(user, true, "admin");
        }
    }

    private WorkstationClient connect() throws Exception {
        return WorkstationClient.connect("::1", port, fp -> fp.equals(fingerprint));
    }

    private void writeGraceLastSuccess(Instant lastSuccess) throws Exception {
        Files.writeString(GRACE_FILE, lastSuccess.toString());
    }

    /** 連結指向不可達埠（系統伺服器不可達情境）。 */
    private void configureUnreachableLink() {
        server.configureSystemLink(new CustomerServer.SystemLinkConfig(
                "::1", 1, "tenant-ba", "node-token-ba", "1.0.0",
                fp -> fp.equals(fingerprint), GRACE_FILE));
    }

    @Test
    @DisplayName("BA01: 系統伺服器不可達但在寬限內，新登入允許且後台見 GRACE")
    void ba01_graceWithinAllowsLogin() throws Exception {
        writeGraceLastSuccess(NOW.minus(Duration.ofDays(6)));
        configureUnreachableLink();
        CustomerServer.SystemLinkStatus status = server.refreshSystemLinkStatus();
        assertNotNull(status.lastError());
        assertEquals("GRACE", status.graceState());
        assertEquals(NOW.minus(Duration.ofDays(6)), status.graceLastSuccessAt());
        assertEquals(NOW.plus(Duration.ofDays(1)), status.graceExpiresAt());

        try (WorkstationClient checker = connect()) {
            checker.login("ba_checker", "BaChecker123");
            Payload link = checker.request(Protocol.MSG_SYSTEM_LINK_STATUS, Payload.create());
            assertEquals("GRACE", link.getString(Operations.F_GRACE_STATE));
            assertEquals(NOW.plus(Duration.ofDays(1)).toString(),
                    link.getString(Operations.F_GRACE_EXPIRES_AT));
            assertNull(link.getString(SystemServer.F_NODE_TOKEN));
        }
    }

    @Test
    @DisplayName("BA02: 逾寬限拒絕新登入並提示，既有 session 不受影響")
    void ba02_graceExpiredRejectsNewLogin() throws Exception {
        // 先在未設定連結時登入（既有 session）
        try (WorkstationClient existing = connect()) {
            existing.login("ba_checker", "BaChecker123");

            writeGraceLastSuccess(NOW.minus(Duration.ofDays(8)));
            configureUnreachableLink();
            CustomerServer.SystemLinkStatus status = server.refreshSystemLinkStatus();
            assertEquals("EXPIRED", status.graceState());

            // 既有連線仍可操作（不強制登出）
            Payload who = existing.request(Protocol.MSG_WHOAMI, Payload.create());
            assertTrue("ba_checker".equalsIgnoreCase(who.getString(Protocol.F_USERNAME)));

            // 新登入被拒，錯誤碼與訊息明確
            try (WorkstationClient fresh = connect()) {
                WorkstationClient.RemoteException ex = assertThrows(
                        WorkstationClient.RemoteException.class,
                        () -> fresh.login("ba_checker", "BaChecker123"));
                assertEquals(Protocol.ERR_TENANT_GRACE_EXPIRED, ex.errorCode);
                assertTrue(ex.getMessage().contains("寬限"), ex.getMessage());
                assertTrue(ex.getMessage().contains("既有連線不受影響"), ex.getMessage());
            }
        }
    }

    @Test
    @DisplayName("BA03/BE: 租戶明確停用立即拒絕新登入（不享寬限），恢復 ACTIVE 後 ONLINE")
    void ba03_disabledTenantGraceAndRecovery() throws Exception {
        KeyPair signingKeys = UpdateManager.generateSigningKeyPair();
        systemServer = new SystemServer(TlsSupport.serverContext(KEYSTORE, KS_PW), SYS_DB,
                signingKeys.getPublic(), "sysadmin", "SysAdmin123");
        int systemPort = systemServer.start(0);
        setTenantStatus(systemPort, "DISABLED");

        // Batch BE 政策變更（原 BA：停用享 7 天寬限）：明確 DISABLED
        // 立即拒絕新登入，即使最後 ACTIVE 僅 1 天前；既有 session 不踢。
        writeGraceLastSuccess(NOW.minus(Duration.ofDays(1)));
        try (WorkstationClient existing = connect()) {
            existing.login("ba_checker", "BaChecker123");
            server.configureSystemLink(new CustomerServer.SystemLinkConfig(
                    "::1", systemPort, "tenant-ba", "node-token-ba", "1.0.0",
                    fp -> fp.equals(fingerprint), GRACE_FILE));
            CustomerServer.SystemLinkStatus status = server.refreshSystemLinkStatus();
            assertEquals("DISABLED", status.tenantStatus());
            assertEquals("DISABLED", status.graceState());
            // DISABLED 心跳不得刷新寬限起算點
            assertEquals(NOW.minus(Duration.ofDays(1)).toString(),
                    Files.readString(GRACE_FILE).trim());
            Payload who = existing.request(Protocol.MSG_WHOAMI, Payload.create());
            assertTrue("ba_checker".equalsIgnoreCase(who.getString(Protocol.F_USERNAME)));
            try (WorkstationClient fresh = connect()) {
                WorkstationClient.RemoteException ex = assertThrows(
                        WorkstationClient.RemoteException.class,
                        () -> fresh.login("ba_checker", "BaChecker123"));
                assertEquals(Protocol.ERR_TENANT_GRACE_EXPIRED, ex.errorCode);
                assertTrue(ex.getMessage().contains("停用"), ex.getMessage());
                assertTrue(ex.getMessage().contains("既有連線不受影響"), ex.getMessage());
            }
        }

        // 最後 ACTIVE 逾 7 天：仍為 DISABLED（明確停用優先於寬限判斷）
        writeGraceLastSuccess(NOW.minus(Duration.ofDays(8)));
        CustomerServer.SystemLinkStatus status = server.refreshSystemLinkStatus();
        assertEquals("DISABLED", status.graceState());
        try (WorkstationClient fresh = connect()) {
            WorkstationClient.RemoteException ex = assertThrows(
                    WorkstationClient.RemoteException.class,
                    () -> fresh.login("ba_checker", "BaChecker123"));
            assertEquals(Protocol.ERR_TENANT_GRACE_EXPIRED, ex.errorCode);
            assertTrue(ex.getMessage().contains("停用"), ex.getMessage());
        }

        // 恢復 ACTIVE：心跳刷新 lastSuccess，ONLINE 可登入
        setTenantStatus(systemPort, "ACTIVE");
        status = server.refreshSystemLinkStatus();
        assertEquals("ONLINE", status.graceState());
        assertEquals(NOW, status.graceLastSuccessAt());
        try (WorkstationClient checker = connect()) {
            checker.login("ba_checker", "BaChecker123");
            Payload link = checker.request(Protocol.MSG_SYSTEM_LINK_STATUS, Payload.create());
            assertEquals("ONLINE", link.getString(Operations.F_GRACE_STATE));
        }
    }

    private void setTenantStatus(int systemPort, String tenantStatus) throws Exception {
        try (WorkstationClient sysAdmin = WorkstationClient.connect("::1", systemPort,
                fp -> fp.equals(fingerprint))) {
            sysAdmin.login("sysadmin", "SysAdmin123");
            Payload p = Payload.create()
                    .putString(SystemServer.F_TENANT_ID, "tenant-ba")
                    .putString(SystemServer.F_TENANT_STATUS, tenantStatus)
                    .putString(SystemServer.F_NODE_TOKEN, "node-token-ba");
            if ("DISABLED".equals(tenantStatus)) p.putBool(Protocol.F_CONFIRM, true);
            sysAdmin.request(Protocol.MSG_TENANT_SET_STATUS, p);
        }
    }

    @Test
    @DisplayName("BA04: ci.yml actions 升版與 release 打包驗證 job（靜態檢查）")
    void ba04_ciWorkflow() throws Exception {
        Path ci = null;
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path cand = dir.resolve(".github/workflows/ci.yml");
            if (Files.exists(cand)) { ci = cand; break; }
            Path sibling = dir.resolve("java-final/.github/workflows/ci.yml");
            if (Files.exists(sibling)) { ci = sibling; break; }
        }
        assertNotNull(ci, "CI workflow 應存在");
        String text = Files.readString(ci);
        assertTrue(text.contains("actions/checkout@v7"), "checkout 應升至 v7");
        assertTrue(text.contains("actions/setup-java@v6"), "setup-java 應升至 v6");
        assertFalse(text.contains("@v4"), "不得殘留 Node 20 世代 actions");
        assertTrue(text.contains("fetch-depth: 0"), "migration 測試需完整 git 歷史");
        assertTrue(text.contains("mvn -B test"));
        assertTrue(text.contains("mvn -B -Prelease package"), "打包 job 應實跑 release profile");
        for (String classifier : new String[]{"system-server", "system-admin",
                "customer-server", "customer-admin", "workstation"}) {
            assertTrue(text.contains(classifier), "應驗證 " + classifier + " fat jar");
        }
        assertTrue(text.contains("Main-Class"), "應驗證 fat jar Main-Class");
        assertTrue(text.contains("com.ledger.Launcher"), "應驗證桌面 jar Main-Class");
    }
}
