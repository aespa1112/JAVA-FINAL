package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.exception.BusinessException;
import com.ledger.model.OperatorRole;
import com.ledger.net.CustomerServer;
import com.ledger.net.Payload;
import com.ledger.net.Protocol;
import com.ledger.net.TlsSupport;
import com.ledger.net.WorkstationClient;
import com.ledger.service.AuthService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLSocket;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Batch AK：socket 協定層＋客戶伺服器骨架。
 * 幀／payload 編解碼、TLS 回環＋指紋釘選、登入端到端、未授權拒絕、
 * 版本不符拒絕、工作站管理權限、警告→確認→重送。
 */
public class BatchAkTest {

    private static final String TEST_DB_PATH = "data/test_batch_ak.db";
    private static final Path KEYSTORE = Paths.get("data/test_ak_keystore.p12");
    private static final char[] KS_PW = "ak-test-password".toCharArray();

    private CustomerServer server;
    private int port;
    private String fingerprint;

    @BeforeEach
    void setUp() throws Exception {
        DbManager.closeCurrent();
        for (String suffix : new String[]{"", "-wal", "-shm"}) {
            Files.deleteIfExists(Paths.get(TEST_DB_PATH + suffix));
        }
        Files.deleteIfExists(KEYSTORE);
        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        AuthService auth = new AuthService();
        ensureUser(auth, "ak_maker", "AkMaker123", OperatorRole.MAKER);
        ensureUser(auth, "ak_checker", "AkChecker123", OperatorRole.CHECKER);
        SessionContext.clear();

        TlsSupport.ensureSelfSignedKeyStore(KEYSTORE, KS_PW);
        fingerprint = TlsSupport.keyStoreFingerprint(KEYSTORE, KS_PW);
        server = new CustomerServer(TlsSupport.serverContext(KEYSTORE, KS_PW), null);
        port = server.start(0);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.close();
        SessionContext.clear();
    }

    private static void ensureUser(AuthService auth, String user, String pw, OperatorRole role) {
        try {
            auth.createUser(user, pw, user + " (AK 測試)", role, "admin");
        } catch (BusinessException e) {
            auth.resetPassword(user, pw, "admin");
            auth.setEnabled(user, true, "admin");
        }
    }

    private WorkstationClient connectPinned() throws Exception {
        return WorkstationClient.connect("::1", port, fp -> fp.equals(fingerprint));
    }

    @Test
    @DisplayName("AK01: 幀與 payload 編解碼往返，金額 long minor units、未知欄位跳過、超限拒絕")
    void ak01_codec() throws Exception {
        Payload p = Payload.create()
                .putString(Protocol.F_USERNAME, "amy")
                .putLong(100, -1234567890123L)
                .putBool(101, true)
                .putString(102, "第一筆").putString(102, "第二筆");
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        Protocol.writeFrame(bos, Protocol.MSG_ACCOUNT_LIST, 42, p.encode());
        Protocol.Frame frame = Protocol.readFrame(new ByteArrayInputStream(bos.toByteArray()));
        assertEquals(Protocol.MSG_ACCOUNT_LIST, frame.msgType());
        assertEquals(42, frame.requestId());
        Payload decoded = Payload.decode(frame.payload());
        assertEquals("amy", decoded.getString(Protocol.F_USERNAME));
        assertEquals(-1234567890123L, decoded.getLong(100));
        assertEquals(Boolean.TRUE, decoded.getBool(101));
        assertEquals(List.of("第一筆", "第二筆"), decoded.getStrings(102));
        assertNull(decoded.getString(999), "未知欄位應跳過回 null");

        assertThrows(IllegalArgumentException.class, () ->
                Protocol.writeFrame(new ByteArrayOutputStream(), 1, 1,
                        new byte[Protocol.MAX_PAYLOAD + 1]));
        byte[] bad = new byte[Protocol.HEADER_BYTES];
        bad[0] = 0x7F; // payloadLen 巨大
        assertThrows(Protocol.ProtocolException.class, () ->
                Protocol.readFrame(new ByteArrayInputStream(bad)));
    }

