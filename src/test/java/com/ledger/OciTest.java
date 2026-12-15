package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.model.Account;
import com.ledger.model.FinancialStatementItem;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.ClosingService;
import com.ledger.service.ReportReconciliationService;
import com.ledger.service.ReportService;
import com.ledger.service.VoucherService;
import com.ledger.service.YearEndClosingService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P1-01 其他綜合損益（OCI）測試。
 *
 * <p>口徑：OCI＝期間內 34xx 權益科目（3401／3402／3403）貸方淨額變動合計，
 * 年結傳票不觸及 34xx（結帳只結轉收入／費用科目）。金額皆為分。</p>
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class OciTest {

    private static final String TEST_DB_PATH = "data/test_oci.db";

    private VoucherService voucherService;
    private VoucherDao voucherDao;
    private AccountDao accountDao;
    private FiscalPeriodDao periodDao;
    private ClosingService closingService;
    private ReportService reportService;

    @BeforeEach
    void setUp() throws SQLException, java.io.IOException {
        DbManager.closeCurrent();
        Path testDb = Paths.get(TEST_DB_PATH);
        if (Files.exists(testDb)) {
            Files.delete(testDb);
        }
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));

        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        voucherDao = new VoucherDao();
        accountDao = new AccountDao();
        periodDao = new FiscalPeriodDao();
        voucherService = new VoucherService(voucherDao, periodDao, new AuditDao(), accountDao);
        closingService = new ClosingService(periodDao, new AuditDao());
        reportService = new ReportService();
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    private VoucherEntry entry(String accountCode, String debitStr, String creditStr) throws SQLException {
        Account acc = accountDao.findByCode(accountCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account: " + accountCode));
        return new VoucherEntry(0, acc.id(), "測試分錄",
                new BigDecimal(debitStr), new BigDecimal(creditStr));
    }

    private Voucher post(String date, String summary, List<VoucherEntry> entries) throws SQLException {
        Voucher draft = voucherService.createDraft(date, summary, "Amy", entries);
        voucherService.post(draft.id(), "Bob");
        return voucherDao.findById(draft.id()).orElseThrow();
    }

    private static long amountOf(List<FinancialStatementItem> items, String code) {
        return items.stream().filter(i -> code.equals(i.code()))
                .mapToLong(FinancialStatementItem::amountMinor).findFirst().orElse(0L);
    }

    private void closeMonths1to11(int year) throws SQLException {
        try (Connection conn = DbManager.get()) {
            for (int m = 1; m <= 12; m++) {
                periodDao.getOrCreate(conn, year, m);
            }
        }
        for (int m = 1; m <= 11; m++) {
            closingService.closePeriod(year, m, "Bob");
        }
    }

    @Test
    @DisplayName("O01: 3401 傳票計入 OCI——權益變動表明細／合計、損益表綜合損益總額皆正確")
    void testO01_OciFromVoucherFlowsToEquityAndIncomeStatement() throws SQLException {
        int year = 2044;
        // 銷售 1,000 元、費用 400 元 → 淨利 600 元；OCI 傳票：現金 500 元／3401 貸 500 元
        post(year + "-02-01", "銷貨收入 1,000 元", List.of(
                entry("1101", "1000.00", "0"),
                entry("4101", "0", "1000.00")));
        post(year + "-02-02", "費用 400 元", List.of(
                entry("5101", "400.00", "0"),
                entry("1101", "0", "400.00")));
        post(year + "-02-03", "未實現評價利益 500 元", List.of(
                entry("1101", "500.00", "0"),
                entry("3401", "0", "500.00")));

        var eq = reportService.getEquityChanges(year + "-01-01", year + "-12-31");
        assertEquals(50_000L, amountOf(eq, "OCI"), "OCI 應為 3401 貸方淨額 500 元");
        assertEquals(50_000L, amountOf(eq, "3401"), "權益變動表應逐科目列示 3401 明細");
        assertEquals(60_000L, amountOf(eq, "NI"), "本期淨利仍為 600 元");
        assertEquals(110_000L, amountOf(eq, "END"), "期末權益＝淨利 600＋OCI 500 元");

        var is = reportService.getIncomeStatement(year + "-01-01", year + "-12-31");
        assertEquals(60_000L, amountOf(is, "NET_INCOME"), "損益表本期淨利不得含 OCI");
        assertEquals(50_000L, amountOf(is, "OCI"), "損益表應列示其他綜合損益合計");
        assertEquals(50_000L, amountOf(is, "3401"), "損益表應列示 3401 OCI 明細");
        assertEquals(110_000L, amountOf(is, "TOTAL_COMPREHENSIVE_INCOME"),
                "綜合損益總額＝本期淨利＋其他綜合損益");

        var bs = reportService.getBalanceSheet(year + "-12-31");
        assertEquals(50_000L, amountOf(bs, "3401"), "資負表 3401 餘額應為 500 元");
        assertEquals(amountOf(eq, "END"), amountOf(bs, "TOTAL_EQUITY"),
                "權益變動表期末權益應與資負表權益總額勾稽一致");
        assertEquals(amountOf(bs, "TOTAL_ASSET"), amountOf(bs, "TOTAL_LIAB_EQUITY"),
                "資產負債表必須平衡");
    }

    @Test
    @DisplayName("O02: 無 OCI 傳票時 OCI 為 0，綜合損益總額等於本期淨利")
    void testO02_NoOciVouchersMeansZeroOci() throws SQLException {
        int year = 2046;
        post(year + "-03-01", "銷貨收入 1,000 元", List.of(
                entry("1101", "1000.00", "0"),
                entry("4101", "0", "1000.00")));

        var eq = reportService.getEquityChanges(year + "-01-01", year + "-12-31");
        assertEquals(0L, amountOf(eq, "OCI"), "無 34xx 傳票時 OCI 為 0");
        var is = reportService.getIncomeStatement(year + "-01-01", year + "-12-31");
        assertEquals(100_000L, amountOf(is, "NET_INCOME"));
        assertEquals(0L, amountOf(is, "OCI"));
        assertEquals(100_000L, amountOf(is, "TOTAL_COMPREHENSIVE_INCOME"),
                "無 OCI 時綜合損益總額應等於本期淨利");
    }

    @Test
    @DisplayName("O03: 年結不掃入 34xx——結帳後 OCI 仍累積於 3401，3301 只含淨利")
    void testO03_ClosingDoesNotSweepOciAccounts() throws SQLException {
        int year = 2045;
        post(year + "-02-01", "銷貨收入 1,000 元", List.of(
                entry("1101", "1000.00", "0"),
                entry("4101", "0", "1000.00")));
        post(year + "-02-02", "費用 400 元", List.of(
                entry("5101", "400.00", "0"),
                entry("1101", "0", "400.00")));
        post(year + "-02-03", "未實現評價利益 500 元", List.of(
                entry("1101", "500.00", "0"),
                entry("3401", "0", "500.00")));

        closeMonths1to11(year);
        YearEndClosingService ye = new YearEndClosingService();
        var ids = ye.closeYear(year, "Amy", "Bob");
        assertFalse(ids.isEmpty());
        assertEquals(60_000L, reportService.getClosingTransferToRetained(year),
                "年結轉入 3301 應只等於淨利 600 元，不得含 OCI");

        var bs = reportService.getBalanceSheet(year + "-12-31");
        assertEquals(60_000L, amountOf(bs, "3301"), "年結後淨利應轉入保留盈餘");
        assertEquals(0L, amountOf(bs, "3302"), "年結後 3302 實際餘額為 0");
        assertEquals(50_000L, amountOf(bs, "3401"), "年結後 3401 餘額仍為 500 元（不得被掃入 3302）");
        assertEquals(110_000L, amountOf(bs, "TOTAL_EQUITY"));
        assertEquals(amountOf(bs, "TOTAL_ASSET"), amountOf(bs, "TOTAL_LIAB_EQUITY"),
                "年結後資產負債表必須平衡");

        var eq = reportService.getEquityChanges(year + "-01-01", year + "-12-31");
        assertEquals(50_000L, amountOf(eq, "OCI"), "年結後權益變動表 OCI 仍為 500 元");
        assertEquals(110_000L, amountOf(eq, "END"));
        assertEquals(amountOf(eq, "END"), amountOf(bs, "TOTAL_EQUITY"));

        var is = reportService.getIncomeStatement(year + "-01-01", year + "-12-31");
        assertEquals(60_000L, amountOf(is, "NET_INCOME"), "年結後損益表淨利仍為 600 元");
        assertEquals(110_000L, amountOf(is, "TOTAL_COMPREHENSIVE_INCOME"));

        new ReportReconciliationService().assertAllPass(year + "-01-01", year + "-12-31");
    }

    @Test
    @DisplayName("O04: 多科目 OCI 加總且可為負——3401 借方沖回與 3402 並列")
    void testO04_MultipleOciAccountsSumAndNegativeOci() throws SQLException {
        int year = 2047;
        post(year + "-04-01", "未實現評價利益 500 元", List.of(
                entry("1101", "500.00", "0"),
                entry("3401", "0", "500.00")));
        post(year + "-04-02", "未實現評價損失 200 元（3401 借方沖回）", List.of(
                entry("3401", "200.00", "0"),
                entry("1101", "0", "200.00")));
        post(year + "-04-03", "換算兌換差額 100 元", List.of(
                entry("1101", "100.00", "0"),
                entry("3402", "0", "100.00")));

        var eq = reportService.getEquityChanges(year + "-01-01", year + "-12-31");
        assertEquals(30_000L, amountOf(eq, "3401"), "3401 淨變動＝500－200 元");
        assertEquals(10_000L, amountOf(eq, "3402"), "3402 淨變動＝100 元");
        assertEquals(40_000L, amountOf(eq, "OCI"), "OCI 合計＝3401＋3402");
        var is = reportService.getIncomeStatement(year + "-01-01", year + "-12-31");
        assertEquals(40_000L, amountOf(is, "OCI"));
        assertEquals(40_000L, amountOf(is, "TOTAL_COMPREHENSIVE_INCOME"),
                "本期無損益時綜合損益總額等於 OCI");
    }

    @Test
    @DisplayName("O05: 現金流量表 34xx 單獨分類——現金對價不入籌資、非現金揭露、現金勾稽不破")
    void testO05_CashFlowOciSeparateCategory() throws SQLException {
        int year = 2048;
        assertEquals(com.ledger.dao.ReportDaoExtra.CashFlowCategory.OCI,
                com.ledger.dao.ReportDaoExtra.classifyAccount("3401", "未實現評價損益", "EQUITY"));
        post(year + "-02-01", "銷貨收入 1,000 元", List.of(
                entry("1101", "1000.00", "0"),
                entry("4101", "0", "1000.00")));
        // 有現金對價的 OCI：現金 500／3401 貸 500，不得計入籌資
        post(year + "-02-03", "未實現評價利益（現金對價）500 元", List.of(
                entry("1101", "500.00", "0"),
                entry("3401", "0", "500.00")));
        // 無現金 OCI：存貨 300／3402 貸 300，僅揭露
        post(year + "-02-04", "換算差額（非現金）300 元", List.of(
                entry("1201", "300.00", "0"),
                entry("3402", "0", "300.00")));

        var cf = reportService.getCashFlow(year + "-01-01", year + "-12-31");
        assertEquals(100_000L, amountOf(cf, "CFO"), "營業現金流僅銷貨 1,000 元");
        assertEquals(0L, amountOf(cf, "CFF"), "34xx 現金對價不得計入籌資現金流");
        assertEquals(50_000L, amountOf(cf, "OCI_CASH"), "OCI 現金變動單獨列示 500 元");
        assertEquals(30_000L, amountOf(cf, "OCI_NONCASH"), "OCI 非現金變動揭露 300 元");
        assertEquals(150_000L, amountOf(cf, "NET"), "現金淨變動＝營業 1,000＋OCI 現金 500");
        assertEquals(amountOf(cf, "END_CASH"), amountOf(cf, "ACTUAL_CASH"),
                "推算期末現金須與帳列現金勾稽一致");
        assertTrue(com.ledger.dao.ReportDaoExtra.isCashReconciled(cf));
    }

    @Test
    @DisplayName("O06: 3403 確定福利計畫再衡量數——明細／OCI 合計、綜合損益、資負表餘額、現金流量分類")
    void testO06_DefinedBenefitRemeasurement3403() throws SQLException {
        int year = 2049;
        assertEquals(com.ledger.dao.ReportDaoExtra.CashFlowCategory.OCI,
                com.ledger.dao.ReportDaoExtra.classifyAccount("3403", "確定福利計畫再衡量數", "EQUITY"),
                "3403 現金流量分類應為 OCI（比照 O05 口徑）");
        // 銷售 1,000 元、費用 400 元 → 淨利 600 元
        post(year + "-02-01", "銷貨收入 1,000 元", List.of(
                entry("1101", "1000.00", "0"),
                entry("4101", "0", "1000.00")));
        post(year + "-02-02", "費用 400 元", List.of(
                entry("5101", "400.00", "0"),
                entry("1101", "0", "400.00")));
        // 有現金對價的 3403：現金 300 元／3403 貸 300 元
        post(year + "-02-03", "確定福利計畫再衡量利益（現金對價）300 元", List.of(
                entry("1101", "300.00", "0"),
                entry("3403", "0", "300.00")));
        // 無現金 3403：存貨 100 元／3403 貸 100 元，僅揭露
        post(year + "-02-04", "確定福利計畫再衡量利益（非現金）100 元", List.of(
                entry("1201", "100.00", "0"),
                entry("3403", "0", "100.00")));

        var eq = reportService.getEquityChanges(year + "-01-01", year + "-12-31");
        assertEquals(40_000L, amountOf(eq, "3403"), "權益變動表應逐科目列示 3403 明細 400 元");
        assertEquals(40_000L, amountOf(eq, "OCI"), "OCI 合計應含 3403 變動 400 元");
        assertEquals(60_000L, amountOf(eq, "NI"), "本期淨利仍為 600 元");
        assertEquals(100_000L, amountOf(eq, "END"), "期末權益＝淨利 600＋OCI 400 元");

        var is = reportService.getIncomeStatement(year + "-01-01", year + "-12-31");
        assertEquals(60_000L, amountOf(is, "NET_INCOME"), "損益表本期淨利不得含 3403");
        assertEquals(40_000L, amountOf(is, "3403"), "損益表應列示 3403 OCI 明細");
        assertEquals(40_000L, amountOf(is, "OCI"), "損益表其他綜合損益合計應含 3403");
        assertEquals(100_000L, amountOf(is, "TOTAL_COMPREHENSIVE_INCOME"),
                "綜合損益總額＝本期淨利 600＋其他綜合損益 400 元");

        var bs = reportService.getBalanceSheet(year + "-12-31");
        assertEquals(40_000L, amountOf(bs, "3403"), "資負表 3403 餘額應為 400 元");
        assertEquals(amountOf(eq, "END"), amountOf(bs, "TOTAL_EQUITY"),
                "權益變動表期末權益應與資負表權益總額勾稽一致");
        assertEquals(amountOf(bs, "TOTAL_ASSET"), amountOf(bs, "TOTAL_LIAB_EQUITY"),
                "資產負債表必須平衡");

        var cf = reportService.getCashFlow(year + "-01-01", year + "-12-31");
        assertEquals(60_000L, amountOf(cf, "CFO"), "營業現金流＝銷貨 1,000－費用 400 元");
        assertEquals(0L, amountOf(cf, "CFF"), "3403 現金對價不得計入籌資現金流");
        assertEquals(30_000L, amountOf(cf, "OCI_CASH"), "3403 現金變動單獨列示 300 元");
        assertEquals(10_000L, amountOf(cf, "OCI_NONCASH"), "3403 非現金變動揭露 100 元");
        assertEquals(90_000L, amountOf(cf, "NET"), "現金淨變動＝營業 600＋OCI 現金 300 元");
        assertEquals(amountOf(cf, "END_CASH"), amountOf(cf, "ACTUAL_CASH"),
                "推算期末現金須與帳列現金勾稽一致");
        assertTrue(com.ledger.dao.ReportDaoExtra.isCashReconciled(cf));
    }

    @Test
    @DisplayName("O07: 年結不掃入 3403——結帳後再衡量數仍累積於 3403，3302 歸零、3301 只含淨利")
    void testO07_ClosingDoesNotSweep3403() throws SQLException {
        int year = 2050;
        post(year + "-02-01", "銷貨收入 1,000 元", List.of(
                entry("1101", "1000.00", "0"),
                entry("4101", "0", "1000.00")));
        post(year + "-02-02", "費用 400 元", List.of(
                entry("5101", "400.00", "0"),
                entry("1101", "0", "400.00")));
        post(year + "-02-03", "確定福利計畫再衡量利益 300 元", List.of(
                entry("1101", "300.00", "0"),
                entry("3403", "0", "300.00")));

        closeMonths1to11(year);
        YearEndClosingService ye = new YearEndClosingService();
        var ids = ye.closeYear(year, "Amy", "Bob");
        assertFalse(ids.isEmpty());
        assertEquals(60_000L, reportService.getClosingTransferToRetained(year),
                "年結轉入 3301 應只等於淨利 600 元，不得含 3403");

        var bs = reportService.getBalanceSheet(year + "-12-31");
        assertEquals(60_000L, amountOf(bs, "3301"), "年結後淨利應轉入保留盈餘");
        assertEquals(0L, amountOf(bs, "3302"), "年結後 3302 實際餘額為 0");
        assertEquals(30_000L, amountOf(bs, "3403"), "年結後 3403 餘額仍為 300 元（不得被掃入 3302）");
        assertEquals(90_000L, amountOf(bs, "TOTAL_EQUITY"));
        assertEquals(amountOf(bs, "TOTAL_ASSET"), amountOf(bs, "TOTAL_LIAB_EQUITY"),
                "年結後資產負債表必須平衡");

        var eq = reportService.getEquityChanges(year + "-01-01", year + "-12-31");
        assertEquals(30_000L, amountOf(eq, "3403"), "年結後權益變動表 3403 明細仍為 300 元");
        assertEquals(30_000L, amountOf(eq, "OCI"), "年結後權益變動表 OCI 仍為 300 元");
        assertEquals(90_000L, amountOf(eq, "END"));
        assertEquals(amountOf(eq, "END"), amountOf(bs, "TOTAL_EQUITY"));

        var is = reportService.getIncomeStatement(year + "-01-01", year + "-12-31");
        assertEquals(60_000L, amountOf(is, "NET_INCOME"), "年結後損益表淨利仍為 600 元");
        assertEquals(90_000L, amountOf(is, "TOTAL_COMPREHENSIVE_INCOME"),
                "年結後綜合損益總額＝淨利 600＋3403 再衡量 300 元");

        new ReportReconciliationService().assertAllPass(year + "-01-01", year + "-12-31");
    }
}
