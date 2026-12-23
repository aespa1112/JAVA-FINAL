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
import com.ledger.net.TlsSupport;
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
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Batch AL：寫入類操作與檔案分塊傳輸經協定接通。
 * 制單（MAKER）→過帳（不同 CHECKER，職責分離伺服器強制）、
 * 附件上傳／下載往返、科目建立、期間關閉權限。
 */
public class BatchAlTest {

    private static final String TEST_DB_PATH = "data/test_batch_al.db";
    private static final Path KEYSTORE = Paths.get("data/test_al_keystore.p12");
    private static final char[] KS_PW = "al-test-password".toCharArray();

    private CustomerServer server;
    private int port;
    private String fingerprint;
    private long cashAccountId;
    private long revenueAccountId;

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
        ensureUser(auth, "al_maker", "AlMaker123", OperatorRole.MAKER);
        ensureUser(auth, "al_checker", "AlChecker123", OperatorRole.CHECKER);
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
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.close();
        SessionContext.clear();
    }

    private static void ensureUser(AuthService auth, String user, String pw, OperatorRole role) {
        try {
            auth.createUser(user, pw, user + " (AL 測試)", role, "admin");
        } catch (BusinessException e) {
            auth.resetPassword(user, pw, "admin");
            auth.setEnabled(user, true, "admin");
        }
    }

    private WorkstationClient connect() throws Exception {
        return WorkstationClient.connect("::1", port, fp -> fp.equals(fingerprint));
    }

    private Payload draftPayload(String date) {
        return Payload.create()
                .putString(Operations.F_DATE, date)
                .putString(Operations.F_SUMMARY, "AL 遠端制單測試")
                .putString(Operations.F_ENTRY, cashAccountId + "|100000|0|借")
                .putString(Operations.F_ENTRY, revenueAccountId + "|0|100000|貸");
    }

    @Test
    @DisplayName("AL01: 遠端制單→職責分離（制單人不可自過）→CHECKER 過帳→清單查詢")
    void al01_remoteDraftAndPost() throws Exception {
        String today = LocalDate.now().toString();
        try (WorkstationClient maker = connect(); WorkstationClient checker = connect()) {
            maker.login("al_maker", "AlMaker123");
            checker.login("al_checker", "AlChecker123");

            Payload created = maker.request(Protocol.MSG_VOUCHER_CREATE_DRAFT, draftPayload(today));
            long voucherId = created.getLongOr(Operations.F_VOUCHER_ID, -1);
            assertTrue(voucherId > 0);

            // 制單人自過應被伺服器拒絕（職責分離）
            assertThrows(WorkstationClient.RemoteException.class, () ->
                    maker.request(Protocol.MSG_VOUCHER_POST, Payload.create()
                            .putLong(Operations.F_VOUCHER_ID, voucherId)));

            checker.request(Protocol.MSG_VOUCHER_POST, Payload.create()
                    .putLong(Operations.F_VOUCHER_ID, voucherId));

            Payload list = checker.request(Protocol.MSG_VOUCHER_LIST, Payload.create()
                    .putString(Operations.F_STATUS_FILTER, "POSTED"));
            assertTrue(list.getStrings(Operations.F_VOUCHER_LINE).stream()
                    .anyMatch(l -> l.startsWith(voucherId + "|")));

            Payload got = checker.request(Protocol.MSG_VOUCHER_GET, Payload.create()
                    .putLong(Operations.F_VOUCHER_ID, voucherId));
            assertEquals(2, got.getStrings(Operations.F_ENTRY).size());
        }
    }

    @Test
    @DisplayName("AL02: 附件分塊上傳→清單→下載往返內容一致")
    void al02_attachmentRoundTrip() throws Exception {
        String today = LocalDate.now().toString();
        try (WorkstationClient maker = connect()) {
            maker.login("al_maker", "AlMaker123");
            Payload created = maker.request(Protocol.MSG_VOUCHER_CREATE_DRAFT, draftPayload(today));
            long voucherId = created.getLongOr(Operations.F_VOUCHER_ID, -1);

            byte[] content = ("AL 附件內容測試 ".repeat(20000)).getBytes(StandardCharsets.UTF_8);
            long attachmentId = maker.uploadBytes("attachment:" + voucherId, "al-test.txt", content);
            assertTrue(attachmentId > 0);

            Payload list = maker.request(Protocol.MSG_ATTACHMENT_LIST, Payload.create()
                    .putLong(Operations.F_VOUCHER_ID, voucherId));
            assertEquals(1, list.getStrings(Operations.F_ATTACHMENT_LINE).size());

            byte[] downloaded = maker.downloadAttachment(attachmentId);
            assertArrayEquals(content, downloaded);
        }
    }

    @Test
    @DisplayName("AL03: 科目建立與期間關閉權限（MAKER 關期被拒）")
    void al03_accountAndPeriod() throws Exception {
        try (WorkstationClient maker = connect(); WorkstationClient checker = connect()) {
            maker.login("al_maker", "AlMaker123");
            checker.login("al_checker", "AlChecker123");

            assertThrows(WorkstationClient.RemoteException.class, () ->
                    maker.request(Protocol.MSG_PERIOD_CLOSE, Payload.create()
                            .putLong(Operations.F_YEAR, 2020)
                            .putLong(Operations.F_MONTH, 1)));

            Payload created = checker.request(Protocol.MSG_ACCOUNT_CREATE, Payload.create()
                    .putString(CustomerServer.F_ACCOUNT_CODE, "6991")
                    .putString(CustomerServer.F_ACCOUNT_NAME, "AL 測試科目")
                    .putString(CustomerServer.F_ACCOUNT_TYPE, "EXPENSE")
                    .putString(CustomerServer.F_ACCOUNT_SIDE, "DEBIT"));
            assertEquals("6991", created.getString(CustomerServer.F_ACCOUNT_CODE));
        }
    }
}