    @Test
    @DisplayName("AK02: TLS 回環登入端到端、WHOAMI、科目清單；指紋不符拒絕連線")
    void ak02_tlsLoginEndToEnd() throws Exception {
        assertThrows(Exception.class, () ->
                WorkstationClient.connect("::1", port, fp -> false));

        try (WorkstationClient client = connectPinned()) {
            Payload login = client.login("ak_maker", "AkMaker123");
            assertEquals("MAKER", login.getString(Protocol.F_ROLE));
            assertNotNull(login.getString(Protocol.F_SESSION_TOKEN));

            Payload who = client.request(Protocol.MSG_WHOAMI, Payload.create());
            assertEquals("Ak_maker", who.getString(Protocol.F_USERNAME));

            Payload accounts = client.request(Protocol.MSG_ACCOUNT_LIST, Payload.create());
            List<String> codes = accounts.getStrings(CustomerServer.F_ACCOUNT_CODE);
            assertFalse(codes.isEmpty(), "科目清單不應為空");
            assertEquals(codes.size(), accounts.getStrings(CustomerServer.F_ACCOUNT_NAME).size());

            client.heartbeat();
            client.logout();
            WorkstationClient.RemoteException ex = assertThrows(
                    WorkstationClient.RemoteException.class, () ->
                            client.request(Protocol.MSG_WHOAMI, Payload.create()));
            assertEquals(Protocol.ERR_UNAUTHENTICATED, ex.errorCode);
        }
    }

    @Test
    @DisplayName("AK03: 未登入操作與錯誤密碼拒絕；協定 major 不符拒絕")
    void ak03_rejections() throws Exception {
        try (WorkstationClient client = connectPinned()) {
            WorkstationClient.RemoteException ex = assertThrows(
                    WorkstationClient.RemoteException.class, () ->
                            client.request(Protocol.MSG_ACCOUNT_LIST, Payload.create()));
            assertEquals(Protocol.ERR_UNAUTHENTICATED, ex.errorCode);

            WorkstationClient.RemoteException bad = assertThrows(
                    WorkstationClient.RemoteException.class, () ->
                            client.login("ak_maker", "WrongPass123"));
            assertEquals(Protocol.ERR_BAD_CREDENTIALS, bad.errorCode);
        }

        // 原始 socket 送 major=99 HELLO
        var ctx = TlsSupport.clientContext(fp -> fp.equals(fingerprint));
        try (SSLSocket socket = (SSLSocket) ctx.getSocketFactory().createSocket("::1", port)) {
            socket.startHandshake();
            Protocol.writeFrame(socket.getOutputStream(), Protocol.MSG_HELLO, 1,
                    Payload.create().putLong(Protocol.F_VERSION_MAJOR, 99).encode());
            Protocol.Frame resp = Protocol.readFrame(socket.getInputStream());
            assertEquals(Protocol.MSG_ERROR, resp.msgType());
            assertEquals(Protocol.ERR_VERSION_MISMATCH,
                    Payload.decode(resp.payload()).getLong(Protocol.F_ERROR_CODE));
        }
    }

