package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.OperatorRole;
import com.ledger.net.CustomerServer;
import com.ledger.net.Operations;
import com.ledger.net.Payload;
import com.ledger.net.Protocol;
import com.ledger.net.SystemLink;
import com.ledger.net.SystemServer;
import com.ledger.net.TlsSupport;
import com.ledger.net.UpdateManager;
import com.ledger.net.WorkstationClient;
import com.ledger.service.AuthService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Batch AO：socket 限制修正。更新包分塊發布（&gt;256KiB、偽簽拒絕）、
 * 長尾操作接通（報表／稅務匯出串流／附註／資產／使用者／銷毀清單／
 * 本地租戶）、強制登出審計落 DB、§9 建議預設（排程備份 CHECKER
 * session 條件、離線寬限 7 天、多工作站並存、major 強制升級訊息、
 * 後台二次確認）。
 */
public class BatchAoTest {

    private static final String TEST_DB_PATH = "data/test_batch_ao.db";
    private static final String SYS_DB = "data/test_ao_system.db";
    private static final Path KEYSTORE = Paths.get("data/test_ao_keystore.p12");
    private static final char[] KS_PW = "ao-test-password".toCharArray();

    private CustomerServer server;
    private SystemServer systemServer;
    private int port;
    private int systemPort;
    private String fingerprint;
    private KeyPair signingKeys;
    private long cashAccountId;
    private long revenueAccountId;

    @BeforeEach
    void setUp() throws Exception {
        DbManager.closeCurrent();
        for (String suffix : new String[]{"", "-wal", "-shm"}) {
            Files.deleteIfExists(Paths.get(TEST_DB_PATH + suffix));
        }
        Files.deleteIfExists(Paths.get(SYS_DB));
        Files.deleteIfExists(KEYSTORE);
        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        AuthService auth = new AuthService();
        ensureUser(auth, "ao_maker", "AoMaker123", OperatorRole.MAKER);
        ensureUser(auth, "ao_checker", "AoChecker123", OperatorRole.CHECKER);
        for (Account a : new AccountDao().findAll()) {
            if ("1101".equals(a.code())) cashAccountId = a.id();
            if (a.type().equals("REVENUE") && a.isLeaf() && revenueAccountId == 0) {
                revenueAccountId = a.id();
            }
        }
        assertTrue(cashAccountId > 0 && revenueAccountId > 0);
        SessionContext.clear();

        TlsSupport.ensureSelfSignedKeyStore(KEYSTORE, KS_PW);
        fingerprint = TlsSupport.keyStoreFingerprint(KEYSTORE, KS_PW);
        server = new CustomerServer(TlsSupport.serverContext(KEYSTORE, KS_PW), TEST_DB_PATH);
        port = server.start(0);
        signingKeys = UpdateManager.generateSigningKeyPair();
        systemServer = new SystemServer(TlsSupport.serverContext(KEYSTORE, KS_PW), SYS_DB,
                signingKeys.getPublic(), "sysadmin", "SysAdmin123");
        systemPort = systemServer.start(0);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.close();
        if (systemServer != null) systemServer.close();
        SessionContext.clear();
    }

    private static void ensureUser(AuthService auth, String user, String pw, OperatorRole role) {
        try {
            auth.createUser(user, pw, user + " (AO 測試)", role, "admin");
        } catch (BusinessException e) {
            auth.resetPassword(user, pw, "admin");
            auth.setEnabled(user, true, "admin");
        }
    }

    private WorkstationClient connect() throws Exception {
        return WorkstationClient.connect("::1", port, fp -> fp.equals(fingerprint));
    }

    private WorkstationClient connectSystem() throws Exception {
        return WorkstationClient.connect("::1", systemPort, fp -> fp.equals(fingerprint));
    }

    private WorkstationClient maker() throws Exception {
        WorkstationClient c = connect();
        c.login("ao_maker", "AoMaker123");
        return c;
    }

    private WorkstationClient checker() throws Exception {
        WorkstationClient c = connect();
        c.login("ao_checker", "AoChecker123");
        return c;
    }

    private WorkstationClient admin() throws Exception {
        WorkstationClient c = connect();
        c.login("admin", "admin123");
        return c;
    }

