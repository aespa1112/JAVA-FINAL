package com.ledger.net;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.OperatorRole;
import com.ledger.service.AuthService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Batch AS：2026-12-24 專案健檢報告 10 項修正。
 * P1：遠端附件檔名淨化／不被暫存前綴污染、SystemServer HELLO 檢查與
 * admin session 逾時／登出／斷線清理、上傳分塊序號與 SHA-256 強制、
 * keytool 密碼改環境變數。P2：伺服器 close 斷線、重複登入舊 session
 * 失效、上傳／發布暫存 TTL、UI 靜態接線、下載長度邊界。
 * （P0 MigrationV17Test 基準 hash 與 P3 pom／.gitignore 不在此測。）
 */
public class BatchAsTest {

    private static final String TEST_DB_PATH = "data/test_batch_as.db";
    private static final String SYS_DB = "data/test_as_system.db";
    private static final Path KEYSTORE = Paths.get("data/test_as_keystore.p12");
    private static final char[] KS_PW = "as-test-password".toCharArray();

    private CustomerServer server;
    private SystemServer systemServer;
    private int port;
    private int systemPort;
    private static String fingerprint;
    private KeyPair signingKeys;
    private long cashAccountId;
    private long revenueAccountId;

    @BeforeAll
    static void initKeystore() throws Exception {
        Files.createDirectories(KEYSTORE.getParent());
        Files.deleteIfExists(KEYSTORE);
        TlsSupport.ensureSelfSignedKeyStore(KEYSTORE, KS_PW);
        fingerprint = TlsSupport.keyStoreFingerprint(KEYSTORE, KS_PW);
    }

    @BeforeEach
    void setUp() throws Exception {
        DbManager.closeCurrent();
        for (String suffix : new String[]{"", "-wal", "-shm"}) {
            Files.deleteIfExists(Paths.get(TEST_DB_PATH + suffix));
        }
        Files.deleteIfExists(Paths.get(SYS_DB));
        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        AuthService auth = new AuthService();
        ensureUser(auth, "as_maker", "AsMaker123", OperatorRole.MAKER);
        ensureUser(auth, "as_checker", "AsChecker123", OperatorRole.CHECKER);
        for (Account a : new AccountDao().findAll()) {
            if ("1101".equals(a.code())) cashAccountId = a.id();
            if (a.type().equals("REVENUE") && a.isLeaf() && revenueAccountId == 0) {
                revenueAccountId = a.id();
            }
        }
        assertTrue(cashAccountId > 0 && revenueAccountId > 0);
        SessionContext.clear();

        server = new CustomerServer(TlsSupport.serverContext(KEYSTORE, KS_PW), TEST_DB_PATH);
        port = server.start(0);
        signingKeys = UpdateManager.generateSigningKeyPair();
        systemServer = new SystemServer(TlsSupport.serverContext(KEYSTORE, KS_PW), SYS_DB,
                signingKeys.getPublic(), "sysadmin", "SysAdmin123");
        systemPort = systemServer.start(0);
    }

    @AfterEach
    void tearDown() {
        System.clearProperty("ledger.upload.ttlMillis");
        System.clearProperty("ledger.releaseUpload.ttlMillis");
        if (server != null) server.close();
        if (systemServer != null) systemServer.close();
        SessionContext.clear();
    }

