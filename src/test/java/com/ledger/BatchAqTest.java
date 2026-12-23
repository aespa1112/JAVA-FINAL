package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.AttachmentService;
import com.ledger.service.ClosingService;
import com.ledger.service.CustodyService;
import com.ledger.service.DestructionExecutionService;
import com.ledger.service.RetentionPolicyService;
import com.ledger.service.VoucherService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AQ 批：帳冊本體銷毀（schema v17，BOOK 10 年閘門、LEDGER 雙人
 * 批次、單一交易受控 trigger 處置、不可變證明）。銷毀後該年度
 * 傳票／分錄刪除、報表不可再產，僅保留證明、審計鏈與銷毀前
 * 備份窗口。
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class BatchAqTest {

    private static final String TEST_DB_PATH = "data/test_batch_aq.db";
    private static final Path BACKUP_DIR = Paths.get("backup-test-aq");

    private VoucherService voucherService;
    private VoucherDao voucherDao;
    private AccountDao accountDao;
    private FiscalPeriodDao periodDao;
    private AuditDao auditDao;
    private ClosingService closingService;
    private RetentionPolicyService retentionService;
    private AttachmentService attachmentService;
    private CustodyService custodyService;
    private DestructionExecutionService destructionService;

    @BeforeEach
    void setUp() throws Exception {
        DbManager.closeCurrent();
        deleteDbFiles();
        deleteTree(BACKUP_DIR);
        deleteTree(Paths.get("attachments", "test_batch_aq"));

        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        voucherDao = new VoucherDao();
        accountDao = new AccountDao();
        periodDao = new FiscalPeriodDao();
        auditDao = new AuditDao();
        voucherService = new VoucherService(voucherDao, periodDao, auditDao, accountDao);
        closingService = new ClosingService(periodDao, auditDao);
        retentionService = new RetentionPolicyService();
        attachmentService = new AttachmentService();
        custodyService = new CustodyService();
        destructionService = new DestructionExecutionService();
        try (Connection conn = DbManager.get()) {
            retentionService.ensureTables(conn);
            attachmentService.ensureTable(conn);
        }
    }

    @AfterEach
    void tearDown() throws IOException {
        SessionContext.clear();
        DbManager.closeCurrent();
        deleteTree(Paths.get("attachments", "test_batch_aq"));
        deleteTree(BACKUP_DIR);
    }

    private void deleteDbFiles() throws IOException {
        Files.deleteIfExists(Paths.get(TEST_DB_PATH));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));
    }

    private void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(f -> {
                try { Files.deleteIfExists(f); } catch (Exception ignored) {}
            });
        }
    }

    // ---------- helpers ----------

    private VoucherEntry entry(String accountCode, String debitStr, String creditStr)
            throws SQLException {
        var acc = accountDao.findByCode(accountCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account: " + accountCode));
        return new VoucherEntry(0, acc.id(), "測試分錄",
                new BigDecimal(debitStr), new BigDecimal(creditStr));
    }

    private Voucher postedVoucher(String date, String summary) throws SQLException {
        Voucher draft = voucherService.createDraft(date, summary, "Amy", List.of(
                entry("1101", "1000.00", "0"),
                entry("4101", "0", "1000.00")));
        voucherService.post(draft.id(), "Bob");
        return voucherDao.findById(draft.id()).orElseThrow();
    }

    private void closeYear(int year) throws SQLException {
        try (Connection conn = DbManager.get()) {
            for (int m = 1; m <= 12; m++) {
                periodDao.getOrCreate(conn, year, m);
            }
        }
        for (int m = 1; m <= 12; m++) {
            closingService.closePeriod(year, m, "Bob");
        }
    }

    /** 2010 年度 BOOK 屆滿情境：一張已過帳傳票，期間全結、完成日已登記（2011-05-01，10 年屆滿 2021）。 */
    private Voucher eligible2010() throws Exception {
        Voucher v = postedVoucher("2010-06-01", "帳冊屆滿銷毀測試");
        closeYear(2010);
        retentionService.recordAnnualClosingCompletion(2010, LocalDate.of(2011, 5, 1), "Bob");
        return v;
    }

    private AttachmentService.Attachment addAttachment(long voucherId, String content)
            throws IOException {
        Path src = Files.createTempFile("aq-test-", ".pdf");
        Files.write(src, content.getBytes(StandardCharsets.UTF_8));
        try {
            return attachmentService.addAttachment(voucherId, src, null, "Amy");
        } finally {
            Files.deleteIfExists(src);
        }
    }

    private int countSql(String sql) throws SQLException {
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private int countAuditAction(String action) throws SQLException {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM audit_log WHERE action = ?")) {
            ps.setString(1, action);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private Path dbFile() {
        return Paths.get(DbManager.getCurrentDbPath());
    }

    // ---------- 測試 ----------

    @Test
    @DisplayName("AQ01: 完整流程——附件先銷毀後帳冊雙人銷毀，傳票分錄刪除、FK 逐表處置、證明不可變、備份存在、trigger 回復、他年度不動")
    void aq01_fullLedgerDestructionFlow() throws Exception {
        Voucher v = eligible2010();
        Voucher otherYear = postedVoucher("2012-06-01", "他年度傳票保留");
        // 存續傳票指向被銷毀傳票（紅字沖銷連結，2012 年過帳後保留）。
        Voucher survivingDraft = voucherService.reverse(v.id(), "2012-07-01",
                "跨年度沖銷連結測試", "Bob");
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            // 簽核列、固定資產處分連結、折舊用量連結、年結連結（FK 處置對象）
            st.execute("INSERT INTO voucher_signatures (voucher_id, signer_name, role, signed_at) "
                    + "VALUES (" + v.id() + ", 'David', 'APPROVER', '2010-06-01 10:00:00')");
            st.execute("INSERT INTO fixed_assets (asset_code, name, asset_account_code, "
                    + "cost_minor, useful_life_months, accumulated_depreciation_account_code, "
                    + "depreciation_expense_account_code, start_date, status, disposal_date, "
                    + "disposal_proceeds_minor, disposal_voucher_id) VALUES ('FA-AQ01', '舊設備', "
                    + "'1401', 100000, 60, '1511', '5208', '2009-01-01', 'DISPOSED', "
                    + "'2010-06-01', 1000, " + v.id() + ")");
            st.execute("INSERT INTO depreciation_usage_history (asset_code, period_year_month, "
                    + "usage_amount, voucher_id, operator, created_at) VALUES "
                    + "('FA-AQ01', '2010-06', '10', " + v.id() + ", 'Amy', '2010-06-30 10:00:00')");
        }
        voucherService.post(survivingDraft.id(), "David");
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS year_end_closings ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, fiscal_year INTEGER NOT NULL, "
                    + "closing_sequence INTEGER NOT NULL DEFAULT 1, "
                    + "closing_version INTEGER NOT NULL DEFAULT 1, "
                    + "voucher_id INTEGER REFERENCES vouchers(id), "
                    + "reverse_voucher_id INTEGER REFERENCES vouchers(id), "
                    + "status TEXT NOT NULL, idempotency_key TEXT NOT NULL, "
                    + "created_by TEXT NOT NULL, UNIQUE(fiscal_year, closing_sequence))");
            st.execute("INSERT INTO year_end_closings (fiscal_year, voucher_id, status, "
                    + "idempotency_key, created_by) VALUES (2010, " + v.id()
                    + ", 'POSTED', 'AQ-YE-2010', 'Bob')");
        }

        // 前置：附件＋保管先經 RETENTION 雙人批次銷毀。
        var att = addAttachment(v.id(), "原始憑證內容-AQ01");
        var custody = custodyService.registerCustody(v.id(), att.id(), "Amy", "憑證櫃 A-3",
                "2010-06-02", "CUS-2010-AQ01", "發票正本另存", "Amy");
        var retentionBatch = destructionService.requestDestruction(2010, "憑證屆滿銷毀", "Bob");
        destructionService.approveDestruction(retentionBatch.id(), "David");
        destructionService.executeDestruction(retentionBatch.id(), "David", dbFile(), BACKUP_DIR);
        assertFalse(Files.exists(Paths.get(att.storedPath())), "附件檔案已銷毀");

        // 帳冊預覽＋申請快照
        var preview = destructionService.previewLedgerDestructionScope(2010, "Bob");
        assertEquals(1, preview.size());
        assertEquals("VOUCHER", preview.get(0).itemType());
        assertEquals("V:" + v.id(), preview.get(0).itemKey());
        assertNotNull(preview.get(0).sha256Hex());
        assertNull(preview.get(0).voucherId(), "VOUCHER 項目 voucher_id 留 NULL 免 FK 阻擋");

        var batch = destructionService.requestLedgerDestruction(2010, "帳簿保存 10 年屆滿", "Bob");
        assertEquals("LEDGER", batch.batchType());
        assertEquals("REQUESTED", batch.status());
        destructionService.approveDestruction(batch.id(), "David");
        var result = destructionService.executeDestruction(batch.id(), "David", dbFile(), BACKUP_DIR);

        assertEquals("EXECUTED", result.status());
        assertEquals(1, result.destroyedThisRun());
        assertEquals(0, result.failedCount());
        assertNotNull(result.backupPath());
        assertTrue(Files.exists(result.backupPath()), "銷毀前備份存在（AP bundle 加密備份）");
        assertTrue(result.backupPath().toString().endsWith(".enc"));
        assertNotNull(result.certificateId());

        // 傳票／分錄／簽核列刪除；他年度傳票不動
        assertEquals(0, countSql("SELECT COUNT(*) FROM vouchers WHERE id = " + v.id()));
        assertEquals(0, countSql("SELECT COUNT(*) FROM voucher_entries WHERE voucher_id = " + v.id()));
        assertEquals(0, countSql("SELECT COUNT(*) FROM voucher_signatures WHERE voucher_id = " + v.id()));
        assertEquals(0, countSql("SELECT COUNT(*) FROM voucher_attachments WHERE voucher_id = " + v.id()),
                "已銷毀附件列隨傳票 CASCADE 刪除");
        assertTrue(voucherDao.findById(otherYear.id()).isPresent(), "他年度傳票保留");
        assertTrue(voucherDao.findById(survivingDraft.id()).isPresent(), "存續傳票保留");
        assertEquals(0, countSql("SELECT COUNT(*) FROM vouchers WHERE reversed_id = " + v.id()),
                "存續傳票沖銷連結置 NULL");

        // FK 歷史列保留、連結置 NULL
        assertEquals(1, countSql("SELECT COUNT(*) FROM custody_records WHERE id = " + custody.id()
                + " AND status = 'DESTROYED' AND voucher_id IS NULL AND attachment_id IS NULL"));
        assertEquals(0, countSql("SELECT COUNT(*) FROM destruction_batch_items "
                + "WHERE batch_id = '" + retentionBatch.id() + "' AND voucher_id IS NOT NULL"));
        assertEquals(1, countSql("SELECT COUNT(*) FROM fixed_assets WHERE asset_code = 'FA-AQ01' "
                + "AND disposal_voucher_id IS NULL"));
        assertEquals(1, countSql("SELECT COUNT(*) FROM depreciation_usage_history "
                + "WHERE asset_code = 'FA-AQ01' AND voucher_id IS NULL"));
        assertEquals(1, countSql("SELECT COUNT(*) FROM year_end_closings WHERE fiscal_year = 2010 "
                + "AND voucher_id IS NULL"));
        assertEquals(0, countSql("SELECT COUNT(*) FROM pragma_foreign_key_check"));

        // destruction_log BOOK 紀錄
        assertEquals(1, countSql("SELECT COUNT(*) FROM destruction_log WHERE data_type = 'BOOK' "
                + "AND target_ref = 'ledger:2010' AND status = 'EXECUTED' "
                + "AND retention_years = 10 AND batch_id = '" + batch.id() + "'"));

        // 證明：逐項快照＋處置明細＋報表不可再產，trigger 禁止改刪
        var certs = destructionService.listCertificates(batch.id());
        assertEquals(1, certs.size());
        var cert = certs.get(0);
        assertEquals("Bob", cert.requestedBy());
        assertEquals("David", cert.approvedBy());
        assertEquals("David", cert.executedBy());
        assertEquals(AttachmentService.sha256Hex(result.backupPath()), cert.backupSha256());
        assertTrue(cert.details().contains("V:" + v.id()), cert.details());
        assertTrue(cert.details().contains(preview.get(0).sha256Hex()), cert.details());
        assertTrue(cert.details().contains("ledgerDisposition"), cert.details());
        assertTrue(cert.details().contains("vouchersDeleted=1"), cert.details());
        assertTrue(cert.details().contains("entriesDeleted=2"), cert.details());
        assertTrue(cert.details().contains("NOT_REPRODUCIBLE"), cert.details());
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertThrows(SQLException.class,
                    () -> st.executeUpdate("UPDATE destruction_certificates SET details = 'x'"));
            assertThrows(SQLException.class,
                    () -> st.executeUpdate("DELETE FROM destruction_certificates"));
            // trigger 已回復：已過帳傳票仍不可刪、分錄仍不可刪
            assertThrows(SQLException.class, () -> st.executeUpdate(
                    "DELETE FROM vouchers WHERE id = " + otherYear.id()));
            assertThrows(SQLException.class, () -> st.executeUpdate(
                    "DELETE FROM voucher_entries WHERE voucher_id = " + otherYear.id()));
            assertThrows(SQLException.class, () -> st.executeUpdate(
                    "UPDATE vouchers SET summary = 'x' WHERE id = " + otherYear.id()));
        }

        // 審計鏈有效；冪等重跑不新增證明；申請人重跑拒絕
        assertTrue(countAuditAction("DESTROY_EXECUTE") >= 2);
        assertTrue(auditDao.verifyAuditChain().valid());
        var rerun = destructionService.executeDestruction(batch.id(), "David", dbFile(), BACKUP_DIR);
        assertEquals(0, rerun.destroyedThisRun());
        assertEquals(1, destructionService.listCertificates(batch.id()).size());
        BusinessException byRequester = assertThrows(BusinessException.class, () ->
                destructionService.executeDestruction(batch.id(), "Bob", dbFile(), BACKUP_DIR));
        assertTrue(byRequester.getMessage().contains("執行人不得為申請人"), byRequester.getMessage());
    }

    @Test
    @DisplayName("AQ02: 閘門拒絕——BOOK 未屆期、未登記結帳日、附件未先銷毀、清單為空、MAKER 申請")
    void aq02_gateRejections() throws Exception {
        // BOOK 未屆期：2020 年度完成日 2021-05-01，憑證 5 年已屆滿但帳簿 10 年未屆滿。
        postedVoucher("2020-06-01", "帳簿未屆期測試");
        closeYear(2020);
        retentionService.recordAnnualClosingCompletion(2020, LocalDate.of(2021, 5, 1), "Bob");
        BusinessException unexpired = assertThrows(BusinessException.class,
                () -> destructionService.requestLedgerDestruction(2020, "提早銷毀帳冊", "Bob"));
        assertTrue(unexpired.getMessage().contains("未達法定保存年限"), unexpired.getMessage());
        assertTrue(unexpired.getMessage().contains("BOOK"), unexpired.getMessage());

        // 未登記結帳日：2009 年度以預設值計已屆滿，未登記一律拒絕（P0-05）。
        postedVoucher("2009-06-01", "未登記結帳日測試");
        closeYear(2009);
        BusinessException unregistered = assertThrows(BusinessException.class,
                () -> destructionService.requestLedgerDestruction(2009, "銷毀帳冊", "Bob"));
        assertTrue(unregistered.getMessage().contains("尚未登記實際決算完成日"),
                unregistered.getMessage());

        // 附件未先銷毀：2011 年度屆滿已登記，但附件仍存在。
        Voucher withAtt = postedVoucher("2011-06-01", "附件未銷毀測試");
        closeYear(2011);
        retentionService.recordAnnualClosingCompletion(2011, LocalDate.of(2012, 5, 1), "Bob");
        addAttachment(withAtt.id(), "尚未銷毀附件");
        BusinessException prereq = assertThrows(BusinessException.class,
                () -> destructionService.requestLedgerDestruction(2011, "銷毀帳冊", "Bob"));
        assertTrue(prereq.getMessage().contains("未銷毀附件"), prereq.getMessage());

        // 清單為空：2008 年度屆滿已登記但無傳票。
        closeYear(2008);
        retentionService.recordAnnualClosingCompletion(2008, LocalDate.of(2009, 5, 1), "Bob");
        BusinessException empty = assertThrows(BusinessException.class,
                () -> destructionService.requestLedgerDestruction(2008, "銷毀帳冊", "Bob"));
        assertTrue(empty.getMessage().contains("清單為空"), empty.getMessage());

        // MAKER 不可申請（職責分離）。
        assertThrows(BusinessException.class,
                () -> destructionService.requestLedgerDestruction(2008, "銷毀帳冊", "Amy"));
        assertThrows(BusinessException.class,
                () -> destructionService.previewLedgerDestructionScope(2011, "Amy"));

        assertTrue(countAuditAction("DESTROY_DENIED") >= 4, "閘門拒絕寫 DESTROY_DENIED");
        assertTrue(destructionService.listBatches().isEmpty(), "拒絕不建立批次");
    }

    @Test
    @DisplayName("AQ03: 雙人控制——單人核准拒絕、未核准執行拒絕、申請人執行拒絕、MAKER 不可核准／執行")
    void aq03_dualControl() throws Exception {
        Voucher v = eligible2010();
        var batch = destructionService.requestLedgerDestruction(2010, "帳簿屆滿", "Bob");

        // 未核准執行拒絕
        BusinessException unapproved = assertThrows(BusinessException.class, () ->
                destructionService.executeDestruction(batch.id(), "David", dbFile(), BACKUP_DIR));
        assertTrue(unapproved.getMessage().contains("僅 APPROVED"), unapproved.getMessage());

        // 單人核准拒絕（申請≠核准）；MAKER 不可核准
        BusinessException same = assertThrows(BusinessException.class,
                () -> destructionService.approveDestruction(batch.id(), "Bob"));
        assertTrue(same.getMessage().contains("不得核准自己的申請"), same.getMessage());
        assertThrows(BusinessException.class,
                () -> destructionService.approveDestruction(batch.id(), "Amy"));

        destructionService.approveDestruction(batch.id(), "David");

        // 申請人執行拒絕；MAKER 不可執行
        BusinessException byRequester = assertThrows(BusinessException.class, () ->
                destructionService.executeDestruction(batch.id(), "Bob", dbFile(), BACKUP_DIR));
        assertTrue(byRequester.getMessage().contains("執行人不得為申請人"),
                byRequester.getMessage());
        assertThrows(BusinessException.class, () ->
                destructionService.executeDestruction(batch.id(), "Amy", dbFile(), BACKUP_DIR));
        assertEquals(1, countSql("SELECT COUNT(*) FROM vouchers WHERE id = " + v.id()),
                "拒絕後傳票不動");
        assertTrue(destructionService.listCertificates(batch.id()).isEmpty());

        // 核准人執行成功
        var result = destructionService.executeDestruction(batch.id(), "David", dbFile(), BACKUP_DIR);
        assertEquals("EXECUTED", result.status());
        assertEquals(0, countSql("SELECT COUNT(*) FROM vouchers WHERE id = " + v.id()));
        assertTrue(Files.exists(result.backupPath()), "銷毀前備份存在");
    }

    @Test
    @DisplayName("AQ04: 申請後傳票內容變動（作廢傳票摘要）核准拒絕；取消重申請後快照更新")
    void aq04_scopeChangedAfterRequest() throws Exception {
        postedVoucher("2010-06-01", "帳冊屆滿銷毀測試");
        Voucher voidDraft = voucherService.createDraft("2010-08-01", "歷史作廢傳票", "Amy",
                List.of(entry("1101", "100.00", "0"), entry("4101", "0", "100.00")));
        voucherService.voidDraft(voidDraft.id(), "制單錯誤作廢", "Bob");
        long voidId = voidDraft.id();
        closeYear(2010);
        retentionService.recordAnnualClosingCompletion(2010, LocalDate.of(2011, 5, 1), "Bob");

        var batch = destructionService.requestLedgerDestruction(2010, "帳簿屆滿", "Bob");
        assertEquals(2, destructionService.listItems(batch.id()).size());

        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            st.execute("UPDATE vouchers SET summary = '竄改摘要' WHERE id = " + voidId);
        }
        BusinessException changed = assertThrows(BusinessException.class,
                () -> destructionService.approveDestruction(batch.id(), "David"));
        assertTrue(changed.getMessage().contains("帳冊銷毀清單已變動"), changed.getMessage());
        assertEquals("REQUESTED", destructionService.getBatch(batch.id()).status());

        destructionService.cancelDestruction(batch.id(), "清單變動重申請", "Bob");
        var again = destructionService.requestLedgerDestruction(2010, "重新申請", "Bob");
        assertEquals(2, destructionService.listItems(again.id()).size());
        destructionService.approveDestruction(again.id(), "David");
        var result = destructionService.executeDestruction(again.id(), "David", dbFile(), BACKUP_DIR);
        assertEquals(2, result.destroyedThisRun());
        assertEquals(0, countSql("SELECT COUNT(*) FROM vouchers WHERE substr(voucher_date,1,4) = '2010'"));
    }

    @Test
    @DisplayName("AQ05: 保護 trigger 缺失時執行 fail-closed 拒絕，整筆回滾、傳票不動、無證明")
    void aq05_missingTriggerFailsClosed() throws Exception {
        Voucher v = eligible2010();
        var batch = destructionService.requestLedgerDestruction(2010, "帳簿屆滿", "Bob");
        destructionService.approveDestruction(batch.id(), "David");

        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            st.execute("DROP TRIGGER trg_voucher_no_delete");
        }
        BusinessException ex = assertThrows(BusinessException.class, () ->
                destructionService.executeDestruction(batch.id(), "David", dbFile(), BACKUP_DIR));
        assertTrue(ex.getMessage().contains("trg_voucher_no_delete"), ex.getMessage());
        assertEquals(1, countSql("SELECT COUNT(*) FROM vouchers WHERE id = " + v.id()),
                "拒絕後傳票不動");
        assertEquals(2, countSql("SELECT COUNT(*) FROM voucher_entries WHERE voucher_id = " + v.id()));
        assertEquals("APPROVED", destructionService.getBatch(batch.id()).status());
        assertTrue(destructionService.listCertificates(batch.id()).isEmpty());
        assertTrue(countAuditAction("DESTROY_DENIED") >= 1);
    }
}