    private void publishChunked(WorkstationClient sysAdmin, String version, byte[] pkg,
                                String signature, boolean mandatory, boolean confirm)
            throws Exception {
        Payload begin = Payload.create()
                .putString(SystemServer.F_VERSION, version)
                .putString(SystemServer.F_SIGNATURE, signature)
                .putBool(SystemServer.F_MANDATORY, mandatory)
                .putLong(Operations.F_TOTAL_LEN, pkg.length)
                .putString(Operations.F_SHA256, UpdateManager.sha256Hex(pkg));
        if (confirm) begin.putBool(Protocol.F_CONFIRM, true);
        String uploadId = sysAdmin.request(Protocol.MSG_RELEASE_PUBLISH_BEGIN, begin)
                .getString(Operations.F_UPLOAD_ID);
        assertNotNull(uploadId);
        int seq = 0;
        for (int pos = 0; pos < pkg.length; pos += 256 * 1024) {
            int len = Math.min(256 * 1024, pkg.length - pos);
            byte[] chunk = new byte[len];
            System.arraycopy(pkg, pos, chunk, 0, len);
            sysAdmin.request(Protocol.MSG_RELEASE_PUBLISH_CHUNK, Payload.create()
                    .putString(Operations.F_UPLOAD_ID, uploadId)
                    .putLong(Operations.F_CHUNK_SEQ, seq++)
                    .putBytes(Operations.F_CHUNK_DATA, chunk));
        }
        sysAdmin.request(Protocol.MSG_RELEASE_PUBLISH_END, Payload.create()
                .putString(Operations.F_UPLOAD_ID, uploadId));
    }

    @Test
    @DisplayName("AO01: 分塊發布 >256KiB 包成功下載核對；偽簽拒絕；mandatory 無二次確認拒絕")
    void ao01_chunkedPublish() throws Exception {
        byte[] pkg = new byte[600_000];
        for (int i = 0; i < pkg.length; i++) pkg[i] = (byte) (i % 251);
        String signature = UpdateManager.sign(signingKeys.getPrivate(), "2.0.0", pkg);
        try (WorkstationClient sysAdmin = connectSystem();
             SystemLink link = SystemLink.connect("::1", systemPort,
                     fp -> fp.equals(fingerprint))) {
            sysAdmin.login("sysadmin", "SysAdmin123");

            // mandatory 無 confirm=true 應拒絕（§9 預設 (e)）
            WorkstationClient.RemoteException ex = assertThrows(
                    WorkstationClient.RemoteException.class, () ->
                            publishChunked(sysAdmin, "2.0.0", pkg, signature, true, false));
            assertEquals(Protocol.ERR_BUSINESS, ex.errorCode);
            assertTrue(ex.getMessage().contains("二次確認"));

            // 偽簽（以其他版本簽章）分塊發布應於 END 拒絕
            String badSig = UpdateManager.sign(signingKeys.getPrivate(), "9.9.9", pkg);
            WorkstationClient.RemoteException bad = assertThrows(
                    WorkstationClient.RemoteException.class, () ->
                            publishChunked(sysAdmin, "2.0.0", pkg, badSig, false, false));
            assertEquals(Protocol.ERR_FORBIDDEN, bad.errorCode);

            // 正確分塊發布（mandatory＋二次確認）→ 下載核對內容與簽章
            publishChunked(sysAdmin, "2.0.0", pkg, signature, true, true);
            // Batch AV 第 4 項：節點 token 核發後才可下載
            sysAdmin.request(Protocol.MSG_TENANT_SET_STATUS, Payload.create()
                    .putString(SystemServer.F_TENANT_ID, "tenant-a")
                    .putString(SystemServer.F_TENANT_STATUS, "ACTIVE")
                    .putString(SystemServer.F_NODE_TOKEN, "node-token-a"));
            link.withNodeCredentials("tenant-a", "node-token-a");
            var downloaded = link.downloadUpdate("2.0.0");
            assertArrayEquals(pkg, downloaded.packageBytes());
            assertEquals(signature, downloaded.signatureBase64());
            Payload releases = sysAdmin.request(Protocol.MSG_RELEASE_LIST, Payload.create());
            assertTrue(releases.getStrings(SystemServer.F_RELEASE_LINE).stream()
                    .anyMatch(l -> l.startsWith("2.0.0|")));

            // 總長超過 64 MiB 上限於 BEGIN 拒絕
            assertThrows(WorkstationClient.RemoteException.class, () ->
                    sysAdmin.request(Protocol.MSG_RELEASE_PUBLISH_BEGIN, Payload.create()
                            .putString(SystemServer.F_VERSION, "3.0.0")
                            .putString(SystemServer.F_SIGNATURE, signature)
                            .putLong(Operations.F_TOTAL_LEN,
                                    SystemServer.MAX_RELEASE_PACKAGE_BYTES + 1)
                            .putString(Operations.F_SHA256, UpdateManager.sha256Hex(pkg))));
        }
    }

