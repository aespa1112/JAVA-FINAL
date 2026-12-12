package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.AdjustmentService;
import com.ledger.service.ClosingService;
import com.ledger.service.OpeningBalanceService;
import com.ledger.service.VoucherService;
import com.ledger.service.YearEndClosingService;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P1-04 登帳期限測試（商業會計法第 34 條：逐日登帳，最遲不得超過兩個月）。
 *
 * <p>規則：傳票日期早於過帳日往前推兩個月之日者，post 阻擋；
 * CHECKER 填寫例外理由可核准（理由寫入審計紀錄）；
 * createDraft 只警告、不阻擋；未來日期不視為逾期；既有已過帳傳票不回溯阻擋。</p>
 */
public class PostingDeadlineTest {

    private static final String TEST_DB_PATH = "data/test_posting_deadline.db";

    private VoucherService voucherService;
    private VoucherDao voucherDao;
    private AccountDao accountDao;

    @BeforeEach
    void setUp() throws SQLException, IOException {
        DbManager.closeCurrent();
        Files.deleteIfExists(Paths.get(TEST_DB_PATH));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));
        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        voucherDao = new VoucherDao();
        accountDao = new AccountDao();
        voucherService = new VoucherService(voucherDao, new FiscalPeriodDao(), new AuditDao(), accountDao);
    }

    @AfterEach
    void tearDown() {
        VoucherService.todayOverrideForTest = null;
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    private Voucher draft(String date) throws SQLException {
        Account cash = accountDao.findByCode("1101").orElseThrow();
        Account rev = accountDao.findByCode("4101").orElseThrow();
        return voucherService.createDraft(date, "期限測試", "Amy", List.of(
                new VoucherEntry(0, cash.id(), "測試分錄", new BigDecimal("1000.00"), BigDecimal.ZERO),
                new VoucherEntry(0, rev.id(), "測試分錄", BigDecimal.ZERO, new BigDecimal("1000.00"))));
    }

    private Optional<String> auditDetail(String action, long recordId) throws SQLException {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT new_data FROM audit_log WHERE action = ? AND record_id = ? ORDER BY id DESC LIMIT 1")) {
            ps.setString(1, action);
            ps.setLong(2, recordId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
            }
        }
    }

    @Test
    @DisplayName("PD-01: 逾期判定邊界——恰滿兩個月不逾期，超過一天逾期；未來日期不逾期")
    void testPd01_OverdueBoundary() {
        LocalDate today = LocalDate.now();
        assertFalse(VoucherService.isOverdueForPosting(today.minusMonths(2).toString(), today),
                "恰滿兩個月當日不逾期");
        assertTrue(VoucherService.isOverdueForPosting(today.minusMonths(2).minusDays(1).toString(), today),
                "超過兩個月一天即逾期");
        assertFalse(VoucherService.isOverdueForPosting(today.minusDays(5).toString(), today));
        assertFalse(VoucherService.isOverdueForPosting(today.plusMonths(6).toString(), today),
                "未來日期不視為遲延登帳");
        assertTrue(VoucherService.postingDeadlineWarning(today.minusMonths(3).toString(), today).isPresent());
        assertTrue(VoucherService.postingDeadlineWarning(today.minusDays(5).toString(), today).isEmpty());
    }

    @Test
    @DisplayName("PD-02: 建草稿時逾期只警告、不阻擋，且寫入審計紀錄")
    void testPd02_CreateDraftWarnsButDoesNotBlock() throws SQLException {
        String overdue = LocalDate.now().minusMonths(3).toString();
        Voucher created = draft(overdue);
        assertTrue(created.isDraft());
        Optional<String> warning = auditDetail("POSTING_DEADLINE_WARNING", created.id());
        assertTrue(warning.isPresent(), "逾期建草稿應寫入 POSTING_DEADLINE_WARNING 審計紀錄");
        assertTrue(warning.get().contains("兩個月"), warning.get());
    }

    @Test
    @DisplayName("PD-03: 逾期傳票無例外理由不得過帳；CHECKER 例外理由可核准並留痕")
    void testPd03_PostOverdueRequiresExceptionReason() throws SQLException {
        String overdue = LocalDate.now().minusMonths(3).toString();
        Voucher created = draft(overdue);
        BusinessException blocked = assertThrows(BusinessException.class,
                () -> voucherService.post(created.id(), "Bob"));
        assertTrue(blocked.getMessage().contains("兩個月"), blocked.getMessage());

        voucherService.post(created.id(), "Bob", "客戶補送三個月前發票，經核准補登");
        assertEquals("POSTED", voucherDao.findById(created.id()).orElseThrow().status());
        Optional<String> detail = auditDetail("POST_DEADLINE_EXCEPTION", created.id());
        assertTrue(detail.isPresent(), "例外過帳應寫入 POST_DEADLINE_EXCEPTION 審計紀錄");
        assertTrue(detail.get().contains("客戶補送三個月前發票"), detail.get());
    }

    @Test
    @DisplayName("PD-04: 期限內與恰滿兩個月傳票可直接過帳，不需例外理由")
    void testPd04_PostWithinDeadlineNeedsNoReason() throws SQLException {
        Voucher recent = draft(LocalDate.now().minusDays(10).toString());
        voucherService.post(recent.id(), "Bob");
        assertEquals("POSTED", voucherDao.findById(recent.id()).orElseThrow().status());

        Voucher boundary = draft(LocalDate.now().minusMonths(2).toString());
        voucherService.post(boundary.id(), "Bob");
        assertEquals("POSTED", voucherDao.findById(boundary.id()).orElseThrow().status());
    }

    @Test
    @DisplayName("PD-05: 已過帳傳票不因期限規則被回溯阻擋")
    void testPd05_PostedVouchersAreNotRetroactivelyBlocked() throws SQLException {
        String overdue = LocalDate.now().minusMonths(4).toString();
        Voucher created = draft(overdue);
        voucherService.post(created.id(), "Bob", "補登核准");
        Voucher posted = voucherDao.findById(created.id()).orElseThrow();
        assertTrue(posted.isPosted());
        // 已過帳傳票再次過帳僅因「非草稿」被拒，而非期限理由
        BusinessException again = assertThrows(BusinessException.class,
                () -> voucherService.post(created.id(), "Bob"));
        assertTrue(again.getMessage().contains("僅草稿"), again.getMessage());
    }

    @Test
    @DisplayName("PD-06: 生效日（2026-01-01）之前的傳票日期不溯及期限檢查，可直接過帳")
    void testPd06_PreEffectiveDateVouchersExempt() throws SQLException {
        // 2020 年歷史傳票：即使距今遠超兩個月，仍可直接過帳（歷史資料移轉不溯及）。
        Voucher old = draft("2020-06-01");
        voucherService.post(old.id(), "Bob");
        assertTrue(voucherDao.findById(old.id()).orElseThrow().isPosted());
        // 生效日當日（2026-01-01）起適用：逾期者仍須例外理由。
        String overdue2026 = LocalDate.now().minusMonths(4).toString();
        Voucher recent = draft(overdue2026);
        BusinessException blocked = assertThrows(BusinessException.class,
                () -> voucherService.post(recent.id(), "Bob"));
        assertTrue(blocked.getMessage().contains("兩個月"), blocked.getMessage());
    }

    // ---------- A2：調整／年結／期初路徑的例外通道 ----------

    private VoucherEntry entry(String accountCode, String debitStr, String creditStr) throws SQLException {
        Account acc = accountDao.findByCode(accountCode).orElseThrow();
        return new VoucherEntry(0, acc.id(), "測試分錄",
                new BigDecimal(debitStr), new BigDecimal(creditStr));
    }

    /** 2026 年 11 月收入／費用各一筆並過帳（期限內），供年結路徑測試。 */
    private void postRevenueExpense2026() throws SQLException {
        Voucher rev = voucherService.createDraft("2026-11-05", "銷貨收入", "Amy", List.of(
                entry("1101", "1000.00", "0"), entry("4101", "0", "1000.00")));
        voucherService.post(rev.id(), "Bob");
        Voucher exp = voucherService.createDraft("2026-11-06", "銷貨成本", "Amy", List.of(
                entry("5101", "400.00", "0"), entry("1101", "0", "400.00")));
        voucherService.post(exp.id(), "Bob");
    }

    private void closeMonths1to11(int year) throws SQLException {
        FiscalPeriodDao periodDao = new FiscalPeriodDao();
        try (Connection conn = DbManager.get()) {
            for (int m = 1; m <= 12; m++) {
                periodDao.getOrCreate(conn, year, m);
            }
        }
        ClosingService closingService = new ClosingService(periodDao, new AuditDao());
        for (int m = 1; m <= 11; m++) {
            closingService.closePeriod(year, m, "Bob");
        }
    }

    @Test
    @DisplayName("PD-07: 調整分錄逾期無例外理由被擋；CHECKER 附理由放行並留稽核")
    void testPd07_AdjustmentOverdueExceptionChannel() throws SQLException {
        AdjustmentService adjustmentService = new AdjustmentService(voucherService, accountDao);
        String overdue = LocalDate.now().minusMonths(3).toString();
        Voucher adj = adjustmentService.createAccruedExpenseDraft(
                overdue, "Amy", "5101", "2122", 50_000L, "逾期應計費用");

        BusinessException blocked = assertThrows(BusinessException.class,
                () -> adjustmentService.postAdjustment(adj.id(), "Bob"));
        assertTrue(blocked.getMessage().contains("兩個月"), blocked.getMessage());
        assertTrue(voucherDao.findById(adj.id()).orElseThrow().isDraft(), "被擋後仍為草稿");

        adjustmentService.postAdjustment(adj.id(), "Bob", "供應商發票遲到，經核准補登調整");
        assertTrue(voucherDao.findById(adj.id()).orElseThrow().isPosted());
        Optional<String> detail = auditDetail("POST_DEADLINE_EXCEPTION", adj.id());
        assertTrue(detail.isPresent(), "例外過帳應寫入 POST_DEADLINE_EXCEPTION 審計紀錄");
        assertTrue(detail.get().contains("供應商發票遲到"), detail.get());
    }

    @Test
    @DisplayName("PD-08: 年結審核逾期無例外理由被擋；CHECKER 附理由放行並留稽核")
    void testPd08_YearEndCloseOverdueExceptionChannel() throws SQLException {
        int year = 2026;
        postRevenueExpense2026();
        closeMonths1to11(year);
        YearEndClosingService ye = new YearEndClosingService();
        long draftId = ye.createYearEndDraft(year, "Amy");

        // 結帳傳票日期固定為 2026-12-31；模擬結帳作業延遲至次年 5 月才審核（逾兩個月）。
        VoucherService.todayOverrideForTest = LocalDate.of(2027, 5, 1);
        try {
            BusinessException blocked = assertThrows(BusinessException.class,
                    () -> ye.reviewAndPostYearEnd(year, "Bob"));
            assertTrue(blocked.getMessage().contains("兩個月"), blocked.getMessage());
            assertTrue(voucherDao.findById(draftId).orElseThrow().isDraft(), "被擋後結帳傳票仍為草稿");

            long postedId = ye.reviewAndPostYearEnd(year, "Bob", "年結作業延遲，經核准補登");
            assertEquals(draftId, postedId);
            assertTrue(voucherDao.findById(draftId).orElseThrow().isPosted());
            Optional<String> detail = auditDetail("POST_DEADLINE_EXCEPTION", draftId);
            assertTrue(detail.isPresent(), "例外過帳應寫入 POST_DEADLINE_EXCEPTION 審計紀錄");
            assertTrue(detail.get().contains("年結作業延遲"), detail.get());
        } finally {
            VoucherService.todayOverrideForTest = null;
        }
    }

    @Test
    @DisplayName("PD-09: 反結確認逾期無例外理由被擋；CHECKER 附理由放行並留稽核")
    void testPd09_YearEndReopenOverdueExceptionChannel() throws SQLException {
        int year = 2026;
        postRevenueExpense2026();
        closeMonths1to11(year);
        YearEndClosingService ye = new YearEndClosingService();
        ye.closeYear(year, "Amy", "Bob");
        long revDraftId = ye.initiateReopenYear(year, "Bob", "帳務更正");

        // 沖銷傳票日期固定為 2026-12-31；模擬反結確認延遲至次年 5 月（逾兩個月）。
        VoucherService.todayOverrideForTest = LocalDate.of(2027, 5, 1);
        try {
            BusinessException blocked = assertThrows(BusinessException.class,
                    () -> ye.confirmReopenYear(year, "David"));
            assertTrue(blocked.getMessage().contains("兩個月"), blocked.getMessage());
            assertTrue(voucherDao.findById(revDraftId).orElseThrow().isDraft(), "被擋後沖銷傳票仍為草稿");

            long revId = ye.confirmReopenYear(year, "David", "反結確認延遲，經核准補登");
            assertEquals(revDraftId, revId);
            assertTrue(voucherDao.findById(revDraftId).orElseThrow().isPosted());
            Optional<String> detail = auditDetail("POST_DEADLINE_EXCEPTION", revDraftId);
            assertTrue(detail.isPresent(), "例外過帳應寫入 POST_DEADLINE_EXCEPTION 審計紀錄");
            assertTrue(detail.get().contains("反結確認延遲"), detail.get());
        } finally {
            VoucherService.todayOverrideForTest = null;
        }
    }

    @Test
    @DisplayName("PD-10: 期初餘額逾期不再以固定理由自動放行；CHECKER 附理由才可過帳並留稽核")
    void testPd10_OpeningBalanceOverdueRequiresExplicitReason() throws SQLException {
        OpeningBalanceService opening = new OpeningBalanceService();
        long id = opening.importOpening("2026-01-01", List.of(
                new OpeningBalanceService.OpeningLine("1101", 10_000_000L, 0, "期初現金"),
                new OpeningBalanceService.OpeningLine("3101", 0, 10_000_000L, "期初股本")), "Amy");

        BusinessException blocked = assertThrows(BusinessException.class,
                () -> opening.postOpeningBalance(id, "Bob"));
        assertTrue(blocked.getMessage().contains("兩個月"), blocked.getMessage());
        assertTrue(voucherDao.findById(id).orElseThrow().isDraft(), "被擋後期初傳票仍為草稿");

        opening.postOpeningBalance(id, "Bob", "系統上線期初建置，經核准補登");
        assertTrue(voucherDao.findById(id).orElseThrow().isPosted());
        Optional<String> detail = auditDetail("POST_DEADLINE_EXCEPTION", id);
        assertTrue(detail.isPresent(), "例外過帳應寫入 POST_DEADLINE_EXCEPTION 審計紀錄");
        assertTrue(detail.get().contains("系統上線期初建置"), detail.get());
    }
}
