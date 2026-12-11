package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.model.Account;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.ReportService;
import com.ledger.service.VoucherService;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 比較期報表測試（v6）：試算表／資產負債表／損益表皆有本期＋上期欄位，
 * CSV 與 xlsx 欄位一致，且不含公式儲存格。
 *
 * <p>資料：2026-10 銷貨 5,000；2026-11 銷貨 10,000、費用 3,000（現金支付）。</p>
 */
public class ComparativeReportTest {

    private static final String TEST_DB_PATH = "data/test_comparative_report.db";

    private VoucherService voucherService;
    private AccountDao accountDao;
    private ReportService reportService;

    @TempDir
    Path tempDir;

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

        VoucherDao voucherDao = new VoucherDao();
        accountDao = new AccountDao();
        FiscalPeriodDao periodDao = new FiscalPeriodDao();
        AuditDao auditDao = new AuditDao();
        voucherService = new VoucherService(voucherDao, periodDao, auditDao, accountDao);
        reportService = new ReportService();

        post("2026-10-10", "十月銷貨", List.of(
                entry("1101", "5000.00", "0"),
                entry("4101", "0", "5000.00")));
        post("2026-11-05", "十一月銷貨", List.of(
                entry("1101", "10000.00", "0"),
                entry("4101", "0", "10000.00")));
        post("2026-11-20", "十一月費用", List.of(
                entry("5201", "3000.00", "0"),
                entry("1101", "0", "3000.00")));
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

    private void post(String date, String summary, List<VoucherEntry> entries) {
        Voucher draft = voucherService.createDraft(date, summary, "Amy", entries);
        // P1-04 登帳期限：比較期治具使用歷史日期，CHECKER 例外核准。
        voucherService.post(draft.id(), "Bob", "測試治具歷史日期例外核准");
    }

    private ReportService.ComparativeTrialRow tbRow(List<ReportService.ComparativeTrialRow> rows, String code) {
        return rows.stream().filter(r -> code.equals(r.accountCode())).findFirst()
                .orElseThrow(() -> new AssertionError("試算表比較列缺少科目: " + code));
    }

    private ReportService.ComparativeRow fsRow(List<ReportService.ComparativeRow> rows, String code) {
        return rows.stream().filter(r -> code.equals(r.code())).findFirst()
                .orElseThrow(() -> new AssertionError("報表比較列缺少科目: " + code));
    }

    @Test
    @DisplayName("CMP-01: 試算表比較期——本期與上期借／貸／淨額皆正確")
    void testCmp01_TrialBalanceComparison() {
        List<ReportService.ComparativeTrialRow> rows = reportService.getTrialBalanceComparison(
                "2026-11-01", "2026-11-30", "2026-10-01", "2026-10-31");

        ReportService.ComparativeTrialRow cash = tbRow(rows, "1101");
        assertEquals(1_000_000L, cash.totalDebitMinor(), "本期現金借方 10,000.00");
        assertEquals(300_000L, cash.totalCreditMinor(), "本期現金貸方 3,000.00");
        assertEquals(700_000L, cash.netMinor(), "本期現金淨額 7,000.00");
        assertEquals(500_000L, cash.priorTotalDebitMinor(), "上期現金借方 5,000.00");
        assertEquals(0L, cash.priorTotalCreditMinor());
        assertEquals(500_000L, cash.priorNetMinor(), "上期現金淨額 5,000.00");

        ReportService.ComparativeTrialRow rev = tbRow(rows, "4101");
        assertEquals(0L, rev.totalDebitMinor());
        assertEquals(1_000_000L, rev.totalCreditMinor(), "本期收入貸方 10,000.00");
        // 試算表淨額以正常方向表示（收入為貸方正常方向，故為正數）
        assertEquals(1_000_000L, rev.netMinor());
        assertEquals(500_000L, rev.priorTotalCreditMinor(), "上期收入貸方 5,000.00");
        assertEquals(500_000L, rev.priorNetMinor());

        ReportService.ComparativeTrialRow exp = tbRow(rows, "5201");
        assertEquals(300_000L, exp.totalDebitMinor(), "本期費用借方 3,000.00");
        assertEquals(0L, exp.priorTotalDebitMinor(), "上期無此費用");
        assertEquals(0L, exp.priorNetMinor());
    }