    @Test
    @DisplayName("AO02: 報表查詢（TRIAL/BS/IS/GL）與稅務匯出串流（VAT401_CSV/WH_CSV）")
    void ao02_reportAndTaxExport() throws Exception {
        String today = LocalDate.now().toString();
        try (WorkstationClient maker = maker(); WorkstationClient checker = checker()) {
            Payload created = maker.request(Protocol.MSG_VOUCHER_CREATE_DRAFT, Payload.create()
                    .putString(Operations.F_DATE, today)
                    .putString(Operations.F_SUMMARY, "AO 報表測試")
                    .putString(Operations.F_ENTRY, cashAccountId + "|100000|0|借")
                    .putString(Operations.F_ENTRY, revenueAccountId + "|0|100000|貸"));
            long voucherId = created.getLongOr(Operations.F_VOUCHER_ID, -1);
            checker.request(Protocol.MSG_VOUCHER_POST, Payload.create()
                    .putLong(Operations.F_VOUCHER_ID, voucherId));

            String start = today.substring(0, 8) + "01";
            Payload trial = maker.request(Protocol.MSG_REPORT_QUERY, Payload.create()
                    .putString(Operations.F_KIND, "TRIAL")
                    .putString(Operations.F_START_DATE, start)
                    .putString(Operations.F_END_DATE, today));
            assertTrue(trial.getStrings(Operations.F_LINE).stream()
                    .anyMatch(l -> l.startsWith("1101|")), trial.getStrings(Operations.F_LINE).toString());
            for (String kind : new String[]{"BS", "IS", "CF", "EQUITY"}) {
                Payload r = maker.request(Protocol.MSG_REPORT_QUERY, Payload.create()
                        .putString(Operations.F_KIND, kind)
                        .putString(Operations.F_START_DATE, start)
                        .putString(Operations.F_END_DATE, today));
                assertFalse(r.getStrings(Operations.F_LINE).isEmpty(), kind);
            }
            Payload gl = maker.request(Protocol.MSG_REPORT_QUERY, Payload.create()
                    .putString(Operations.F_KIND, "GL")
                    .putLong(Operations.F_ACCOUNT_ID, cashAccountId)
                    .putString(Operations.F_START_DATE, start)
                    .putString(Operations.F_END_DATE, today));
            assertTrue(gl.getStrings(Operations.F_LINE).stream()
                    .anyMatch(l -> l.contains("100000")));

            int rocYear = LocalDate.now().getYear() - 1911;
            Map<String, byte[]> vat = maker.downloadFiles(Protocol.MSG_TAX_EXPORT, Payload.create()
                    .putString(Operations.F_KIND, "VAT401_CSV")
                    .putString(Operations.F_GUI, "22099131")
                    .putString(Operations.F_COMPANY, "測試商行")
                    .putLong(Operations.F_YEAR, rocYear)
                    .putLong(Operations.F_PERIOD, (LocalDate.now().getMonthValue() - 1) / 2 + 1));
            assertEquals(1, vat.size());
            String vatCsv = new String(vat.values().iterator().next(), StandardCharsets.UTF_8);
            assertTrue(vatCsv.contains("22099131"));

            Map<String, byte[]> wh = maker.downloadFiles(Protocol.MSG_TAX_EXPORT, Payload.create()
                    .putString(Operations.F_KIND, "WH_CSV")
                    .putString(Operations.F_GUI, "22099131")
                    .putString(Operations.F_COMPANY, "測試商行")
                    .putString(Operations.F_ROWS_TEXT,
                            "王小明|A123456789|RENT|" + today + "|30000|3000"));
            String whCsv = new String(wh.values().iterator().next(), StandardCharsets.UTF_8);
            assertTrue(whCsv.contains("INTERNAL_ESTIMATE_ONLY"));
        }
    }