    private static void ensureUser(AuthService auth, String user, String pw, OperatorRole role) {
        try {
            auth.createUser(user, pw, user + " (AS 測試)", role, "admin");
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
        c.login("as_maker", "AsMaker123");
        return c;
    }

    private long createDraft(WorkstationClient c) throws Exception {
        Payload created = c.request(Protocol.MSG_VOUCHER_CREATE_DRAFT, Payload.create()
                .putString(Operations.F_DATE, LocalDate.now().toString())
                .putString(Operations.F_SUMMARY, "AS 測試草稿")
                .putString(Operations.F_ENTRY, cashAccountId + "|100000|0|借")
                .putString(Operations.F_ENTRY, revenueAccountId + "|0|100000|貸"));
        long id = created.getLongOr(Operations.F_VOUCHER_ID, -1);
        assertTrue(id > 0);
        return id;
    }

    private static WorkstationClient.RemoteException expectBusiness(
            org.junit.jupiter.api.function.Executable exec) {
        WorkstationClient.RemoteException ex =
                assertThrows(WorkstationClient.RemoteException.class, exec);
        assertEquals(Protocol.ERR_BUSINESS, ex.errorCode,
                "應為業務錯誤而非內部錯誤: " + ex.getMessage());
        return ex;
    }

    // ---------- P1-2 檔名淨化 ----------

    @Test
    @DisplayName("AS01: 檔名淨化去路徑分隔符／控制字元，空白與 .. 拒絕（業務錯誤）")
    void as01_sanitizeFileName() {
        assertEquals("c.txt", Operations.sanitizeUploadFileName("a/b\\c.txt"));
        assertEquals("evil.txt", Operations.sanitizeUploadFileName("../../evil.txt"));
        assertEquals("ab.txt", Operations.sanitizeUploadFileName("a\u0001b\u007f.txt"));
        assertEquals("報告.pdf", Operations.sanitizeUploadFileName("  報告.pdf  "));
        for (String bad : new String[]{null, "", "   ", "///", "..", ".", "dir/..", "a..b.txt"}) {
            assertThrows(BusinessException.class,
                    () -> Operations.sanitizeUploadFileName(bad), "應拒絕: " + bad);
        }
    }

    @Test
    @DisplayName("AS02: 遠端附件上傳檔名不被暫存前綴污染，路徑與控制字元被淨化")
    void as02_uploadFileNameNotPolluted() throws Exception {
        try (WorkstationClient maker = maker()) {
            long voucherId = createDraft(maker);
            byte[] content = "AS 附件內容".getBytes(StandardCharsets.UTF_8);
            long attId = maker.uploadBytes("attachment:" + voucherId,
                    "..\\..\\evil\\as-clean.txt", content);
            assertTrue(attId > 0);
            maker.uploadBytes("attachment:" + voucherId, "a\u0002s-ctrl.txt", content);

            Payload list = maker.request(Protocol.MSG_ATTACHMENT_LIST, Payload.create()
                    .putLong(Operations.F_VOUCHER_ID, voucherId));
            List<String> lines = list.getStrings(Operations.F_ATTACHMENT_LINE);
            assertEquals(2, lines.size());
            assertTrue(lines.stream().anyMatch(l -> l.endsWith("|as-clean.txt|" + content.length)),
                    "原始檔名應為淨化後原名、無 ledger-upload 前綴: " + lines);
            assertTrue(lines.stream().anyMatch(l -> l.endsWith("|as-ctrl.txt|" + content.length)),
                    "控制字元應去除: " + lines);
            assertTrue(lines.stream().noneMatch(l -> l.contains("ledger-upload")));
        }
    }

    @Test
    @DisplayName("AS03: 空白／特殊檔名於 FILE_BEGIN 回業務錯誤（非 5001）")
    void as03_blankFileNameBusinessError() throws Exception {
        try (WorkstationClient maker = maker()) {
            byte[] content = "x".getBytes(StandardCharsets.UTF_8);
            for (String bad : new String[]{"", "   ", "///", ".."}) {
                expectBusiness(() -> maker.request(Protocol.MSG_FILE_BEGIN, Payload.create()
                        .putString(Operations.F_TARGET, "attachment:1")
                        .putString(Operations.F_FILE_NAME, bad)
                        .putLong(Operations.F_TOTAL_LEN, content.length)
                        .putString(Operations.F_SHA256, Operations.sha256Hex(content))));
            }
            // 缺 F_FILE_NAME 同樣業務錯誤
            expectBusiness(() -> maker.request(Protocol.MSG_FILE_BEGIN, Payload.create()
                    .putString(Operations.F_TARGET, "attachment:1")
                    .putLong(Operations.F_TOTAL_LEN, content.length)
                    .putString(Operations.F_SHA256, Operations.sha256Hex(content))));
        }
    }

    // ---------- P1-4 分塊序號／SHA-256／數字格式 ----------

    @Test
    @DisplayName("AS04: FILE_BEGIN 缺 F_SHA256 或空白拒絕（不得略過雜湊驗證）")
    void as04_missingSha256Rejected() throws Exception {
        try (WorkstationClient maker = maker()) {
            expectBusiness(() -> maker.request(Protocol.MSG_FILE_BEGIN, Payload.create()
                    .putString(Operations.F_TARGET, "attachment:1")
                    .putString(Operations.F_FILE_NAME, "a.txt")
                    .putLong(Operations.F_TOTAL_LEN, 3)));
            expectBusiness(() -> maker.request(Protocol.MSG_FILE_BEGIN, Payload.create()
                    .putString(Operations.F_TARGET, "attachment:1")
                    .putString(Operations.F_FILE_NAME, "a.txt")
                    .putLong(Operations.F_TOTAL_LEN, 3)
                    .putString(Operations.F_SHA256, "  ")));
        }
    }

    private String beginUpload(WorkstationClient c, String target, byte[] content)
            throws Exception {
        Payload begin = c.request(Protocol.MSG_FILE_BEGIN, Payload.create()
                .putString(Operations.F_TARGET, target)
                .putString(Operations.F_FILE_NAME, "chunk.txt")
                .putLong(Operations.F_TOTAL_LEN, content.length)
                .putString(Operations.F_SHA256, Operations.sha256Hex(content)));
        return begin.getString(Operations.F_UPLOAD_ID);
    }

    private void sendChunk(WorkstationClient c, String uploadId, long seq, byte[] data)
            throws Exception {
        c.request(Protocol.MSG_FILE_CHUNK, Payload.create()
                .putString(Operations.F_UPLOAD_ID, uploadId)
                .putLong(Operations.F_CHUNK_SEQ, seq)
                .putBytes(Operations.F_CHUNK_DATA, data));
    }

    @Test
    @DisplayName("AS05: 分塊亂序到達可組裝；重複序號、缺序號、不連續序號拒絕")
    void as05_chunkSequenceValidation() throws Exception {
        try (WorkstationClient maker = maker()) {
            long voucherId = createDraft(maker);
            byte[] content = "0123456789ABCDEF".getBytes(StandardCharsets.UTF_8);
            byte[] first = "01234567".getBytes(StandardCharsets.UTF_8);
            byte[] second = "89ABCDEF".getBytes(StandardCharsets.UTF_8);

            // 亂序（seq1 先到）仍可正確組裝
            String up1 = beginUpload(maker, "attachment:" + voucherId, content);
            sendChunk(maker, up1, 1, second);
            sendChunk(maker, up1, 0, first);
            Payload end = maker.request(Protocol.MSG_FILE_END, Payload.create()
                    .putString(Operations.F_UPLOAD_ID, up1));
            assertTrue(end.getLongOr(Operations.F_ATTACHMENT_ID, -1) > 0);

            // 重複序號拒絕
            String up2 = beginUpload(maker, "attachment:" + voucherId, content);
            sendChunk(maker, up2, 0, first);
            expectBusiness(() -> sendChunk(maker, up2, 0, first));

            // 缺 F_CHUNK_SEQ 拒絕
            expectBusiness(() -> maker.request(Protocol.MSG_FILE_CHUNK, Payload.create()
                    .putString(Operations.F_UPLOAD_ID, up2)
                    .putBytes(Operations.F_CHUNK_DATA, second)));

            // 不連續序號（0、2）於 END 拒絕
            String up3 = beginUpload(maker, "attachment:" + voucherId, content);
            sendChunk(maker, up3, 0, first);
            sendChunk(maker, up3, 2, second);
            expectBusiness(() -> maker.request(Protocol.MSG_FILE_END, Payload.create()
                    .putString(Operations.F_UPLOAD_ID, up3)));
        }
    }

    @Test
    @DisplayName("AS06: 分錄數字格式錯誤與上傳目標編號格式錯誤回業務錯誤（非 5001）")
    void as06_numberFormatBusinessError() throws Exception {
        try (WorkstationClient maker = maker()) {
            expectBusiness(() -> maker.request(Protocol.MSG_VOUCHER_CREATE_DRAFT, Payload.create()
                    .putString(Operations.F_DATE, LocalDate.now().toString())
                    .putString(Operations.F_SUMMARY, "格式錯誤")
                    .putString(Operations.F_ENTRY, "x|100|0|借")));
            byte[] content = "abc".getBytes(StandardCharsets.UTF_8);
            String up = beginUpload(maker, "attachment:abc", content);
            sendChunk(maker, up, 0, content);
            expectBusiness(() -> maker.request(Protocol.MSG_FILE_END, Payload.create()
                    .putString(Operations.F_UPLOAD_ID, up)));
        }
    }

    @Test
    @DisplayName("AS07: 上傳暫存逾 TTL 後存取回業務錯誤（暫存已清理）")
    void as07_uploadTtlExpiry() throws Exception {
        try (WorkstationClient maker = maker()) {
            System.setProperty("ledger.upload.ttlMillis", "1");
            try {
                byte[] content = "abc".getBytes(StandardCharsets.UTF_8);
                String up = beginUpload(maker, "attachment:1", content);
                Thread.sleep(30);
                expectBusiness(() -> sendChunk(maker, up, 0, content));
            } finally {
                System.clearProperty("ledger.upload.ttlMillis");
            }
        }
    }

    // ---------- P1-3 SystemServer HELLO／admin session ----------

    private Protocol.Frame rawRequest(SSLSocket socket, int msgType, int rid, Payload payload)
            throws Exception {
        Protocol.writeFrame(socket.getOutputStream(), msgType, rid, payload.encode());
        Protocol.Frame frame = Protocol.readFrame(socket.getInputStream());
        assertNotNull(frame, "伺服器應回應而非斷線");
        return frame;
    }

    private static long errorCode(Protocol.Frame frame) throws Exception {
        assertEquals(Protocol.MSG_ERROR, frame.msgType());
        return Payload.decode(frame.payload()).getLongOr(Protocol.F_ERROR_CODE, -1);
    }

    @Test
    @DisplayName("AS08: SystemServer 未 HELLO 的 LOGIN／節點／後台訊息一律 ERR_PROTOCOL，HELLO 後可登入")
    void as08_systemServerRequiresHello() throws Exception {
        try (SSLSocket socket = (SSLSocket) TlsSupport.clientContext(fp -> true)
                .getSocketFactory().createSocket("::1", systemPort)) {
            socket.setSoTimeout(5000);
            socket.startHandshake();
            assertEquals(Protocol.ERR_PROTOCOL, errorCode(rawRequest(socket,
                    Protocol.MSG_LOGIN, 1, Payload.create()
                            .putString(Protocol.F_USERNAME, "sysadmin")
                            .putString(CustomerServer.F_PASSWORD, "SysAdmin123"))));
            assertEquals(Protocol.ERR_PROTOCOL, errorCode(rawRequest(socket,
                    Protocol.MSG_NODE_HEARTBEAT, 2, Payload.create()
                            .putString(SystemServer.F_TENANT_ID, "tenant-a"))));
            assertEquals(Protocol.ERR_PROTOCOL, errorCode(rawRequest(socket,
                    Protocol.MSG_TENANT_LIST, 3, Payload.create())));
            assertEquals(Protocol.ERR_PROTOCOL, errorCode(rawRequest(socket,
                    Protocol.MSG_UPDATE_DOWNLOAD, 4, Payload.create()
                            .putString(SystemServer.F_VERSION, "1.0.0"))));
            // HELLO 後同一連線可正常登入
            Protocol.Frame hello = rawRequest(socket, Protocol.MSG_HELLO, 5, Payload.create()
                    .putLong(Protocol.F_VERSION_MAJOR, Protocol.VERSION_MAJOR));
            assertEquals(Protocol.MSG_HELLO_RESULT, hello.msgType());
            Protocol.Frame login = rawRequest(socket, Protocol.MSG_LOGIN, 6, Payload.create()
                    .putString(Protocol.F_USERNAME, "sysadmin")
                    .putString(CustomerServer.F_PASSWORD, "SysAdmin123"));
            assertEquals(Protocol.MSG_LOGIN_RESULT, login.msgType());
        }
    }

    @Test
    @DisplayName("AS09: 系統管理員登出後 token 立即失效")
    void as09_adminLogoutInvalidatesToken() throws Exception {
        try (WorkstationClient admin = connectSystem()) {
            Payload login = admin.login("sysadmin", "SysAdmin123");
            String token = login.getString(Protocol.F_SESSION_TOKEN);
            assertNotNull(token);
            admin.request(Protocol.MSG_TENANT_LIST, Payload.create());
            admin.logout();
            WorkstationClient.RemoteException ex = assertThrows(
                    WorkstationClient.RemoteException.class, () ->
                            admin.request(Protocol.MSG_TENANT_LIST, Payload.create()
                                    .putString(Protocol.F_SESSION_TOKEN, token)));
            assertEquals(Protocol.ERR_UNAUTHENTICATED, ex.errorCode);
        }
    }

    @Test
    @DisplayName("AS10: 系統管理員 session 閒置逾時失效（ERR_SESSION_EXPIRED）")
    void as10_adminIdleTimeout() throws Exception {
        Path shortDb = Paths.get("data/test_as_system_short.db");
        Files.deleteIfExists(shortDb);
        SystemServer shortServer = new SystemServer(
                TlsSupport.serverContext(KEYSTORE, KS_PW), shortDb.toString(),
                signingKeys.getPublic(), "sysadmin", "SysAdmin123",
                Duration.ofMillis(800)); // Batch AV：60ms 在節流 CPU 下首請求即逾時，放寬門檻意圖不變
        int shortPort = shortServer.start(0);
        try (WorkstationClient admin = WorkstationClient.connect("::1", shortPort,
                fp -> fp.equals(fingerprint))) {
            admin.login("sysadmin", "SysAdmin123");
            admin.request(Protocol.MSG_TENANT_LIST, Payload.create());
            Thread.sleep(1000);
            WorkstationClient.RemoteException ex = assertThrows(
                    WorkstationClient.RemoteException.class, () ->
                            admin.request(Protocol.MSG_TENANT_LIST, Payload.create()));
            assertEquals(Protocol.ERR_SESSION_EXPIRED, ex.errorCode);
        } finally {
            shortServer.close();
        }
    }

    @Test
    @DisplayName("AS11: 系統管理員斷線後 token 被清理失效")
    void as11_adminDisconnectCleanup() throws Exception {
        String token;
        try (WorkstationClient admin = connectSystem()) {
            token = admin.login("sysadmin", "SysAdmin123")
                    .getString(Protocol.F_SESSION_TOKEN);
            admin.request(Protocol.MSG_TENANT_LIST, Payload.create());
        } // 斷線
        try (WorkstationClient probe = connectSystem()) {
            long deadline = System.currentTimeMillis() + 5000;
            boolean cleaned = false;
            while (System.currentTimeMillis() < deadline) {
                try {
                    probe.request(Protocol.MSG_TENANT_LIST, Payload.create()
                            .putString(Protocol.F_SESSION_TOKEN, token));
                    Thread.sleep(50); // 伺服器尚未察覺斷線，稍候重試
                } catch (WorkstationClient.RemoteException e) {
                    assertEquals(Protocol.ERR_UNAUTHENTICATED, e.errorCode);
                    cleaned = true;
                    break;
                }
            }
            assertTrue(cleaned, "斷線後 admin token 應被清理");
        }
    }

    // ---------- P2 伺服器連線／session／TTL ----------

    @Test
    @DisplayName("AS12: 客戶伺服器同連線重複登入，舊 token 失效、新 token 有效")
    void as12_customerReloginInvalidatesOldToken() throws Exception {
        try (WorkstationClient c = connect()) {
            String oldToken = c.login("as_maker", "AsMaker123")
                    .getString(Protocol.F_SESSION_TOKEN);
            c.login("as_checker", "AsChecker123");
            WorkstationClient.RemoteException ex = assertThrows(
                    WorkstationClient.RemoteException.class, () ->
                            c.request(Protocol.MSG_WHOAMI, Payload.create()
                                    .putString(Protocol.F_SESSION_TOKEN, oldToken)));
            assertEquals(Protocol.ERR_UNAUTHENTICATED, ex.errorCode);
            Payload who = c.request(Protocol.MSG_WHOAMI, Payload.create());
            assertTrue("as_checker".equalsIgnoreCase(who.getString(Protocol.F_USERNAME)),
                    who.getString(Protocol.F_USERNAME));
        }
    }

    @Test
    @DisplayName("AS13: CustomerServer／SystemServer close() 關閉活躍連線")
    void as13_closeDisconnectsActiveClients() throws Exception {
        WorkstationClient customer = maker();
        WorkstationClient admin = connectSystem();
        admin.login("sysadmin", "SysAdmin123");
        try {
            server.close();
            systemServer.close();
            assertTimeoutPreemptively(Duration.ofSeconds(10), () ->
                    assertThrows(IOException.class, () ->
                            customer.request(Protocol.MSG_WHOAMI, Payload.create())));
            assertTimeoutPreemptively(Duration.ofSeconds(10), () ->
                    assertThrows(IOException.class, () ->
                            admin.request(Protocol.MSG_TENANT_LIST, Payload.create())));
        } finally {
            customer.close();
            admin.close();
        }
    }

    @Test
    @DisplayName("AS14: 分塊發布暫存逾 TTL 後存取拒絕")
    void as14_releaseUploadTtlExpiry() throws Exception {
        try (WorkstationClient admin = connectSystem()) {
            admin.login("sysadmin", "SysAdmin123");
            System.setProperty("ledger.releaseUpload.ttlMillis", "1");
            try {
                byte[] pkg = "pkg".getBytes(StandardCharsets.UTF_8);
                Payload begin = admin.request(Protocol.MSG_RELEASE_PUBLISH_BEGIN,
                        Payload.create()
                                .putString(SystemServer.F_VERSION, "9.9.9")
                                .putString(SystemServer.F_SIGNATURE, "AAAA")
                                .putBool(SystemServer.F_MANDATORY, false)
                                .putLong(Operations.F_TOTAL_LEN, pkg.length)
                                .putString(Operations.F_SHA256, Operations.sha256Hex(pkg)));
                String uploadId = begin.getString(Operations.F_UPLOAD_ID);
                Thread.sleep(30);
                expectBusiness(() -> admin.request(Protocol.MSG_RELEASE_PUBLISH_CHUNK,
                        Payload.create()
                                .putString(Operations.F_UPLOAD_ID, uploadId)
                                .putLong(Operations.F_CHUNK_SEQ, 0)
                                .putBytes(Operations.F_CHUNK_DATA, pkg)));
            } finally {
                System.clearProperty("ledger.releaseUpload.ttlMillis");
            }
        }
    }

    // ---------- P1-5 keytool ----------

    @Test
    @DisplayName("AS15: keytool 命令列不含密碼（-storepass:env），且憑證可正常產生")
    void as15_keytoolPasswordViaEnv() throws Exception {
        List<String> cmd = TlsSupport.keytoolCommand(Paths.get("data/any.p12"));
        assertTrue(cmd.contains("-storepass:env"));
        assertTrue(cmd.contains("-keypass:env"));
        assertTrue(cmd.contains(TlsSupport.KEYSTORE_PASSWORD_ENV));
        assertFalse(cmd.contains("-storepass"));
        assertFalse(cmd.contains("-keypass"));
        assertTrue(cmd.stream().noneMatch(a -> a.contains("as-secret-pw")));

        Path ks = Paths.get("data/test_as_keytool.p12");
        Files.deleteIfExists(ks);
        try {
            TlsSupport.ensureSelfSignedKeyStore(ks, "as-secret-pw".toCharArray());
            assertEquals(64, TlsSupport.keyStoreFingerprint(
                    ks, "as-secret-pw".toCharArray()).length());
        } finally {
            Files.deleteIfExists(ks);
        }
    }

    // ---------- P2 下載邊界／閒置判斷／UI 靜態接線 ----------

    @Test
    @DisplayName("AS16: 下載組裝長度邊界檢查轉 IOException")
    void as16_downloadBounds() throws Exception {
        byte[] content = "hello".getBytes(StandardCharsets.UTF_8);
        String sha = Operations.sha256Hex(content);
        assertArrayEquals(content, WorkstationClient.assembleDownload(
                List.of("hel".getBytes(StandardCharsets.UTF_8),
                        "lo".getBytes(StandardCharsets.UTF_8)), 5, sha));
        assertThrows(IOException.class, () ->
                WorkstationClient.assembleDownload(List.of(), -1, sha));
        assertThrows(IOException.class, () ->
                WorkstationClient.assembleDownload(List.of(content), 3, sha));
        assertThrows(IOException.class, () ->
                WorkstationClient.assembleDownload(List.of(content), 10, sha));
        assertThrows(IOException.class, () ->
                WorkstationClient.assembleDownload(List.of(content), 5, "0".repeat(64)));
        assertThrows(IOException.class, () ->
                WorkstationClient.assembleDownload(List.of(content), 5, null));
    }

    @Test
    @DisplayName("AS17: 閒置逾時判斷（排程備份 CHECKER 檢核共用）")
    void as17_idleExpiredLogic() {
        Instant now = Instant.now();
        assertFalse(CustomerServer.isIdleExpired(
                now.minus(Duration.ofMinutes(29)), now, Duration.ofMinutes(30)));
        assertTrue(CustomerServer.isIdleExpired(
                now.minus(Duration.ofMinutes(31)), now, Duration.ofMinutes(30)));
    }

    @Test
    @DisplayName("AS18: UI 靜態接線（scheduleTimer stop／CountDownLatch／登入失敗關連線／發布 null 檢查）")
    void as18_uiStaticWiring() throws Exception {
        Path repo = findRepoRoot();
        String main = Files.readString(
                repo.resolve("src/main/java/com/ledger/controller/MainController.java"));
        assertTrue(main.contains("private javafx.animation.Timeline scheduleTimer;"));
        assertTrue(main.split("scheduleTimer\\.stop\\(\\)", -1).length - 1 >= 2,
                "onLogout／onSwitchClient 皆須 stop()");
        for (String app : new String[]{"SystemAdminApp.java", "RemoteWorkstationApp.java"}) {
            String src = Files.readString(
                    repo.resolve("src/main/java/com/ledger/net/" + app));
            assertTrue(src.contains("CountDownLatch"), app);
            assertFalse(src.contains(".wait("), app + " 不應再用 wait/notify");
            assertTrue(src.contains("if (c != null) c.close();"),
                    app + " 登入失敗須關閉連線");
        }
        String admin = Files.readString(
                repo.resolve("src/main/java/com/ledger/net/SystemAdminApp.java"));
        assertTrue(admin.contains("pkgFile == null"), "發布前須檢查 packageFile null");
    }

    private static Path findRepoRoot() {
        List<Path> candidates = List.of(
                Paths.get(System.getProperty("user.home"), "workspace", "java-final"),
                Paths.get("").toAbsolutePath().resolve("../../java-final").normalize(),
                Paths.get("").toAbsolutePath());
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate.resolve(
                    "src/main/java/com/ledger/controller/MainController.java"))) {
                return candidate;
            }
        }
        fail("找不到 JAVA-FINAL 倉庫根目錄");
        return null;
    }
}
