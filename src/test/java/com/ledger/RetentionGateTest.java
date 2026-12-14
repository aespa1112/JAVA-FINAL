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
import com.ledger.service.RetentionPolicyService;
import com.ledger.service.VoucherService;
import org.junit.jupiter.api.*;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P0-05 銷毀閘門拒絕制測試（商業會計法第 38 條）。
 *
 * <p>決定（2026-12-11，改為拒絕制）：未登錄實際決算完成日的年度，銷毀核准一律拒絕，
 * 錯誤訊息須明確指出該年度尚未登記實際決算完成日、須先登記；已登錄者核准成功，
 * DESTROY_APPROVE 內文一律註記 {@code closingBasis=REGISTERED}，不再寫入
 * {@code DESTROY_APPROVED_WITH_DEFAULT_DATE} 標示紀錄（該動作為方案 (b) 歷史紀錄，
 * 新行為下不再產生）。另覆蓋舊 API 封堵
 * （{@code setClosingCompletionDate} 的 CHECKER 檢查與禁止覆寫）與
 * 登記前未結檢查擴大（DRAFT 草稿傳票亦阻擋登記）。</p>
 *
 * <p>測試資料庫與 RetentionAuditTest 分離（data/test_retention_gate.db）。</p>
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class RetentionGateTest {

    private static final String TEST_DB_PATH = "data/test_retention_gate.db";

    private VoucherService voucherService;
    private VoucherDao voucherDao;
    private AccountDao accountDao;
    private RetentionPolicyService retentionService;

    @BeforeEach
    void setUp() throws SQLException, IOException {
        DbManager.closeCurrent();
        Path testDb = Paths.get(TEST_DB_PATH);
        Files.deleteIfExists(testDb);
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));

        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        voucherDao = new VoucherDao();
        accountDao = new AccountDao();
        FiscalPeriodDao periodDao = new FiscalPeriodDao();
        AuditDao auditDao = new AuditDao();
        voucherService = new VoucherService(voucherDao, periodDao, auditDao, accountDao);
        retentionService = new RetentionPolicyService();
        try (Connection conn = DbManager.get()) {
            retentionService.ensureTables(conn);
        }
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    // ---------- helpers ----------

    private VoucherEntry entry(String accountCode, String debitStr, String creditStr) throws SQLException {
        var acc = accountDao.findByCode(accountCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account: " + accountCode));
        return new VoucherEntry(0, acc.id(), "測試分錄",
                new BigDecimal(debitStr), new BigDecimal(creditStr));
    }

    private Voucher draftVoucher(String date, String summary) throws SQLException {
        var entries = List.of(
                entry("1101", "1000.00", "0"),
                entry("4101", "0", "1000.00"));
        return voucherService.createDraft(date, summary, "Amy", entries);
    }

    private int countAuditAction(String action) throws SQLException {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM audit_log WHERE action = ?")) {
            ps.setString(1, action);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private String findAuditNewData(String action) throws SQLException {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT new_data FROM audit_log WHERE action = ? ORDER BY id LIMIT 1")) {
            ps.setString(1, action);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private int countDestructionLog() throws SQLException {
        try (Connection conn = DbManager.get();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM destruction_log")) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private int countDestructionLogSafe() {
        try {
            return countDestructionLog();
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    // ---------- 1. 拒絕制：未登錄年度核准一律拒絕 ----------

    @Test
    @DisplayName("G01: 未登錄實際完成日之年度，核心 overload 拒絕銷毀並寫入 DESTROY_DENIED")
    void testG01_UnregisteredApprovalRefused() throws SQLException {
        assertFalse(retentionService.isClosingCompletionDateRegistered(2020));

        BusinessException be = assertThrows(BusinessException.class, () ->
                retentionService.recordDestructionApproval(
                        "VOUCHER", "2020-0001", "保存年限屆滿，依規定銷毀", "Bob",
                        2020, LocalDate.of(2026, 12, 10), false));
        assertTrue(be.getMessage().contains("尚未登記實際決算完成日"), be.getMessage());
        assertTrue(be.getMessage().contains("須先登記"), be.getMessage());
        assertEquals(0, countDestructionLogSafe());
        assertEquals(0, countAuditAction("DESTROY_APPROVE"));
        assertEquals(0, countAuditAction("DESTROY_APPROVED_WITH_DEFAULT_DATE"),
                "拒絕制下不得再寫入預設日起算標示紀錄");
        assertEquals(1, countAuditAction("DESTROY_DENIED"), "拒絕時應寫入 DESTROY_DENIED 審計日誌");

        // 登記實際完成日後，同一申請即可核准，且內文註記 REGISTERED。
        retentionService.recordAnnualClosingCompletion(2020, LocalDate.of(2021, 5, 1), "Bob");
        retentionService.recordDestructionApproval(
                "VOUCHER", "2020-0001", "保存年限屆滿，依規定銷毀", "Bob",
                2020, LocalDate.of(2026, 12, 10), false);
        assertEquals(1, countAuditAction("DESTROY_APPROVE"));
        assertEquals(0, countAuditAction("DESTROY_APPROVED_WITH_DEFAULT_DATE"),
                "已登錄實際完成日的核准不得寫預設日起算標示");
        String approveText = findAuditNewData("DESTROY_APPROVE");
        assertNotNull(approveText);
        assertTrue(approveText.contains("closingBasis=REGISTERED"), approveText);
    }

    @Test
    @DisplayName("G02: 已登錄實際完成日之年度，核准不寫預設日起算標示，內文註記 REGISTERED")
    void testG02_RegisteredApprovalNotFlagged() throws SQLException {
        retentionService.recordAnnualClosingCompletion(2020, LocalDate.of(2021, 5, 1), "Bob");
        assertTrue(retentionService.isClosingCompletionDateRegistered(2020));

        retentionService.recordDestructionApproval(
                "VOUCHER", "2020-0001", "保存年限屆滿，依規定銷毀", "Bob",
                2020, LocalDate.of(2026, 12, 10), false);

        assertEquals(1, countAuditAction("DESTROY_APPROVE"));
        assertEquals(0, countAuditAction("DESTROY_APPROVED_WITH_DEFAULT_DATE"),
                "已登錄實際完成日的核准不得寫預設日起算標示（拒絕制下該動作不再產生）");
        String approveText = findAuditNewData("DESTROY_APPROVE");
        assertNotNull(approveText);
        assertTrue(approveText.contains("closingBasis=REGISTERED"), approveText);
    }

    @Test
    @DisplayName("G03: 批次 overload 未登錄年度拒絕銷毀；已登錄者核准成功且不寫標示")
    void testG03_BatchApprovalRefusedWhenUnregistered() throws SQLException {
        BusinessException be = assertThrows(BusinessException.class, () ->
                retentionService.recordDestructionApproval("BATCH-G03", "VOUCHER", "V-2019-G03",
                        LocalDate.of(2019, 12, 31), LocalDate.of(2035, 1, 1), "已逾法定 5 年", "Bob"));
        assertTrue(be.getMessage().contains("尚未登記實際決算完成日"), be.getMessage());
        assertTrue(be.getMessage().contains("須先登記"), be.getMessage());
        assertEquals(0, countAuditAction("DESTROY_APPROVE"));
        assertEquals(0, countAuditAction("DESTROY_APPROVED_WITH_DEFAULT_DATE"),
                "拒絕制下不得再寫入預設日起算標示紀錄");

        // 登記 2019 年度實際完成日後，同一批次申請即可核准。
        retentionService.recordAnnualClosingCompletion(2019, LocalDate.of(2020, 5, 15), "Bob");
        var rec = retentionService.recordDestructionApproval("BATCH-G03", "VOUCHER", "V-2019-G03",
                LocalDate.of(2019, 12, 31), LocalDate.of(2035, 1, 1), "已逾法定 5 年", "Bob");
        assertEquals(LocalDate.of(2020, 5, 15), rec.closingCompletionDate());
        assertEquals(0, countAuditAction("DESTROY_APPROVED_WITH_DEFAULT_DATE"),
                "已登錄年度的批次核准不得寫標示紀錄");

        retentionService.recordAnnualClosingCompletion(2018, LocalDate.of(2019, 5, 15), "Bob");
        retentionService.recordDestructionApproval("BATCH-G03B", "VOUCHER", "V-2018-G03",
                LocalDate.of(2018, 12, 31), LocalDate.of(2025, 1, 1), "已逾法定 5 年", "Bob");
        assertEquals(0, countAuditAction("DESTROY_APPROVED_WITH_DEFAULT_DATE"),
                "已登錄年度的批次核准不得再寫標示紀錄");
    }

    @Test
    @DisplayName("G04: 純時間查詢仍以預設值計算供顯示（fallback 保留），但不代表銷毀依據")
    void testG04_PureQueryStillUsesDefaultForDisplay() {
        assertFalse(retentionService.isClosingCompletionDateRegistered(2025));
        assertEquals(LocalDate.of(2026, 6, 30), retentionService.getClosingCompletionDate(2025));
        assertEquals(LocalDate.of(2031, 6, 30), retentionService.retentionExpiryDate("VOUCHER", 2025));
        assertTrue(retentionService.isEligibleForDestruction("VOUCHER", 2025, LocalDate.of(2031, 7, 1)));
    }

    // ---------- 2. 舊 API 封堵：setClosingCompletionDate ----------

    @Test
    @DisplayName("G05: setClosingCompletionDate 非 CHECKER（MAKER）拒絕")
    void testG05_SetClosingDateNonCheckerRejected() {
        BusinessException be = assertThrows(BusinessException.class, () ->
                retentionService.setClosingCompletionDate(2025, LocalDate.of(2026, 4, 15), "Amy"));
        assertTrue(be.getMessage().contains("權限不足"), be.getMessage());
        assertFalse(retentionService.isClosingCompletionDateRegistered(2025));
    }

    @Test
    @DisplayName("G06: setClosingCompletionDate CHECKER 可登記；已登錄者禁止覆寫並指引正式更正流程")
    void testG06_SetClosingDateOverwriteRejected() {
        retentionService.setClosingCompletionDate(2025, LocalDate.of(2026, 4, 15), "Bob");
        assertEquals(LocalDate.of(2026, 4, 15), retentionService.getClosingCompletionDate(2025));

        BusinessException be = assertThrows(BusinessException.class, () ->
                retentionService.setClosingCompletionDate(2025, LocalDate.of(2026, 5, 20), "Bob"));
        assertTrue(be.getMessage().contains("禁止直接覆寫"), be.getMessage());
        assertTrue(be.getMessage().contains("correctAnnualClosingCompletion"), be.getMessage());
        assertEquals(LocalDate.of(2026, 4, 15), retentionService.getClosingCompletionDate(2025),
                "禁止覆寫：原登錄值必須保持不變");
    }

    @Test
    @DisplayName("G07: setClosingCompletionDate 日期規則與新 API 統一（不得早於 12/31，12/31 當日可接受）")
    void testG07_SetClosingDateUnifiedRule() {
        // 12/30 早於年度終了日：拒絕，且未登錄。
        assertThrows(BusinessException.class, () ->
                retentionService.setClosingCompletionDate(2025, LocalDate.of(2025, 12, 30), "Bob"));
        assertThrows(BusinessException.class, () ->
                retentionService.setClosingCompletionDate(2025, LocalDate.of(2025, 6, 30), "Bob"));
        assertFalse(retentionService.isClosingCompletionDateRegistered(2025));

        // 12/31 當日：A3 統一後與 recordAnnualClosingCompletion 一致，可接受。
        retentionService.setClosingCompletionDate(2025, LocalDate.of(2025, 12, 31), "Bob");
        assertTrue(retentionService.isClosingCompletionDateRegistered(2025));
        assertEquals(LocalDate.of(2025, 12, 31), retentionService.getClosingCompletionDate(2025));
    }

    @Test
    @DisplayName("G11: 新舊 API 日期邊界一致（12/30 拒絕、12/31 接受、次年 1/1 接受）")
    void testG11_ClosingDateBoundaryConsistentAcrossApis() {
        // 舊 API：12/30 拒絕、12/31 接受。
        assertThrows(BusinessException.class, () ->
                retentionService.setClosingCompletionDate(2024, LocalDate.of(2024, 12, 30), "Bob"));
        retentionService.setClosingCompletionDate(2024, LocalDate.of(2024, 12, 31), "Bob");
        assertEquals(LocalDate.of(2024, 12, 31), retentionService.getClosingCompletionDate(2024));

        // 新 API：12/30 拒絕、12/31 接受。
        assertThrows(BusinessException.class, () ->
                retentionService.recordAnnualClosingCompletion(2023, LocalDate.of(2023, 12, 30), "Bob"));
        retentionService.recordAnnualClosingCompletion(2023, LocalDate.of(2023, 12, 31), "Bob");
        assertEquals(LocalDate.of(2023, 12, 31), retentionService.getClosingCompletionDate(2023));

        // 次年 1/1：兩個 API 皆接受。
        retentionService.setClosingCompletionDate(2022, LocalDate.of(2023, 1, 1), "Bob");
        assertEquals(LocalDate.of(2023, 1, 1), retentionService.getClosingCompletionDate(2022));
        retentionService.recordAnnualClosingCompletion(2021, LocalDate.of(2022, 1, 1), "Bob");
        assertEquals(LocalDate.of(2022, 1, 1), retentionService.getClosingCompletionDate(2021));
    }

    // ---------- 3. 登記前未結檢查擴大：DRAFT 草稿傳票阻擋登記 ----------

    @Test
    @DisplayName("G08: 該年度有未過帳草稿傳票時，recordAnnualClosingCompletion 拒絕登記")
    void testG08_DraftVoucherBlocksClosingCompletion() throws SQLException {
        Voucher draft = draftVoucher("2020-06-01", "未過帳草稿阻擋決算完成登記");

        BusinessException be = assertThrows(BusinessException.class, () ->
                retentionService.recordAnnualClosingCompletion(2020, LocalDate.of(2021, 5, 1), "Bob"));
        assertTrue(be.getMessage().contains("未過帳草稿"), be.getMessage());
        assertFalse(retentionService.isClosingCompletionDateRegistered(2020));

        // 刪除草稿後即可登記。
        voucherService.deleteDraft(draft.id(), "Amy");
        retentionService.recordAnnualClosingCompletion(2020, LocalDate.of(2021, 5, 1), "Bob");
        assertTrue(retentionService.isClosingCompletionDateRegistered(2020));
    }

    @Test
    @DisplayName("G09: 其他年度的草稿不阻擋本年度登記；已過帳傳票不阻擋登記")
    void testG09_OtherYearDraftDoesNotBlock() throws SQLException {
        draftVoucher("2021-06-01", "其他年度草稿");
        Voucher posted = draftVoucher("2020-06-01", "本年度將過帳傳票");
        voucherService.post(posted.id(), "Bob");

        retentionService.recordAnnualClosingCompletion(2020, LocalDate.of(2021, 5, 1), "Bob");
        assertTrue(retentionService.isClosingCompletionDateRegistered(2020));
    }

    @Test
    @DisplayName("G10: 舊 API setClosingCompletionDate 有同年度草稿時亦拒絕登記")
    void testG10_LegacyApiDraftBlocksClosingCompletion() throws SQLException {
        Voucher draft = draftVoucher("2020-06-01", "舊 API 草稿阻擋決算完成登記");

        BusinessException be = assertThrows(BusinessException.class, () ->
                retentionService.setClosingCompletionDate(2020, LocalDate.of(2021, 5, 1), "Bob"));
        assertTrue(be.getMessage().contains("未過帳草稿") || be.getMessage().contains("未結"),
                be.getMessage());
        assertFalse(retentionService.isClosingCompletionDateRegistered(2020));

        // 刪除草稿後舊 API 即可登記。
        voucherService.deleteDraft(draft.id(), "Amy");
        retentionService.setClosingCompletionDate(2020, LocalDate.of(2021, 5, 1), "Bob");
        assertTrue(retentionService.isClosingCompletionDateRegistered(2020));
    }

    @Test
    @DisplayName("G12: 批次 overload 拒絕時寫入 DESTROY_DENIED（含 batchId），與核心 overload 一致")
    void testG12_BatchOverloadDenialWritesAudit() throws SQLException {
        // 2019 年未登記實際完成日、年限已屆滿：批次核准應拒絕並寫審計
        BusinessException be = assertThrows(BusinessException.class, () ->
                retentionService.recordDestructionApproval("BATCH-G12", "VOUCHER", "V-2019-G12",
                        LocalDate.of(2019, 6, 1), LocalDate.of(2026, 12, 14),
                        "保存年限屆滿，依規定銷毀", "Bob"));
        assertTrue(be.getMessage().contains("尚未登記實際決算完成日"), be.getMessage());
        assertEquals(0, countDestructionLogSafe());
        assertEquals(1, countAuditAction("DESTROY_DENIED"),
                "批次 overload 拒絕時應寫入 DESTROY_DENIED 審計日誌");
        String denied = findAuditNewData("DESTROY_DENIED");
        assertNotNull(denied);
        assertTrue(denied.contains("BATCH-G12"), denied);
        assertTrue(denied.contains("V-2019-G12"), denied);
    }
}