    @Test
    @DisplayName("AO03: 附註儲存/清單、資產取得/清單/折舊、使用者管理、銷毀清單、本地租戶授權")
    void ao03_longTailOperations() throws Exception {
        String today = LocalDate.now().toString();
        int year = LocalDate.now().getYear();
        try (WorkstationClient maker = maker(); WorkstationClient checker = checker();
             WorkstationClient admin = admin()) {
            // 附註
            maker.request(Protocol.MSG_NOTE_SAVE, Payload.create()
                    .putLong(Operations.F_YEAR, year)
                    .putString(Operations.F_NOTE_TYPE, "GENERAL")
                    .putString(Operations.F_TITLE, "AO 附註")
                    .putString(Operations.F_CONTENT, "AO 遠端附註內容"));
            Payload notes = maker.request(Protocol.MSG_NOTE_LIST, Payload.create()
                    .putLong(Operations.F_YEAR, year));
            assertTrue(notes.getStrings(Operations.F_LINE).stream()
                    .anyMatch(l -> l.contains("GENERAL") && l.contains("AO 遠端附註內容")));

            // 資產取得→清單→折舊草稿
            maker.request(Protocol.MSG_ASSET_ACQUIRE, Payload.create()
                    .putString(Operations.F_ASSET_CODE, "FA-AO01")
                    .putString(Operations.F_ASSET_NAME, "AO 測試資產")
                    .putString(Operations.F_ASSET_ACCOUNT, "1401")
                    .putLong(Operations.F_COST_MINOR, 120_000)
                    .putLong(Operations.F_LIFE_MONTHS, 12)
                    .putString(Operations.F_ACCUM_ACCOUNT, "1511")
                    .putString(Operations.F_EXPENSE_ACCOUNT, "5208")
                    .putString(Operations.F_DATE, today)
                    .putString(Operations.F_PAYMENT_ACCOUNT, "1101"));
            Payload assets = maker.request(Protocol.MSG_ASSET_LIST, Payload.create());
            assertTrue(assets.getStrings(Operations.F_LINE).stream()
                    .anyMatch(l -> l.startsWith("FA-AO01|") && l.contains("ACTIVE")));
            Payload dep = maker.request(Protocol.MSG_ASSET_DEPRECIATE, Payload.create()
                    .putString(Operations.F_ASSET_CODE, "FA-AO01")
                    .putString(Operations.F_DATE, today));
            assertFalse(dep.getStrings(Operations.F_LINE).isEmpty());

            // 使用者管理（ADMIN 強制：MAKER 清單拒絕、建立拒絕）
            assertThrows(WorkstationClient.RemoteException.class, () ->
                    maker.request(Protocol.MSG_USER_LIST, Payload.create()));
            assertThrows(WorkstationClient.RemoteException.class, () ->
                    maker.request(Protocol.MSG_USER_CREATE, Payload.create()
                            .putString(Protocol.F_USERNAME, "ao_hacker")
                            .putString(CustomerServer.F_PASSWORD, "AoHacker123")
                            .putString(Protocol.F_ROLE, "MAKER")));
            admin.request(Protocol.MSG_USER_CREATE, Payload.create()
                    .putString(Protocol.F_USERNAME, "ao_new1")
                    .putString(CustomerServer.F_PASSWORD, "AoNew12345")
                    .putString(Protocol.F_DISPLAY_NAME, "AO 新人")
                    .putString(Protocol.F_ROLE, "AUDITOR"));
            Payload users = admin.request(Protocol.MSG_USER_LIST, Payload.create());
            assertTrue(users.getStrings(Operations.F_LINE).stream()
                    .anyMatch(l -> l.startsWith("ao_new1|") && l.contains("AUDITOR")));
            admin.request(Protocol.MSG_USER_SET_ENABLED, Payload.create()
                    .putString(Protocol.F_USERNAME, "ao_new1")
                    .putBool(Operations.F_ENABLED, false));

            // 銷毀清單（空清單亦為成功回應）
            Payload destruction = checker.request(Protocol.MSG_DESTRUCTION_LIST, Payload.create());
            assertNotNull(destruction);

            // AQ：銷毀申請類型參數（F_KIND）——LEDGER 路由至帳冊銷毀
            // （BOOK 閘門拒絕未屆期年度）、未知類型拒絕、缺省 RETENTION
            // 向後相容（同以閘門拒絕呈現，不建立批次）。
            var ledgerDenied = assertThrows(WorkstationClient.RemoteException.class, () ->
                    checker.request(Protocol.MSG_DESTRUCTION_REQUEST, Payload.create()
                            .putString(Operations.F_KIND, "LEDGER")
                            .putLong(Operations.F_YEAR, year)
                            .putString(Operations.F_REASON, "AQ socket 測試")));
            assertTrue(ledgerDenied.getMessage().contains("未了結")
                    || ledgerDenied.getMessage().contains("保存年限")
                    || ledgerDenied.getMessage().contains("決算完成日"),
                    ledgerDenied.getMessage());
            var unknownKind = assertThrows(WorkstationClient.RemoteException.class, () ->
                    checker.request(Protocol.MSG_DESTRUCTION_REQUEST, Payload.create()
                            .putString(Operations.F_KIND, "BOGUS")
                            .putLong(Operations.F_YEAR, year)
                            .putString(Operations.F_REASON, "AQ socket 測試")));
            assertTrue(unknownKind.getMessage().contains("未知銷毀類型"),
                    unknownKind.getMessage());
            assertThrows(WorkstationClient.RemoteException.class, () ->
                    checker.request(Protocol.MSG_DESTRUCTION_REQUEST, Payload.create()
                            .putLong(Operations.F_YEAR, year)
                            .putString(Operations.F_REASON, "AQ socket 測試")));

            // 本地租戶授權（ADMIN）
            admin.request(Protocol.MSG_TENANT_GRANT, Payload.create()
                    .putString(Operations.F_TENANT_LOCAL_ID, "ao_tenant_ao")
                    .putString(Operations.F_NOTE, "AO 測試租戶"));
            admin.request(Protocol.MSG_TENANT_GRANT_USER, Payload.create()
                    .putString(Protocol.F_USERNAME, "ao_maker")
                    .putString(Operations.F_TENANT_LOCAL_ID, "ao_tenant_ao"));
            Payload tenants = admin.request(Protocol.MSG_TENANT_LIST_LOCAL, Payload.create());
            assertTrue(tenants.getStrings(Operations.F_LINE).stream()
                    .anyMatch(l -> l.startsWith("ao_tenant_ao|1|")));
            admin.request(Protocol.MSG_TENANT_REVOKE, Payload.create()
                    .putString(Operations.F_TENANT_LOCAL_ID, "ao_tenant_ao"));
            Payload tenantsAfter = admin.request(Protocol.MSG_TENANT_LIST_LOCAL, Payload.create());
            assertTrue(tenantsAfter.getStrings(Operations.F_LINE).stream()
                    .anyMatch(l -> l.startsWith("ao_tenant_ao|0|")));
            assertThrows(WorkstationClient.RemoteException.class, () ->
                    maker.request(Protocol.MSG_TENANT_LIST_LOCAL, Payload.create()));
        }
    }

