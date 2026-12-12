package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.model.Account;
import com.ledger.model.FinancialStatementItem;
import com.ledger.model.GeneralLedgerItem;
import com.ledger.model.TrialBalanceItem;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.ReportService;
import com.ledger.service.VoucherService;
import com.ledger.util.MoneyUtil;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Excel (.xlsx) 報表匯出測試：六份報表皆須為真正的 xlsx（ZIP/OOXML，可由 POI 開啟），
 * 欄位／順序與 CSV 匯出一致，金額以數值儲存格回讀正確，且不得出現任何公式儲存格。
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class ReportExportTest {

    private static final String TEST_DB_PATH = "data/test_ledger.db";
    private static final String START = "2026-11-01";
    private static final String END = "2026-11-30";

    private VoucherService voucherService;
    private VoucherDao voucherDao;
    private AccountDao accountDao;
    private ReportService reportService;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws SQLException, IOException {
        DbManager.closeCurrent();
        Path testDb = Paths.get(TEST_DB_PATH);
        if (Files.exists(testDb)) {
            Files.delete(testDb);
        }
        Path walFile = Paths.get(TEST_DB_PATH + "-wal");
        if (Files.exists(walFile)) {
            Files.delete(walFile);
        }
        Path shmFile = Paths.get(TEST_DB_PATH + "-shm");
        if (Files.exists(shmFile)) {
            Files.delete(shmFile);
        }

        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        voucherDao = new VoucherDao();
        accountDao = new AccountDao();
        FiscalPeriodDao periodDao = new FiscalPeriodDao();
        AuditDao auditDao = new AuditDao();
        voucherService = new VoucherService(voucherDao, periodDao, auditDao, accountDao);
        reportService = new ReportService();
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    private VoucherEntry entry(String accountCode, String debitStr, String creditStr) throws SQLException {
        return entry(accountCode, "測試分錄", debitStr, creditStr);
    }

    private VoucherEntry entry(String accountCode, String memo, String debitStr, String creditStr) throws SQLException {
        Account acc = accountDao.findByCode(accountCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account: " + accountCode));
        return new VoucherEntry(0, acc.id(), memo,
                new BigDecimal(debitStr), new BigDecimal(creditStr));
    }

    /** Amy 建立草稿、Bob 過帳，與既有測試相同流程。 */
    private Voucher postVoucher(String date, String summary, List<VoucherEntry> entries) throws SQLException {
        Voucher draft = voucherService.createDraft(date, summary, "Amy", entries);
        voucherService.post(draft.id(), "Bob");
        return voucherDao.findById(draft.id()).orElseThrow();
    }

    /** 過帳一筆 1101 借 1000 / 4101 貸 1000 的銷貨傳票，供六份報表共用。 */
    private Voucher postSaleVoucher() throws SQLException {
        return postVoucher("2026-11-05", "銷售商品取得現金", List.of(
                entry("1101", "1000.00", "0"),
                entry("4101", "0", "1000.00")));
    }

    private Workbook openXlsx(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return WorkbookFactory.create(in);
        }
    }

    private List<String> headerTexts(Sheet sheet, int rowIdx) {
        List<String> headers = new ArrayList<>();
        Row row = sheet.getRow(rowIdx);
        assertNotNull(row, "缺少標題列（第 " + rowIdx + " 列）");
        for (Cell cell : row) {
            headers.add(cell.getStringCellValue());
        }
        return headers;
    }

    private void assertMoneyCell(Cell cell, long expectedMinor) {
        assertEquals(CellType.NUMERIC, cell.getCellType(), "金額儲存格應為數值型別");
        assertEquals(MoneyUtil.toMajor(expectedMinor).doubleValue(), cell.getNumericCellValue(), 0.001);
    }

    /** 整個工作簿不得出現任何 FORMULA 型別儲存格（公式注入防護）。 */
    private void assertNoFormulaCells(Workbook wb) {
        for (Sheet sheet : wb) {
            for (Row row : sheet) {
                for (Cell cell : row) {
                    assertNotEquals(CellType.FORMULA, cell.getCellType(),
                            "不得出現公式儲存格：" + sheet.getSheetName()
                                    + " R" + (row.getRowNum() + 1) + "C" + (cell.getColumnIndex() + 1));
                }
            }
        }
    }

    private Row findRowByFirstCell(Sheet sheet, int firstDataRow, String firstCellValue) {
        for (int i = firstDataRow; i <= sheet.getLastRowNum(); i++) {
            Row row = sheet.getRow(i);
            if (row != null && firstCellValue.equals(row.getCell(0).getStringCellValue())) {
                return row;
            }
        }
        fail("找不到第一欄為 " + firstCellValue + " 的資料列");
        return null;
    }

    @Test
    @DisplayName("X01: 試算表 xlsx — 工作表名、標題列、列數與金額數值正確")
    void testX01_TrialBalanceXlsx() throws Exception {
        postSaleVoucher();
        List<TrialBalanceItem> expected = reportService.getTrialBalance(START, END);

        Path file = tempDir.resolve("trial_balance.xlsx");
        reportService.exportTrialBalanceXlsx(START, END, file);
        assertTrue(Files.exists(file));

        try (Workbook wb = openXlsx(file)) {
            assertNoFormulaCells(wb);
            Sheet sheet = wb.getSheet("試算表");
            assertNotNull(sheet, "應有名為「試算表」的工作表");
            assertEquals(List.of("科目代號", "科目名稱", "科目類別", "借貸性別", "借方金額", "貸方金額", "淨餘額"),
                    headerTexts(sheet, 0));
            assertEquals(expected.size() + 1, sheet.getPhysicalNumberOfRows(), "資料列數應等於試算表筆數 + 標題列");

            Row cash = findRowByFirstCell(sheet, 1, "1101");
            assertMoneyCell(cash.getCell(4), 100000L);
            assertMoneyCell(cash.getCell(5), 0L);
            assertMoneyCell(cash.getCell(6), 100000L);

            Row revenue = findRowByFirstCell(sheet, 1, "4101");
            assertMoneyCell(revenue.getCell(4), 0L);
            assertMoneyCell(revenue.getCell(5), 100000L);
            // 4101 為貸方性質科目，淨餘額 = 貸方 − 借方 = +1000.00（見 ReportDao）
            assertMoneyCell(revenue.getCell(6), 100000L);
        }
    }

    @Test
    @DisplayName("X02: 資產負債表 xlsx — 標題列、列數與金額數值與查詢結果一致")
    void testX02_BalanceSheetXlsx() throws Exception {
        postSaleVoucher();
        List<FinancialStatementItem> expected = reportService.getBalanceSheet(END);

        Path file = tempDir.resolve("balance_sheet.xlsx");
        reportService.exportBalanceSheetXlsx(END, file);

        try (Workbook wb = openXlsx(file)) {
            assertNoFormulaCells(wb);
            Sheet sheet = wb.getSheet("資產負債表");
            assertNotNull(sheet);
            assertEquals(List.of("報表分類", "科目代號", "科目名稱", "金額"), headerTexts(sheet, 0));
            assertEquals(expected.size() + 1, sheet.getPhysicalNumberOfRows());
            for (int i = 0; i < expected.size(); i++) {
                Row row = sheet.getRow(i + 1);
                FinancialStatementItem item = expected.get(i);
                assertEquals(item.section(), row.getCell(0).getStringCellValue());
                assertEquals(item.code(), row.getCell(1).getStringCellValue());
                assertEquals(item.name(), row.getCell(2).getStringCellValue());
                assertMoneyCell(row.getCell(3), item.amountMinor());
            }
        }
    }

    @Test
    @DisplayName("X03: 損益表 xlsx — 標題列、列數與金額數值與查詢結果一致")
    void testX03_IncomeStatementXlsx() throws Exception {
        postSaleVoucher();
        List<FinancialStatementItem> expected = reportService.getIncomeStatement(START, END);

        Path file = tempDir.resolve("income_statement.xlsx");
        reportService.exportIncomeStatementXlsx(START, END, file);

        try (Workbook wb = openXlsx(file)) {
            assertNoFormulaCells(wb);
            Sheet sheet = wb.getSheet("損益表");
            assertNotNull(sheet);
            assertEquals(List.of("報表分類", "科目代號", "科目名稱", "金額"), headerTexts(sheet, 0));
            assertEquals(expected.size() + 1, sheet.getPhysicalNumberOfRows());
            for (int i = 0; i < expected.size(); i++) {
                Row row = sheet.getRow(i + 1);
                FinancialStatementItem item = expected.get(i);
                assertEquals(item.section(), row.getCell(0).getStringCellValue());
                assertEquals(item.code(), row.getCell(1).getStringCellValue());
                assertEquals(item.name(), row.getCell(2).getStringCellValue());
                assertMoneyCell(row.getCell(3), item.amountMinor());
            }
        }
    }

    @Test
    @DisplayName("X04: 權益變動表 xlsx — 標題列、列數與金額數值與查詢結果一致")
    void testX04_EquityChangesXlsx() throws Exception {
        postSaleVoucher();
        List<FinancialStatementItem> expected = reportService.getEquityChanges(START, END);

        Path file = tempDir.resolve("equity_changes.xlsx");
        reportService.exportEquityChangesXlsx(START, END, file);

        try (Workbook wb = openXlsx(file)) {
            assertNoFormulaCells(wb);
            Sheet sheet = wb.getSheet("權益變動表");
            assertNotNull(sheet);
            assertEquals(List.of("報表分類", "科目代號", "科目名稱", "金額"), headerTexts(sheet, 0));
            assertEquals(expected.size() + 1, sheet.getPhysicalNumberOfRows());
            for (int i = 0; i < expected.size(); i++) {
                Row row = sheet.getRow(i + 1);
                FinancialStatementItem item = expected.get(i);
                assertEquals(item.section(), row.getCell(0).getStringCellValue());
                assertEquals(item.code(), row.getCell(1).getStringCellValue());
                assertEquals(item.name(), row.getCell(2).getStringCellValue());
                assertMoneyCell(row.getCell(3), item.amountMinor());
            }
        }
    }

    @Test
    @DisplayName("X05: 現金流量表 xlsx — 標題列、列數與金額數值與查詢結果一致")
    void testX05_CashFlowXlsx() throws Exception {
        postSaleVoucher();
        List<FinancialStatementItem> expected = reportService.getCashFlow(START, END);

        Path file = tempDir.resolve("cash_flow.xlsx");
        reportService.exportCashFlowXlsx(START, END, file);

        try (Workbook wb = openXlsx(file)) {
            assertNoFormulaCells(wb);
            Sheet sheet = wb.getSheet("現金流量表");
            assertNotNull(sheet);
            assertEquals(List.of("報表分類", "科目代號", "科目名稱", "金額"), headerTexts(sheet, 0));
            assertEquals(expected.size() + 1, sheet.getPhysicalNumberOfRows());
            for (int i = 0; i < expected.size(); i++) {
                Row row = sheet.getRow(i + 1);
                FinancialStatementItem item = expected.get(i);
                assertEquals(item.section(), row.getCell(0).getStringCellValue());
                assertEquals(item.code(), row.getCell(1).getStringCellValue());
                assertEquals(item.name(), row.getCell(2).getStringCellValue());
                assertMoneyCell(row.getCell(3), item.amountMinor());
            }
        }
    }

    @Test
    @DisplayName("X06: 總分類帳 xlsx — 標題列、標題列與各欄位數值與查詢結果一致")
    void testX06_GeneralLedgerXlsx() throws Exception {
        Voucher posted = postSaleVoucher();
        long accountId = accountDao.findByCode("1101").orElseThrow().id();
        List<GeneralLedgerItem> expected = reportService.getGeneralLedger(accountId, START, END);
        assertFalse(expected.isEmpty(), "1101 應有總分類帳資料");

        Path file = tempDir.resolve("general_ledger.xlsx");
        reportService.exportGeneralLedgerXlsx(accountId, "現金", START, END, file);

        try (Workbook wb = openXlsx(file)) {
            assertNoFormulaCells(wb);
            Sheet sheet = wb.getSheet("總分類帳");
            assertNotNull(sheet);
            assertEquals("總分類帳 - 現金", sheet.getRow(0).getCell(0).getStringCellValue());
            assertEquals(List.of("傳票日期", "傳票編號", "摘要", "分錄序號", "備註", "借方金額", "貸方金額", "累積餘額"),
                    headerTexts(sheet, 1));
            assertEquals(expected.size() + 2, sheet.getPhysicalNumberOfRows());
            for (int i = 0; i < expected.size(); i++) {
                Row row = sheet.getRow(i + 2);
                GeneralLedgerItem item = expected.get(i);
                assertEquals(item.voucherDate(), row.getCell(0).getStringCellValue());
                assertEquals(item.voucherNo(), row.getCell(1).getStringCellValue());
                assertEquals(item.summary(), row.getCell(2).getStringCellValue());
                assertEquals(CellType.NUMERIC, row.getCell(3).getCellType());
                assertEquals(item.lineNo(), (int) row.getCell(3).getNumericCellValue());
                assertEquals(item.memo(), row.getCell(4).getStringCellValue());
                assertMoneyCell(row.getCell(5), item.debitMinor());
                assertMoneyCell(row.getCell(6), item.creditMinor());
                assertMoneyCell(row.getCell(7), item.balanceMinor());
            }
            // 傳票編號可回查到過帳的傳票
            Row saleRow = findRowByFirstCell(sheet, 2, "2026-11-05");
            assertEquals(posted.voucherNo(), saleRow.getCell(1).getStringCellValue());
        }
    }

    @Test
    @DisplayName("X07: 公式注入防護 — 以 =、+、-、@（含前導空白）開頭的摘要／備註不得產生公式儲存格，文字須保留並加單引號前綴")
    void testX07_FormulaInjectionProtection() throws Exception {
        Voucher vEqual = postVoucher("2026-11-05", "=2+5+cmd", List.of(
                entry("1101", "+cmd", "500.00", "0"),
                entry("4101", "-x", "0", "500.00")));
        Voucher vAt = postVoucher("2026-11-06", "@x", List.of(
                entry("1101", "正常備註", "300.00", "0"),
                entry("4101", "正常備註", "0", "300.00")));
        Voucher vSpace = postVoucher("2026-11-07", "  =7*7", List.of(
                entry("1101", "  =9*9", "100.00", "0"),
                entry("4101", "正常備註", "0", "100.00")));

        long accountId = accountDao.findByCode("1101").orElseThrow().id();
        Path file = tempDir.resolve("general_ledger_injection.xlsx");
        reportService.exportGeneralLedgerXlsx(accountId, "現金", START, END, file);

        try (Workbook wb = openXlsx(file)) {
            assertNoFormulaCells(wb);
            Sheet sheet = wb.getSheet("總分類帳");
            assertNotNull(sheet);

            Row rowEqual = findRowByFirstCell(sheet, 2, "2026-11-05");
            assertEquals(vEqual.voucherNo(), rowEqual.getCell(1).getStringCellValue());
            assertEquals(CellType.STRING, rowEqual.getCell(2).getCellType());
            assertEquals("'=2+5+cmd", rowEqual.getCell(2).getStringCellValue());
            assertEquals(CellType.STRING, rowEqual.getCell(4).getCellType());
            assertEquals("'+cmd", rowEqual.getCell(4).getStringCellValue());

            Row rowAt = findRowByFirstCell(sheet, 2, "2026-11-06");
            assertEquals(vAt.voucherNo(), rowAt.getCell(1).getStringCellValue());
            assertEquals("'@x", rowAt.getCell(2).getStringCellValue());

            Row rowSpace = findRowByFirstCell(sheet, 2, "2026-11-07");
            assertEquals(vSpace.voucherNo(), rowSpace.getCell(1).getStringCellValue());
            // 摘要在建立傳票時已被 VoucherService trim，故存入的是 "=7*7"，匯出為 "'=7*7"
            assertEquals("'=7*7", rowSpace.getCell(2).getStringCellValue());
            // 備註不經 trim，保留前導空白；防護規則以去除前導空白後的第一字元判斷，單引號加在原始值最前面
            assertEquals("'  =9*9", rowSpace.getCell(4).getStringCellValue());
        }

        // 其餘五份報表共用同一防護 helper，同樣不得出現公式儲存格
        Path tb = tempDir.resolve("tb_injection.xlsx");
        reportService.exportTrialBalanceXlsx(START, END, tb);
        try (Workbook wb = openXlsx(tb)) {
            assertNoFormulaCells(wb);
        }
        Path bs = tempDir.resolve("bs_injection.xlsx");
        reportService.exportBalanceSheetXlsx(END, bs);
        try (Workbook wb = openXlsx(bs)) {
            assertNoFormulaCells(wb);
        }
        Path is = tempDir.resolve("is_injection.xlsx");
        reportService.exportIncomeStatementXlsx(START, END, is);
        try (Workbook wb = openXlsx(is)) {
            assertNoFormulaCells(wb);
        }
        Path eq = tempDir.resolve("eq_injection.xlsx");
        reportService.exportEquityChangesXlsx(START, END, eq);
        try (Workbook wb = openXlsx(eq)) {
            assertNoFormulaCells(wb);
        }
        Path cf = tempDir.resolve("cf_injection.xlsx");
        reportService.exportCashFlowXlsx(START, END, cf);
        try (Workbook wb = openXlsx(cf)) {
            assertNoFormulaCells(wb);
        }
    }

    @Test
    @DisplayName("X08: 匯出檔是真正的 xlsx（ZIP 檔頭，可由 WorkbookFactory 開啟，非 CSV 冒充）")
    void testX08_XlsxIsRealZipFile() throws Exception {
        postSaleVoucher();
        Path file = tempDir.resolve("real_xlsx.xlsx");
        reportService.exportTrialBalanceXlsx(START, END, file);

        byte[] head = Files.readAllBytes(file);
        assertTrue(head.length > 4, "檔案不應為空");
        assertEquals((byte) 'P', head[0]);
        assertEquals((byte) 'K', head[1]);
        assertEquals((byte) 3, head[2]);
        assertEquals((byte) 4, head[3]);

        try (Workbook wb = openXlsx(file)) {
            assertNotNull(wb.getSheet("試算表"));
        }
    }

    /** 簡易 CSV 欄位解析（處理雙引號包覆與 "" 跳脫；金額欄為未包覆的純數字）。 */
    private static List<String> parseCsvRecord(String line) {
        List<String> fields = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    cur.append(c);
                }
            } else if (c == '"') {
                inQuotes = true;
            } else if (c == ',') {
                fields.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        fields.add(cur.toString());
        return fields;
    }

    @Test
    @DisplayName("X09: 僅匯出已過帳傳票——DRAFT 草稿金額不得出現在 CSV 與 xlsx 試算表／總分類帳")
    void testX09_DraftVouchersExcludedFromExports() throws Exception {
        postSaleVoucher(); // POSTED：1101 借 1000.00／4101 貸 1000.00
        voucherService.createDraft("2026-11-10", "未過帳草稿不得匯出", "Amy", List.of(
                entry("1101", "5000.00", "0"),
                entry("4101", "0", "5000.00")));

        // 試算表 CSV：1101 借方須仍為 1000.00，不得出現草稿的 5000.00／合計 6000.00
        Path tbCsv = tempDir.resolve("tb_draft.csv");
        reportService.exportTrialBalanceCsv(START, END, tbCsv);
        String tbContent = Files.readString(tbCsv);
        assertTrue(tbContent.contains("1000.00"), "已過帳金額應在 CSV 內");
        assertFalse(tbContent.contains("5000.00"), "草稿金額 5000.00 不得出現在 CSV 試算表");
        assertFalse(tbContent.contains("6000.00"), "草稿不得與已過帳金額合併");

        // 試算表 xlsx：1101 借方 100000 分
        Path tbXlsx = tempDir.resolve("tb_draft.xlsx");
        reportService.exportTrialBalanceXlsx(START, END, tbXlsx);
        try (Workbook wb = openXlsx(tbXlsx)) {
            Sheet sheet = wb.getSheet("試算表");
            Row cash = findRowByFirstCell(sheet, 1, "1101");
            assertMoneyCell(cash.getCell(4), 100000L);
            assertMoneyCell(cash.getCell(6), 100000L);
        }

        // 總分類帳 CSV／xlsx：不得出現草稿摘要與草稿金額
        long accountId = accountDao.findByCode("1101").orElseThrow().id();
        Path glCsv = tempDir.resolve("gl_draft.csv");
        reportService.exportGeneralLedgerCsv(accountId, "現金", START, END, glCsv);
        String glContent = Files.readString(glCsv);
        assertFalse(glContent.contains("未過帳草稿不得匯出"), "草稿摘要不得出現在 CSV 總分類帳");
        assertFalse(glContent.contains("5000.00"), "草稿金額不得出現在 CSV 總分類帳");

        Path glXlsx = tempDir.resolve("gl_draft.xlsx");
        reportService.exportGeneralLedgerXlsx(accountId, "現金", START, END, glXlsx);
        try (Workbook wb = openXlsx(glXlsx)) {
            Sheet sheet = wb.getSheet("總分類帳");
            int expectedRows = reportService.getGeneralLedger(accountId, START, END).size() + 2;
            assertEquals(expectedRows, sheet.getPhysicalNumberOfRows(),
                    "總分類帳列數應等於已過帳明細（含期初餘額列）＋標題列＋欄位列，草稿不得新增列數");
            for (int i = 2; i <= sheet.getLastRowNum(); i++) {
                assertNotEquals("未過帳草稿不得匯出", sheet.getRow(i).getCell(2).getStringCellValue());
            }
        }
    }

    @Test
    @DisplayName("X10: CSV 與 xlsx 內容一致——六份報表欄位相同，金額數值相同（試算表＋總分類帳逐欄比對）")
    void testX10_CsvAndXlsxAgree() throws Exception {
        postSaleVoucher();
        List<TrialBalanceItem> expectedTb = reportService.getTrialBalance(START, END);

        Path tbCsv = tempDir.resolve("tb_agree.csv");
        reportService.exportTrialBalanceCsv(START, END, tbCsv);
        Path tbXlsx = tempDir.resolve("tb_agree.xlsx");
        reportService.exportTrialBalanceXlsx(START, END, tbXlsx);

        List<String> csvLines = Files.readAllLines(tbCsv);
        assertFalse(csvLines.isEmpty());
        assertEquals(List.of("科目代號", "科目名稱", "科目類別", "借貸性別", "借方金額", "貸方金額", "淨餘額"),
                parseCsvRecord(csvLines.get(0).replace("\uFEFF", "")));
        assertEquals(expectedTb.size(), csvLines.size() - 1, "CSV 資料列數應等於試算表筆數");
        try (Workbook wb = openXlsx(tbXlsx)) {
            Sheet sheet = wb.getSheet("試算表");
            assertEquals(List.of("科目代號", "科目名稱", "科目類別", "借貸性別", "借方金額", "貸方金額", "淨餘額"),
                    headerTexts(sheet, 0));
            for (int i = 0; i < expectedTb.size(); i++) {
                TrialBalanceItem item = expectedTb.get(i);
                List<String> csvRow = parseCsvRecord(csvLines.get(i + 1));
                Row xlsxRow = sheet.getRow(i + 1);
                assertEquals(item.accountCode(), csvRow.get(0));
                assertEquals(item.accountCode(), xlsxRow.getCell(0).getStringCellValue());
                assertEquals(item.accountName(), csvRow.get(1));
                assertEquals(item.accountName(), xlsxRow.getCell(1).getStringCellValue());
                assertEquals(MoneyUtil.toMajor(item.totalDebitMinor()).toPlainString(), csvRow.get(4));
                assertMoneyCell(xlsxRow.getCell(4), item.totalDebitMinor());
                assertEquals(MoneyUtil.toMajor(item.totalCreditMinor()).toPlainString(), csvRow.get(5));
                assertMoneyCell(xlsxRow.getCell(5), item.totalCreditMinor());
                assertEquals(MoneyUtil.toMajor(item.netMinor()).toPlainString(), csvRow.get(6));
                assertMoneyCell(xlsxRow.getCell(6), item.netMinor());
            }
        }

        // 總分類帳：CSV 逐欄與 xlsx 逐格比對（含標題列）
        long accountId = accountDao.findByCode("1101").orElseThrow().id();
        List<GeneralLedgerItem> expectedGl = reportService.getGeneralLedger(accountId, START, END);
        Path glCsv = tempDir.resolve("gl_agree.csv");
        reportService.exportGeneralLedgerCsv(accountId, "現金", START, END, glCsv);
        Path glXlsx = tempDir.resolve("gl_agree.xlsx");
        reportService.exportGeneralLedgerXlsx(accountId, "現金", START, END, glXlsx);
        List<String> glLines = Files.readAllLines(glCsv);
        assertEquals("總分類帳 - \"現金\"", glLines.get(0).replace("\uFEFF", ""));
        assertEquals(List.of("傳票日期", "傳票編號", "摘要", "分錄序號", "備註", "借方金額", "貸方金額", "累積餘額"),
                parseCsvRecord(glLines.get(1)));
        try (Workbook wb = openXlsx(glXlsx)) {
            Sheet sheet = wb.getSheet("總分類帳");
            assertEquals("總分類帳 - 現金", sheet.getRow(0).getCell(0).getStringCellValue());
            for (int i = 0; i < expectedGl.size(); i++) {
                GeneralLedgerItem item = expectedGl.get(i);
                List<String> csvRow = parseCsvRecord(glLines.get(i + 2));
                Row xlsxRow = sheet.getRow(i + 2);
                assertEquals(item.voucherDate(), csvRow.get(0));
                assertEquals(item.voucherDate(), xlsxRow.getCell(0).getStringCellValue());
                assertEquals(item.voucherNo(), csvRow.get(1));
                assertEquals(item.summary(), csvRow.get(2));
                assertEquals(item.summary(), xlsxRow.getCell(2).getStringCellValue());
                assertEquals(String.valueOf(item.lineNo()), csvRow.get(3));
                assertEquals(item.memo(), csvRow.get(4));
                assertEquals(item.memo(), xlsxRow.getCell(4).getStringCellValue());
                assertEquals(MoneyUtil.toMajor(item.debitMinor()).toPlainString(), csvRow.get(5));
                assertMoneyCell(xlsxRow.getCell(5), item.debitMinor());
                assertEquals(MoneyUtil.toMajor(item.creditMinor()).toPlainString(), csvRow.get(6));
                assertMoneyCell(xlsxRow.getCell(6), item.creditMinor());
                assertEquals(MoneyUtil.toMajor(item.balanceMinor()).toPlainString(), csvRow.get(7));
                assertMoneyCell(xlsxRow.getCell(7), item.balanceMinor());
            }
        }
    }

    @Test
    @DisplayName("X11: CSV 公式注入防護——前導空白後接 =／+／-／@ 的備註亦須加 tab 前綴（與 xlsx 規則一致），正常文字不變")
    void testX11_CsvFormulaInjectionWithLeadingWhitespace() throws Exception {
        postVoucher("2026-11-05", "正常摘要", List.of(
                entry("1101", "  =9*9", "500.00", "0"),
                entry("4101", "正常備註", "0", "500.00")));
        postVoucher("2026-11-06", "正常摘要二", List.of(
                entry("1101", "=cmd|' /C calc'!A0", "300.00", "0"),
                entry("4101", "正常備註", "0", "300.00")));
        postVoucher("2026-11-07", "正常摘要三", List.of(
                entry("1101", "正常備註", "100.00", "0"),
                entry("4101", "正常備註", "0", "100.00")));

        long accountId = accountDao.findByCode("1101").orElseThrow().id();
        Path csv = tempDir.resolve("gl_csv_injection.csv");
        reportService.exportGeneralLedgerCsv(accountId, "現金", START, END, csv);
        String content = Files.readString(csv);

        // 前導空白＋= 的備註：tab 加在原始值最前面（與 xlsx 的單引號前綴對應的中和方式）
        assertTrue(content.contains("\"\t  =9*9\""), "前導空白後接 = 的備註須加 tab 前綴，實際內容：" + content);
        assertFalse(content.contains("\"  =9*9\""), "不得出現未中和的前導空白公式備註");
        assertTrue(content.contains("\"\t=cmd|' /C calc'!A0\""), "= 開頭的備註須加 tab 前綴");
        // 正常備註不得被加上 tab
        assertTrue(content.contains("\"正常備註\""), "正常備註應原樣輸出，不加前綴");
    }

    @Test
    @DisplayName("X12: C5 SXSSF 串流匯出——超過視窗列數（160 列 > 100）回讀完整，公式注入防護與金額數值不退化")
    void testX12_SxssfStreamingLargeExport() throws Exception {
        int count = 160;
        for (int i = 1; i <= count; i++) {
            String summary = i == 1 ? "=cmd批量匯出" : "批量匯出第" + i + "筆";
            String amount = i + ".00";
            postVoucher("2026-11-05", summary, List.of(
                    entry("1101", "備註" + i, amount, "0"),
                    entry("4101", "0", amount)));
        }
        long accountId = accountDao.findByCode("1101").orElseThrow().id();
        Path file = tempDir.resolve("general_ledger_large.xlsx");
        reportService.exportGeneralLedgerXlsx(accountId, "現金", START, END, file);

        try (Workbook wb = openXlsx(file)) {
            assertNoFormulaCells(wb);
            Sheet sheet = wb.getSheet("總分類帳");
            assertNotNull(sheet);
            int expectedRows = reportService.getGeneralLedger(accountId, START, END).size();
            assertTrue(expectedRows > 100, "資料列應超過 SXSSF 視窗 100 列，實際 " + expectedRows);
            assertEquals(expectedRows + 2, sheet.getPhysicalNumberOfRows(),
                    "標題列＋欄位列＋全部資料列應完整回讀（已 flush 列不得遺失）");
            boolean sawSanitized = false;
            boolean sawLast = false;
            for (int r = 2; r <= sheet.getLastRowNum(); r++) {
                Row row = sheet.getRow(r);
                assertNotNull(row, "第 " + r + " 列不得遺失");
                String summary = row.getCell(2).getStringCellValue();
                if ("'=cmd批量匯出".equals(summary)) {
                    sawSanitized = true;
                    assertEquals(CellType.STRING, row.getCell(2).getCellType());
                    assertMoneyCell(row.getCell(5), 100L);
                }
                if (("批量匯出第" + count + "筆").equals(summary)) {
                    sawLast = true;
                    assertEquals("備註" + count, row.getCell(4).getStringCellValue());
                    assertMoneyCell(row.getCell(5), count * 100L);
                    // 累積餘額＝1+2+...+160 元
                    assertMoneyCell(row.getCell(7), (long) count * (count + 1) / 2 * 100L);
                }
            }
            assertTrue(sawSanitized, "已 flush 區段的公式注入摘要仍須加單引號前綴");
            assertTrue(sawLast, "最後一筆資料列應完整回讀");
        }
    }
}