    @Test
    @DisplayName("CMP-02: 損益表比較期——收入本期 10,000／上期 5,000；費用本期 3,000／上期 0")
    void testCmp02_IncomeStatementComparison() {
        List<ReportService.ComparativeRow> rows = reportService.getIncomeStatementComparison(
                "2026-11-01", "2026-11-30", "2026-10-01", "2026-10-31");

        ReportService.ComparativeRow rev = fsRow(rows, "4101");
        assertEquals("營業收入", rev.section());
        assertEquals(1_000_000L, rev.amountMinor());
        assertEquals(500_000L, rev.priorAmountMinor());

        ReportService.ComparativeRow exp = fsRow(rows, "5201");
        assertEquals("營業費用", exp.section());
        assertEquals(300_000L, exp.amountMinor());
        assertEquals(0L, exp.priorAmountMinor());

        // 7201／7202 為營業外科目（v6 處分損益專用），本測試無處分交易，金額為 0
        assertEquals("營業外收入", fsRow(rows, "7201").section());
        assertEquals("營業外支出", fsRow(rows, "7202").section());
    }

    @Test
    @DisplayName("CMP-03: 資產負債表比較期——現金本期 12,000／上期 5,000（累計至截止日）")
    void testCmp03_BalanceSheetComparison() {
        List<ReportService.ComparativeRow> rows = reportService.getBalanceSheetComparison(
                "2026-11-30", "2026-10-31");

        ReportService.ComparativeRow cash = fsRow(rows, "1101");
        assertEquals(1_200_000L, cash.amountMinor(), "11/30 現金＝5,000＋10,000－3,000＝12,000.00");
        assertEquals(500_000L, cash.priorAmountMinor(), "10/31 現金＝5,000.00");
    }

    @Test
    @DisplayName("CMP-04: 試算表比較期 CSV 欄位含本期／上期，金額正確")
    void testCmp04_TrialBalanceComparisonCsv() throws IOException {
        Path csv = tempDir.resolve("tb-comparison.csv");
        reportService.exportTrialBalanceComparisonCsv(
                "2026-11-01", "2026-11-30", "2026-10-01", "2026-10-31", csv);
        String content = Files.readString(csv);
        assertTrue(content.startsWith("\uFEFF科目代號,科目名稱,科目類別,借貸性別,本期借方金額,本期貸方金額,本期淨餘額,上期借方金額,上期貸方金額,上期淨餘額"),
                "表頭須含本期／上期欄位");
        String cashLine = content.lines().filter(l -> l.startsWith("\"1101\",")).findFirst().orElseThrow();
        assertTrue(cashLine.contains("10000.00"), "本期借方 10,000.00");
        assertTrue(cashLine.contains("3000.00"), "本期貸方 3,000.00");
        assertTrue(cashLine.contains("7000.00"), "本期淨額 7,000.00");
        assertTrue(cashLine.contains("5000.00"), "上期借方／淨額 5,000.00");
    }