    @Test
    @DisplayName("AO04: 強制登出審計落 DB＋同使用者多工作站並存＋排程備份 CHECKER 條件")
    void ao04_forceLogoutAuditMultiSessionScheduledBackup() throws Exception {
        // 無 CHECKER session 時排程備份不執行
        assertNull(server.checkScheduledBackup());
        try (WorkstationClient maker1 = maker(); WorkstationClient maker2 = maker();
             WorkstationClient admin = admin()) {
            // 同使用者兩 session 並存（§9 預設 (c)）：皆可操作
            assertEquals("Ao_maker",
                    maker1.request(Protocol.MSG_WHOAMI, Payload.create())
                            .getString(Protocol.F_USERNAME));
            assertEquals("Ao_maker",
                    maker2.request(Protocol.MSG_WHOAMI, Payload.create())
                            .getString(Protocol.F_USERNAME));

            Payload removed = admin.request(Protocol.MSG_FORCE_LOGOUT, Payload.create()
                    .putString(CustomerServer.F_TARGET_USERNAME, "Ao_maker"));
            assertEquals(2, removed.getLongOr(Protocol.F_STATUS, -1));

            // 審計落 DB：action=FORCE_LOGOUT、operator=Admin、detail 含 target/removed
            try (Connection conn = DbManager.get();
                 PreparedStatement ps = conn.prepareStatement(
                         "SELECT operator, new_data FROM audit_log WHERE action='FORCE_LOGOUT' "
                                 + "ORDER BY id DESC LIMIT 1");
                 ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "應有 FORCE_LOGOUT 審計列");
                assertEquals("Admin", rs.getString(1));
                assertTrue(rs.getString(2).contains("target=Ao_maker"));
                assertTrue(rs.getString(2).contains("removed=2"));
            }
        }
        try (WorkstationClient checker = checker()) {
            // 有 CHECKER session：排程檢查執行（結果依排程設定，可能 DISABLED/NOT_DUE）
            assertNotNull(server.checkScheduledBackup());
        }
    }

    @Test
    @DisplayName("AO05: 離線寬限 7 天（寬限內 GRACE、逾限拋例外、無紀錄 fail-closed）＋停用租戶二次確認拒絕")
    void ao05_graceTrackerAndSecondConfirm() throws Exception {
        Path state = Files.createTempDirectory("ao-grace-").resolve("last-success.txt");
        SystemLink.GraceTracker tracker = new SystemLink.GraceTracker(state);
        Instant now = Instant.parse("2026-12-23T00:00:00Z");
        // 無紀錄 fail-closed
        assertThrows(SystemLink.GraceTracker.GraceExpiredException.class,
                () -> tracker.checkOffline(now));
        tracker.recordSuccess(now.minus(java.time.Duration.ofDays(6)));
        assertEquals(SystemLink.GraceTracker.Status.GRACE, tracker.checkOffline(now));
        tracker.recordSuccess(now.minus(java.time.Duration.ofDays(7)));
        assertEquals(SystemLink.GraceTracker.Status.GRACE, tracker.checkOffline(now));
        tracker.recordSuccess(now.minus(java.time.Duration.ofDays(8)));
        assertThrows(SystemLink.GraceTracker.GraceExpiredException.class,
                () -> tracker.checkOffline(now));
        assertEquals(SystemLink.GraceTracker.Status.ONLINE, tracker.recordOnline(now));
        assertEquals(now, tracker.lastSuccess());

        // 停用租戶無 confirm=true 拒絕、帶確認成功（§9 預設 (e)）
        try (WorkstationClient sysAdmin = connectSystem()) {
            sysAdmin.login("sysadmin", "SysAdmin123");
            sysAdmin.request(Protocol.MSG_TENANT_SET_STATUS, Payload.create()
                    .putString(SystemServer.F_TENANT_ID, "tenant-ao")
                    .putString(SystemServer.F_TENANT_STATUS, "ACTIVE"));
            WorkstationClient.RemoteException ex = assertThrows(
                    WorkstationClient.RemoteException.class, () ->
                            sysAdmin.request(Protocol.MSG_TENANT_SET_STATUS, Payload.create()
                                    .putString(SystemServer.F_TENANT_ID, "tenant-ao")
                                    .putString(SystemServer.F_TENANT_STATUS, "DISABLED")));
            assertEquals(Protocol.ERR_BUSINESS, ex.errorCode);
            assertTrue(ex.getMessage().contains("二次確認"));
            sysAdmin.request(Protocol.MSG_TENANT_SET_STATUS, Payload.create()
                    .putString(SystemServer.F_TENANT_ID, "tenant-ao")
                    .putString(SystemServer.F_TENANT_STATUS, "DISABLED")
                    .putBool(Protocol.F_CONFIRM, true));
        }
    }
}
