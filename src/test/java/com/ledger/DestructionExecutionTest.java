package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.CustodyDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.AttachmentService;
import com.ledger.service.BackupService;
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
 * J 批：保存期限屆滿後實際銷毀（雙人批次、執行前備份、銷毀證明、
 * 部分失敗重跑）。銷毀範圍僅附件檔案與保管索引對應關係，
 * 傳票列與分錄列保留不動。
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class DestructionExecutionTest {

    private static final String TEST_DB_PATH = "data/test_destruction_execution.db";
    private static final Path BACKUP_DIR = Paths.get("backup-test-destruction");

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
        deleteTree(Paths.get("attachments", "test_destruction_execution"));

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
        deleteTree(Paths.get("attachments", "test_destruction_execution"));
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

    private VoucherEntry entry(String accountCode, String debitStr, String creditStr) throws SQLException {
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

    private Voucher draftVoucher(String date, String summary) throws SQLException {
        return voucherService.createDraft(date, summary, "Amy", List.of(
                entry("1101", "1000.00", "0"),
                entry("4101", "0", "1000.00")));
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

    private AttachmentService.Attachment addAttachment(long voucherId, String content) throws IOException {
        Path src = Files.createTempFile("destruction-test-", ".pdf");
        Files.write(src, content.getBytes(StandardCharsets.UTF_8));
        try {
            return attachmentService.addAttachment(voucherId, src, null, "Amy");
        } finally {
            Files.deleteIfExists(src);
        }
    }

    /** 2020 年度屆滿情境：一張已過帳傳票＋附件＋保管索引，期間全結、完成日已登記。 */
    private record EligibleFixture(Voucher voucher, AttachmentService.Attachment attachment,
                                   CustodyDao.CustodyRecord custody) {}

    private EligibleFixture eligible2020(String custodyNo) throws Exception {
        Voucher v = postedVoucher("2020-06-01", "屆滿銷毀測試");
        closeYear(2020);
        retentionService.recordAnnualClosingCompletion(2020, LocalDate.of(2021, 5, 1), "Bob");
        var att = addAttachment(v.id(), "原始憑證內容-" + custodyNo);
        var custody = custodyService.registerCustody(v.id(), att.id(), "Amy", "憑證櫃 A-3",
                "2020-06-02", custodyNo, "發票正本另存", "Amy");
        return new EligibleFixture(v, att, custody);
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
    @DisplayName("J01: 完整流程——預覽清單、申請快照、雙人核准、執行前備份、逐項銷毀、證明與審計，傳票分錄不動")
    void testJ01_FullDestructionFlow() throws Exception {
        EligibleFixture f = eligible2020("CUS-2020-0001");
        long debitBefore;
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COALESCE(SUM(debit_minor),0) FROM voucher_entries WHERE voucher_id = ?")) {
            ps.setLong(1, f.voucher().id());
            try (ResultSet rs = ps.executeQuery()) {
                debitBefore = rs.next() ? rs.getLong(1) : 0;
            }
        }

        var preview = destructionService.previewDestructionScope(2020, "Bob");
        assertEquals(2, preview.size(), "附件＋保管各一項");
        var previewAtt = preview.stream().filter(i -> "ATTACHMENT".equals(i.itemType()))
                .findFirst().orElseThrow();
        assertEquals(f.attachment().sha256Hex(), previewAtt.sha256Hex(), "預覽含銷毀前雜湊");
        var previewCustody = preview.stream().filter(i -> "CUSTODY".equals(i.itemType()))
                .findFirst().orElseThrow();
        assertEquals("CUS-2020-0001", previewCustody.custodyNo());

        var batch = destructionService.requestDestruction(2020, "保存年限屆滿，依規定銷毀", "Bob");
        assertEquals("REQUESTED", batch.status());
        assertEquals("Bob", batch.requestedBy());
        assertEquals(2, destructionService.listItems(batch.id()).size());

        // 雙人核准：申請人不得核准自己；非 CHECKER 不得核准。
        BusinessException same = assertThrows(BusinessException.class,
                () -> destructionService.approveDestruction(batch.id(), "Bob"));
        assertTrue(same.getMessage().contains("不得核准自己的申請"), same.getMessage());
        assertThrows(BusinessException.class,
                () -> destructionService.approveDestruction(batch.id(), "Amy"));
        assertThrows(BusinessException.class,
                () -> destructionService.approveDestruction(batch.id(), "Charlie"));

        var approved = destructionService.approveDestruction(batch.id(), "David");
        assertEquals("APPROVED", approved.status());
        assertEquals("David", approved.approvedBy());

        // 非 CHECKER 不得執行。
        assertThrows(BusinessException.class, () ->
                destructionService.executeDestruction(batch.id(), "Amy", dbFile(), BACKUP_DIR));

        // L6：執行人不得為申請人（Bob），改由核准人 David 執行。
        var result = destructionService.executeDestruction(batch.id(), "David", dbFile(), BACKUP_DIR);
        assertEquals("EXECUTED", result.status());
        assertEquals(2, result.destroyedThisRun());
        assertEquals(0, result.failedCount());
        assertNotNull(result.backupPath());
        assertTrue(Files.exists(result.backupPath()), "執行前加密備份存在");
        assertTrue(result.backupPath().toString().endsWith(".enc"), "備份走加密路徑");
        assertNotNull(result.certificateId());

        // 附件檔案已刪、紀錄列標記 DESTROYED 保留；預設查詢不顯示、歷史可查。
        assertFalse(Files.exists(Paths.get(f.attachment().storedPath())));
        assertTrue(attachmentService.listByVoucher(f.voucher().id()).isEmpty());
        var history = attachmentService.listByVoucherIncludingDestroyed(f.voucher().id());
        assertEquals(1, history.size());
        assertEquals("DESTROYED", history.get(0).status());
        assertEquals(batch.id(), history.get(0).destructionBatchId());
        assertEquals("David", history.get(0).destroyedBy(), "L6：執行人為核准人 David");
        assertNotNull(history.get(0).destroyedAt());
        assertEquals("DESTROYED",
                attachmentService.verifyAttachment(f.attachment().id()).status());

        // 保管列標記 DESTROYED；預設查詢不顯示、歷史可查、不可調閱。
        assertTrue(custodyService.listByVoucher(f.voucher().id()).isEmpty());
        var custodyHistory = custodyService.listByVoucherIncludingDestroyed(f.voucher().id());
        assertEquals(1, custodyHistory.size());
        assertTrue(custodyHistory.get(0).isDestroyed());
        assertEquals(batch.id(), custodyHistory.get(0).destructionBatchId());
        BusinessException access = assertThrows(BusinessException.class, () ->
                custodyService.recordAccess(f.custody().id(), "Charlie", "查核調閱", "Charlie"));
        assertTrue(access.getMessage().contains("已銷毀"), access.getMessage());

        // 傳票列與分錄列保留不動。
        Voucher after = voucherDao.findById(f.voucher().id()).orElseThrow();
        assertEquals("POSTED", after.status());
        assertEquals(2, after.entries().size());
        long debitAfter = after.entries().stream().mapToLong(VoucherEntry::debitMinor).sum();
        assertEquals(debitBefore, debitAfter);

        // destruction_log 已執行紀錄與批次關聯。
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT batch_id, status, fiscal_year FROM destruction_log "
                             + "WHERE data_type = 'VOUCHER' AND target_ref = ?")) {
            ps.setString(1, "voucher:" + f.voucher().id() + "/attachment:" + f.attachment().id());
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(batch.id(), rs.getString("batch_id"));
                assertEquals("EXECUTED", rs.getString("status"));
                assertEquals(2020, rs.getInt("fiscal_year"));
            }
        }

        // 銷毀證明：申請／核准／執行人、備份雜湊、逐項明細、不可變。
        var certs = destructionService.listCertificates(batch.id());
        assertEquals(1, certs.size());
        var cert = certs.get(0);
        assertEquals("Bob", cert.requestedBy());
        assertEquals("David", cert.approvedBy());
        assertEquals("David", cert.executedBy(), "L6：執行人為核准人，非申請人 Bob");
        assertEquals("EXECUTED", cert.resultStatus());
        assertEquals(2, cert.destroyedCount());
        assertEquals(0, cert.failedCount());
        assertEquals(AttachmentService.sha256Hex(result.backupPath()), cert.backupSha256());
        assertTrue(cert.details().contains(f.attachment().sha256Hex()), cert.details());
        assertTrue(cert.details().contains("CUS-2020-0001"), cert.details());
        assertNotNull(cert.hash());
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertThrows(SQLException.class,
                    () -> st.executeUpdate("UPDATE destruction_certificates SET details = 'x'"));
            assertThrows(SQLException.class,
                    () -> st.executeUpdate("DELETE FROM destruction_certificates"));
        }

        // 審計同步且雜湊鏈有效。
        assertEquals(1, countAuditAction("DESTROY_REQUEST"));
        assertEquals(1, countAuditAction("DESTROY_BATCH_APPROVE"));
        assertEquals(1, countAuditAction("DESTROY_PRE_BACKUP"));
        assertEquals(1, countAuditAction("ATTACH_DESTROY"));
        assertEquals(1, countAuditAction("CUSTODY_DESTROY"));
        assertEquals(1, countAuditAction("DESTROY_EXECUTE"));
        assertTrue(auditDao.verifyAuditChain().valid());

        // 冪等重跑：不重複銷毀、不新增證明。
        var rerun = destructionService.executeDestruction(batch.id(), "David", dbFile(), BACKUP_DIR);
        assertEquals("EXECUTED", rerun.status());
        assertEquals(0, rerun.destroyedThisRun());
        assertEquals(2, rerun.totalDestroyed());
        assertEquals(1, destructionService.listCertificates(batch.id()).size());
    }

    @Test
    @DisplayName("J02: 閘門拒絕——未屆滿、未登記實際完成日、清單為空、非 CHECKER 申請")
    void testJ02_GateRejections() throws Exception {
        // 未屆滿：2025 年度（完成日 2026-05-01，保存至 2031）。
        Voucher recent = postedVoucher("2025-06-01", "未屆滿測試");
        closeYear(2025);
        retentionService.recordAnnualClosingCompletion(2025, LocalDate.of(2026, 5, 1), "Bob");
        addAttachment(recent.id(), "新附件");
        BusinessException unexpired = assertThrows(BusinessException.class,
                () -> destructionService.requestDestruction(2025, "提早銷毀", "Bob"));
        assertTrue(unexpired.getMessage().contains("未達法定保存年限"), unexpired.getMessage());

        // 未登記實際完成日：2019 年度已屆滿但未登記（P0-05 拒絕制）。
        Voucher old = postedVoucher("2019-06-01", "未登記者測試");
        closeYear(2019);
        addAttachment(old.id(), "舊附件");
        BusinessException unregistered = assertThrows(BusinessException.class,
                () -> destructionService.requestDestruction(2019, "銷毀", "Bob"));
        assertTrue(unregistered.getMessage().contains("尚未登記實際決算完成日"),
                unregistered.getMessage());

        // 清單為空：2018 年度屆滿已登記但無附件／保管。
        closeYear(2018);
        retentionService.recordAnnualClosingCompletion(2018, LocalDate.of(2019, 5, 1), "Bob");
        BusinessException empty = assertThrows(BusinessException.class,
                () -> destructionService.requestDestruction(2018, "銷毀", "Bob"));
        assertTrue(empty.getMessage().contains("清單為空"), empty.getMessage());

        // 非 CHECKER 申請拒絕。
        assertThrows(BusinessException.class,
                () -> destructionService.requestDestruction(2018, "銷毀", "Amy"));
        assertThrows(BusinessException.class,
                () -> destructionService.requestDestruction(2018, "銷毀", "Charlie"));
        assertTrue(countAuditAction("DESTROY_DENIED") >= 3, "閘門拒絕寫 DESTROY_DENIED");
        assertTrue(destructionService.listBatches().isEmpty(), "拒絕不建立批次");
    }

    @Test
    @DisplayName("J03: 重複申請拒絕；取消釋放項目後可重新申請")
    void testJ03_DuplicateAndCancel() throws Exception {
        eligible2020("CUS-2020-0003");
        var batch = destructionService.requestDestruction(2020, "屆滿銷毀", "Bob");
        BusinessException dup = assertThrows(BusinessException.class,
                () -> destructionService.requestDestruction(2020, "重複申請", "David"));
        assertTrue(dup.getMessage().contains("已在未結銷毀批次"), dup.getMessage());

        // 非申請人／核准人不可取消；申請人取消後項目釋放。
        assertThrows(BusinessException.class,
                () -> destructionService.cancelDestruction(batch.id(), "取消", "David"));
        var cancelled = destructionService.cancelDestruction(batch.id(), "清單需重整", "Bob");
        assertEquals("CANCELLED", cancelled.status());
        assertTrue(destructionService.listItems(batch.id()).stream()
                .allMatch(i -> "CANCELLED".equals(i.status())));
        // L6 後執行改核准人以外之 David（非申請人），保留「已取消不可執行」斷言意圖。
        assertThrows(BusinessException.class,
                () -> destructionService.executeDestruction(batch.id(), "David", dbFile(), BACKUP_DIR));

        var again = destructionService.requestDestruction(2020, "重新申請", "David");
        assertEquals("REQUESTED", again.status());
        assertEquals(2, destructionService.listItems(again.id()).size());
    }

    @Test
    @DisplayName("J04: 申請後清單變動（新增附件）核准拒絕；取消重申請後清單含新項目")
    void testJ04_ScopeChangedAfterRequest() throws Exception {
        EligibleFixture f = eligible2020("CUS-2020-0004");
        var batch = destructionService.requestDestruction(2020, "屆滿銷毀", "Bob");
        addAttachment(f.voucher().id(), "申請後新增附件");
        BusinessException changed = assertThrows(BusinessException.class,
                () -> destructionService.approveDestruction(batch.id(), "David"));
        assertTrue(changed.getMessage().contains("銷毀清單已變動"), changed.getMessage());
        assertEquals("REQUESTED", destructionService.getBatch(batch.id()).status());

        destructionService.cancelDestruction(batch.id(), "清單變動重申請", "Bob");
        var again = destructionService.requestDestruction(2020, "重新申請", "Bob");
        assertEquals(3, destructionService.listItems(again.id()).size(),
                "兩附件＋一保管");
    }

    @Test
    @DisplayName("J05: 核准後條件變化（期間反結帳成未了結）執行拒絕，檔案與批次不動")
    void testJ05_UnsettledAfterApprovalBlocksExecution() throws Exception {
        EligibleFixture f = eligible2020("CUS-2020-0005");
        var batch = destructionService.requestDestruction(2020, "屆滿銷毀", "Bob");
        destructionService.approveDestruction(batch.id(), "David");

        closingService.reopenPeriod(2020, 12, "Bob", "查核需要重新開啟");
        // L6 後執行改核准人 David，保留未了結閘門拒絕斷言意圖。
        BusinessException blocked = assertThrows(BusinessException.class, () ->
                destructionService.executeDestruction(batch.id(), "David", dbFile(), BACKUP_DIR));
        assertTrue(blocked.getMessage().contains("未了結"), blocked.getMessage());
        assertTrue(Files.exists(Paths.get(f.attachment().storedPath())), "未執行銷毀");
        assertEquals("APPROVED", destructionService.getBatch(batch.id()).status());
        assertTrue(destructionService.listCertificates(batch.id()).isEmpty());
        assertTrue(countAuditAction("DESTROY_DENIED") >= 1);
    }

    @Test
    @DisplayName("J06: 執行前備份失敗中止銷毀，項目與檔案不動、無證明")
    void testJ06_BackupFailureAborts() throws Exception {
        EligibleFixture f = eligible2020("CUS-2020-0006");
        var batch = destructionService.requestDestruction(2020, "屆滿銷毀", "Bob");
        destructionService.approveDestruction(batch.id(), "David");

        BackupService failing = new BackupService() {
            @Override
            public Path backup(Path dbFile, Path backupDir, String operator) throws IOException {
                throw new IOException("模擬備份失敗");
            }
        };
        var svc = new DestructionExecutionService(
                auditDao, retentionService, failing, new CustodyDao());
        // L6 後執行改核准人 David，保留備份失敗中止斷言意圖。
        BusinessException ex = assertThrows(BusinessException.class, () ->
                svc.executeDestruction(batch.id(), "David", dbFile(), BACKUP_DIR));
        assertTrue(ex.getMessage().contains("執行前自動備份失敗"), ex.getMessage());
        assertTrue(Files.exists(Paths.get(f.attachment().storedPath())));
        assertEquals("APPROVED", destructionService.getBatch(batch.id()).status());
        assertTrue(destructionService.listItems(batch.id()).stream()
                .allMatch(i -> "PENDING".equals(i.status())));
        assertTrue(destructionService.listCertificates(batch.id()).isEmpty());
        assertTrue(countAuditAction("DESTROY_DENIED") >= 1);
    }

    @Test
    @DisplayName("J07: 部分失敗如實呈現（雜湊不符附件失敗、其保管暫不標記），修復後重跑僅處理未銷毀項")
    void testJ07_PartialFailureAndRerun() throws Exception {
        Voucher v = postedVoucher("2020-06-01", "部分失敗測試");
        closeYear(2020);
        retentionService.recordAnnualClosingCompletion(2020, LocalDate.of(2021, 5, 1), "Bob");
        String goodContent = "正常附件內容";
        String badContent = "將被竄改附件內容";
        var good = addAttachment(v.id(), goodContent);
        var bad = addAttachment(v.id(), badContent);
        custodyService.registerCustody(v.id(), good.id(), "Amy", "憑證櫃 A-1",
                "2020-06-02", "CUS-2020-0007A", null, "Amy");
        custodyService.registerCustody(v.id(), bad.id(), "Amy", "憑證櫃 A-2",
                "2020-06-02", "CUS-2020-0007B", null, "Amy");

        var batch = destructionService.requestDestruction(2020, "屆滿銷毀", "Bob");
        destructionService.approveDestruction(batch.id(), "David");

        // 申請後竄改其中一附件檔案：執行時雜湊與快照不符，該項失敗。
        Files.write(Paths.get(bad.storedPath()), "竄改內容".getBytes(StandardCharsets.UTF_8));

        // L6：執行改核准人 David（申請人 Bob 不得執行）。
        var result = destructionService.executeDestruction(batch.id(), "David", dbFile(), BACKUP_DIR);
        assertEquals("PARTIALLY_EXECUTED", result.status());
        assertEquals(2, result.destroyedThisRun(), "正常附件＋其保管");
        assertEquals(2, result.failedCount(), "竄改附件＋其保管");
        assertFalse(Files.exists(Paths.get(good.storedPath())));
        assertTrue(Files.exists(Paths.get(bad.storedPath())), "失敗項檔案保留");
        var items = destructionService.listItems(batch.id());
        var badItem = items.stream()
                .filter(i -> i.attachmentId() != null && i.attachmentId() == bad.id()
                        && "ATTACHMENT".equals(i.itemType()))
                .findFirst().orElseThrow();
        assertEquals("FAILED", badItem.status());
        assertTrue(badItem.errorMessage().contains("雜湊"), badItem.errorMessage());
        var certs = destructionService.listCertificates(batch.id());
        assertEquals(1, certs.size());
        assertEquals("PARTIALLY_EXECUTED", certs.get(0).resultStatus());
        assertEquals(2, certs.get(0).destroyedCount());
        assertEquals(2, certs.get(0).failedCount());
        assertEquals(1, countAuditAction("DESTROY_PARTIAL"));

        // 修復檔案內容後重跑：僅處理未銷毀項，重新備份、新增證明。
        // L6：PARTIALLY_EXECUTED 重跑亦不得由申請人 Bob 執行。
        BusinessException rerunByRequester = assertThrows(BusinessException.class, () ->
                destructionService.executeDestruction(batch.id(), "Bob", dbFile(), BACKUP_DIR));
        assertTrue(rerunByRequester.getMessage().contains("執行人不得為申請人"),
                rerunByRequester.getMessage());
        Files.write(Paths.get(bad.storedPath()), badContent.getBytes(StandardCharsets.UTF_8));
        var rerun = destructionService.executeDestruction(batch.id(), "David", dbFile(), BACKUP_DIR);
        assertEquals("EXECUTED", rerun.status());
        assertEquals(2, rerun.destroyedThisRun());
        assertEquals(0, rerun.failedCount());
        assertEquals(4, rerun.totalDestroyed());
        assertFalse(Files.exists(Paths.get(bad.storedPath())));
        assertEquals(2, destructionService.listCertificates(batch.id()).size(),
                "每次執行一筆證明");
        assertTrue(attachmentService.listByVoucher(v.id()).isEmpty());
        assertTrue(custodyService.listByVoucher(v.id()).isEmpty());
        assertTrue(auditDao.verifyAuditChain().valid());
    }

    @Test
    @DisplayName("J08: 附件檔案執行前已不存在——標記銷毀並於證明明細註明，不假裝刪除")
    void testJ08_FileAlreadyMissing() throws Exception {
        EligibleFixture f = eligible2020("CUS-2020-0008");
        var batch = destructionService.requestDestruction(2020, "屆滿銷毀", "Bob");
        destructionService.approveDestruction(batch.id(), "David");
        Files.delete(Paths.get(f.attachment().storedPath()));

        // L6：執行改核准人 David。
        var result = destructionService.executeDestruction(batch.id(), "David", dbFile(), BACKUP_DIR);
        assertEquals("EXECUTED", result.status());
        var attItem = destructionService.listItems(batch.id()).stream()
                .filter(i -> "ATTACHMENT".equals(i.itemType())).findFirst().orElseThrow();
        assertEquals("DESTROYED", attItem.status());
        assertNotNull(attItem.errorMessage());
        assertTrue(attItem.errorMessage().contains("已不存在"), attItem.errorMessage());
        var cert = destructionService.listCertificates(batch.id()).get(0);
        assertTrue(cert.details().contains("已不存在"), cert.details());
    }

    @Test
    @DisplayName("J09: 保管列跨年度連結（傳票屬屆滿年度、附件屬未屆滿年度）申請拒絕")
    void testJ09_CrossYearCustodyRejected() throws Exception {
        Voucher old = postedVoucher("2020-06-01", "跨年度保管測試-舊");
        closeYear(2020);
        retentionService.recordAnnualClosingCompletion(2020, LocalDate.of(2021, 5, 1), "Bob");
        Voucher recentDraft = draftVoucher("2025-06-01", "跨年度保管測試-新");
        var recentAtt = addAttachment(recentDraft.id(), "新年度附件");
        custodyService.registerCustody(old.id(), recentAtt.id(), "Amy", "憑證櫃 B-1",
                "2025-06-02", "CUS-X-0009", null, "Amy");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> destructionService.requestDestruction(2020, "屆滿銷毀", "Bob"));
        assertTrue(ex.getMessage().contains("跨年度"), ex.getMessage());
        assertTrue(destructionService.listBatches().isEmpty());
    }

    @Test
    @DisplayName("J10（L6）: 執行人不得為申請人——申請人執行拒絕並寫 DESTROY_DENIED，核准人可執行；已完成批次申請人冪等重跑亦拒絕")
    void testJ10_ExecutorMustNotBeRequester() throws Exception {
        EligibleFixture f = eligible2020("CUS-2020-0010");
        var batch = destructionService.requestDestruction(2020, "屆滿銷毀", "Bob");
        destructionService.approveDestruction(batch.id(), "David");

        int deniedBefore = countAuditAction("DESTROY_DENIED");
        BusinessException ex = assertThrows(BusinessException.class, () ->
                destructionService.executeDestruction(batch.id(), "Bob", dbFile(), BACKUP_DIR));
        assertTrue(ex.getMessage().contains("執行人不得為申請人"), ex.getMessage());
        assertTrue(ex.getMessage().contains("Bob"), ex.getMessage());
        assertEquals(deniedBefore + 1, countAuditAction("DESTROY_DENIED"),
                "申請人執行拒絕寫 DESTROY_DENIED");
        assertEquals("APPROVED", destructionService.getBatch(batch.id()).status(),
                "拒絕後批次不動");
        assertTrue(Files.exists(Paths.get(f.attachment().storedPath())), "未執行銷毀");
        assertTrue(destructionService.listCertificates(batch.id()).isEmpty());

        // 核准人 David 可執行（其他 CHECKER 同理，僅排除申請人）。
        var result = destructionService.executeDestruction(batch.id(), "David", dbFile(), BACKUP_DIR);
        assertEquals("EXECUTED", result.status());
        assertEquals("David", destructionService.getBatch(batch.id()).executedBy());

        // 已完成批次：申請人冪等重跑亦拒絕（執行入口一律檢查）；核准人重跑冪等。
        BusinessException rerun = assertThrows(BusinessException.class, () ->
                destructionService.executeDestruction(batch.id(), "Bob", dbFile(), BACKUP_DIR));
        assertTrue(rerun.getMessage().contains("執行人不得為申請人"), rerun.getMessage());
        var idempotent = destructionService.executeDestruction(
                batch.id(), "David", dbFile(), BACKUP_DIR);
        assertEquals(0, idempotent.destroyedThisRun());
        assertEquals(1, destructionService.listCertificates(batch.id()).size());
        assertTrue(auditDao.verifyAuditChain().valid());
    }
}