    @Test
    @DisplayName("CMP-05: 損益表比較期 CSV／xlsx 欄位一致，且 xlsx 無公式儲存格")
    void testCmp05_IncomeStatementComparisonExports() throws IOException {
        Path csv = tempDir.resolve("is-comparison.csv");
        reportService.exportIncomeStatementComparisonCsv(
                "2026-11-01", "2026-11-30", "2026-10-01", "2026-10-31", csv);
        String content = Files.readString(csv);
        assertTrue(content.contains("報表分類,科目代號,科目名稱,本期金額,上期金額"));
        String revLine = content.lines().filter(l -> l.contains("\"4101\"")).findFirst().orElseThrow();
        assertTrue(revLine.contains("10000.00") && revLine.contains("5000.00"),
                "收入列須含本期 10,000.00 與上期 5,000.00，實際: " + revLine);

        Path xlsx = tempDir.resolve("is-comparison.xlsx");
        reportService.exportIncomeStatementComparisonXlsx(
                "2026-11-01", "2026-11-30", "2026-10-01", "2026-10-31", xlsx);
        try (InputStream in = Files.newInputStream(xlsx);
             Workbook wb = WorkbookFactory.create(in)) {
            Sheet sheet = wb.getSheetAt(0);
            Row header = sheet.getRow(0);
            assertEquals("本期金額", header.getCell(3).getStringCellValue());
            assertEquals("上期金額", header.getCell(4).getStringCellValue());
            boolean foundRevenue = false;
            for (Row row : sheet) {
                for (Cell cell : row) {
                    assertNotEquals(CellType.FORMULA, cell.getCellType(), "不得出現公式儲存格");
                }
                if (row.getRowNum() > 0 && row.getCell(1) != null
                        && "4101".equals(row.getCell(1).getStringCellValue())) {
                    // xlsx 金額儲存格以「元」為單位（Long 分經 setMoneyCell 轉為元），
                    // 與 CSV 的分字串不同，屬既有匯出行為。
                    assertEquals(10_000.0, row.getCell(3).getNumericCellValue(), 0.001,
                            "xlsx 本期收入應為 10,000.00 元");
                    assertEquals(5_000.0, row.getCell(4).getNumericCellValue(), 0.001,
                            "xlsx 上期收入應為 5,000.00 元");
                    foundRevenue = true;
                }
            }
            assertTrue(foundRevenue, "xlsx 應有 4101 收入列");
        }
    }

    @Test
    @DisplayName("CMP-06: 試算表比較期 xlsx 無公式儲存格，且權益變動／現金流量比較期可匯出")
    void testCmp06_TrialBalanceXlsxAndOtherComparisons() throws IOException {
        Path xlsx = tempDir.resolve("tb-comparison.xlsx");
        reportService.exportTrialBalanceComparisonXlsx(
                "2026-11-01", "2026-11-30", "2026-10-01", "2026-10-31", xlsx);
        try (InputStream in = Files.newInputStream(xlsx);
             Workbook wb = WorkbookFactory.create(in)) {
            Sheet sheet = wb.getSheetAt(0);
            for (Row row : sheet) {
                for (Cell cell : row) {
                    assertNotEquals(CellType.FORMULA, cell.getCellType(), "不得出現公式儲存格");
                }
            }
            assertEquals("上期淨餘額", sheet.getRow(0).getCell(9).getStringCellValue());
        }

        // 權益變動表與現金流量表比較期（本測試無期初權益／現金流量加回以外的交易，僅驗證可匯出且欄位一致）
        Path eqCsv = tempDir.resolve("eq-comparison.csv");
        reportService.exportEquityChangesComparisonCsv(
                "2026-11-01", "2026-11-30", "2026-10-01", "2026-10-31", eqCsv);
        assertTrue(Files.readString(eqCsv).contains("本期金額,上期金額"));

        Path cfXlsx = tempDir.resolve("cf-comparison.xlsx");
        reportService.exportCashFlowComparisonXlsx(
                "2026-11-01", "2026-11-30", "2026-10-01", "2026-10-31", cfXlsx);
        try (InputStream in = Files.newInputStream(cfXlsx);
             Workbook wb = WorkbookFactory.create(in)) {
            assertEquals("上期金額", wb.getSheetAt(0).getRow(0).getCell(4).getStringCellValue());
        }

        Path bsCsv = tempDir.resolve("bs-comparison.csv");
        reportService.exportBalanceSheetComparisonCsv("2026-11-30", "2026-10-31", bsCsv);
        String bsLine = Files.readString(bsCsv).lines()
                .filter(l -> l.contains("\"1101\"")).findFirst().orElseThrow();
        assertTrue(bsLine.contains("12000.00") && bsLine.contains("5000.00"),
                "資負表現金列須含本期 12,000.00 與上期 5,000.00，實際: " + bsLine);
    }
}