    @Test
    @DisplayName("AK04: 工作站清單權限（MAKER 拒、CHECKER 可）；強制登出僅 ADMIN 且推送通知")
    void ak04_workstationManagement() throws Exception {
        try (WorkstationClient maker = connectPinned();
             WorkstationClient checker = connectPinned();
             WorkstationClient admin = connectPinned()) {
            maker.login("ak_maker", "AkMaker123");
            checker.login("ak_checker", "AkChecker123");
            admin.login("admin", "admin123");

            WorkstationClient.RemoteException ex = assertThrows(
                    WorkstationClient.RemoteException.class, () ->
                            maker.request(Protocol.MSG_WORKSTATION_LIST, Payload.create()));
            assertEquals(Protocol.ERR_FORBIDDEN, ex.errorCode);

            Payload list = checker.request(Protocol.MSG_WORKSTATION_LIST, Payload.create());
            assertEquals(3, list.getStrings(CustomerServer.F_WORKSTATION).size());

            WorkstationClient.RemoteException ex2 = assertThrows(
                    WorkstationClient.RemoteException.class, () ->
                            checker.request(Protocol.MSG_FORCE_LOGOUT, Payload.create()
                                    .putString(CustomerServer.F_TARGET_USERNAME, "ak_maker")));
            assertEquals(Protocol.ERR_FORBIDDEN, ex2.errorCode);

            CountDownLatch pushLatch = new CountDownLatch(1);
            AtomicReference<String> pushKind = new AtomicReference<>();
            maker.setPushListener(kind -> {
                pushKind.set(kind);
                pushLatch.countDown();
            });
            Payload removed = admin.request(Protocol.MSG_FORCE_LOGOUT, Payload.create()
                    .putString(CustomerServer.F_TARGET_USERNAME, "ak_maker"));
            assertEquals(1L, removed.getLong(Protocol.F_STATUS));
            assertTrue(pushLatch.await(5, TimeUnit.SECONDS), "應收到 SESSION_EXPIRED 推送");
            assertEquals("SESSION_EXPIRED", pushKind.get());

            WorkstationClient.RemoteException ex3 = assertThrows(
                    WorkstationClient.RemoteException.class, () ->
                            maker.request(Protocol.MSG_WHOAMI, Payload.create()));
            assertEquals(Protocol.ERR_UNAUTHENTICATED, ex3.errorCode);
        }
    }

    @Test
    @DisplayName("AK05: 警告→確認→重送通用機制；確認後竄改內容拒絕")
    void ak05_warningConfirmResend() throws Exception {
        server.registerHandler(999, (session, req, confirmed, requestId) -> {
            if (!confirmed) throw new CustomerServer.WarningRequired(4001, "測試警告");
            return Payload.create().putString(Protocol.F_MESSAGE, "已執行:" + req.getString(100));
        });
        try (WorkstationClient client = connectPinned()) {
            client.login("ak_maker", "AkMaker123");
            Payload original = Payload.create().putString(100, "原始內容");
            WorkstationClient.WarningException w = assertThrows(
                    WorkstationClient.WarningException.class, () -> client.request(999, original));
            assertNotNull(w.warning.warningToken());

            // 竄改內容重送應拒絕（憑證綁定 payload 雜湊）
            WorkstationClient.RemoteException ex = assertThrows(
                    WorkstationClient.RemoteException.class, () ->
                            client.confirmAndResend(999,
                                    Payload.create().putString(100, "竄改內容"), w.warning));
            assertEquals(Protocol.ERR_WARNING_CONFIRM_INVALID, ex.errorCode);

            // 憑證已消耗，須重新取得警告後以原內容確認
            WorkstationClient.WarningException w2 = assertThrows(
                    WorkstationClient.WarningException.class, () -> client.request(999, original));
            Payload done = client.confirmAndResend(999, original, w2.warning);
            assertEquals("已執行:原始內容", done.getString(Protocol.F_MESSAGE));
        }
    }

    @Test
    @DisplayName("AK06: 未接通操作回 ERR_UNKNOWN_MESSAGE，不假裝成功")
    void ak06_unknownMessage() throws Exception {
        try (WorkstationClient client = connectPinned()) {
            client.login("ak_maker", "AkMaker123");
            WorkstationClient.RemoteException ex = assertThrows(
                    WorkstationClient.RemoteException.class, () ->
                            client.request(555, Payload.create()));
            assertEquals(Protocol.ERR_UNKNOWN_MESSAGE, ex.errorCode);
        }
    }
}
