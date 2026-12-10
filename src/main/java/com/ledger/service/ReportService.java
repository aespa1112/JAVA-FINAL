package com.ledger.service;

import com.ledger.dao.ReportDao;
import com.ledger.dao.ReportDaoExtra;
import com.ledger.exception.BusinessException;
import com.ledger.model.FinancialStatementItem;
import com.ledger.model.GeneralLedgerItem;
import com.ledger.model.TrialBalanceItem;
import com.ledger.util.MoneyUtil;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

public class ReportService {

    private final ReportDao reportDao;
    private final ReportDaoExtra reportDaoExtra;

    public ReportService() {
        this(new ReportDao(), new ReportDaoExtra());
    }

    public ReportService(ReportDao reportDao, ReportDaoExtra reportDaoExtra) {
        this.reportDao = reportDao;
        this.reportDaoExtra = reportDaoExtra;
    }

    public List<TrialBalanceItem> getTrialBalance(String startDate, String endDate) {
        try {
            return reportDao.getTrialBalance(startDate, endDate);
        } catch (SQLException e) {
            throw new BusinessException("查詢試算表失敗: " + e.getMessage(), e);
        }
    }

    public List<FinancialStatementItem> getBalanceSheet(String asOfDate) {
        if (asOfDate != null && !asOfDate.trim().isEmpty()) {
            try {
                LocalDate.parse(asOfDate.trim());
            } catch (DateTimeParseException e) {
                throw new BusinessException("資產負債表截止日期格式無效，請使用 YYYY-MM-DD 格式: " + asOfDate);
            }
        }
        try {
            return reportDao.getBalanceSheet(asOfDate);
        } catch (SQLException e) {
            throw new BusinessException("查詢資產負債表失敗: " + e.getMessage(), e);
        }
    }

    public List<FinancialStatementItem> getIncomeStatement(String startDate, String endDate) {
        try {
            return reportDao.getIncomeStatement(startDate, endDate);
        } catch (SQLException e) {
            throw new BusinessException("查詢損益表失敗: " + e.getMessage(), e);
        }
    }

    public List<GeneralLedgerItem> getGeneralLedger(long accountId, String startDate, String endDate) {
        try {
            return reportDao.getGeneralLedger(accountId, startDate, endDate);
        } catch (SQLException e) {
            throw new BusinessException("查詢總分類帳失敗: " + e.getMessage(), e);
        }
    }

    /** 權益變動表 */
    public List<FinancialStatementItem> getEquityChanges(String startDate, String endDate) {
        try {
            return reportDaoExtra.getEquityChanges(startDate, endDate);
        } catch (SQLException e) {
            throw new BusinessException("查詢權益變動表失敗: " + e.getMessage(), e);
        }
    }

    /** 現金流量表（簡化間接法，折舊／攤銷／呆帳以實際已過帳金額加回） */
    public List<FinancialStatementItem> getCashFlow(String startDate, String endDate) {
        try {
            return reportDaoExtra.getCashFlow(startDate, endDate);
        } catch (SQLException e) {
            throw new BusinessException("查詢現金流量表失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 某年度年結傳票轉入保留盈餘的金額（分，通常等於該年度淨利；虧損為負）。
     * 年結後損益表淨利應等於「資負表 3302 ＋ 本金額」。
     */
    public long getClosingTransferToRetained(int year) {
        try {
            return reportDao.closingTransferToRetained(year);
        } catch (SQLException e) {
            throw new BusinessException("查詢年結轉入保留盈餘失敗: " + e.getMessage(), e);
        }
    }

    /** 損益表現已採 EAS 分層格式（營業收入→毛利→營業利益→稅前淨利→本期淨利）。 */
    public List<FinancialStatementItem> getIncomeStatementLayers(String startDate, String endDate) {
        return getIncomeStatement(startDate, endDate);
    }

    private String escapeCsv(Object val) {
        if (val == null) return "\"\"";
        String s = String.valueOf(val);
        // 與 xlsx 的 safeXlsxText 相同規則：去除前導空白後若以 =、+、-、@ 開頭
        // 即視為公式注入風險（部分試算表應用程式會忽略前導空白），加 tab 前綴中和。
        String lead = s.stripLeading();
        if (!lead.isEmpty()) {
            char first = lead.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@') {
                s = "\t" + s;
            }
        }
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    private String formatMoneyCsv(long minor) {
        return MoneyUtil.toMajor(minor).toPlainString();
    }

    public void exportTrialBalanceCsv(String startDate, String endDate, Path targetFile) throws IOException {
        List<TrialBalanceItem> items = getTrialBalance(startDate, endDate);
        try (BufferedWriter writer = Files.newBufferedWriter(targetFile, StandardCharsets.UTF_8)) {
            writer.write('\ufeff');
            writer.write("科目代號,科目名稱,科目類別,借貸性別,借方金額,貸方金額,淨餘額\n");
            for (TrialBalanceItem item : items) {
                writer.write(String.format("%s,%s,%s,%s,%s,%s,%s\n",
                        escapeCsv(item.accountCode()),
                        escapeCsv(item.accountName()),
                        escapeCsv(item.accountType()),
                        escapeCsv(item.normalSide()),
                        formatMoneyCsv(item.totalDebitMinor()),
                        formatMoneyCsv(item.totalCreditMinor()),
                        formatMoneyCsv(item.netMinor())));
            }
        }
    }

    public void exportBalanceSheetCsv(String asOfDate, Path targetFile) throws IOException {
        List<FinancialStatementItem> items = getBalanceSheet(asOfDate);
        try (BufferedWriter writer = Files.newBufferedWriter(targetFile, StandardCharsets.UTF_8)) {
            writer.write('\ufeff');
            writer.write("報表分類,科目代號,科目名稱,金額\n");
            for (FinancialStatementItem item : items) {
                writer.write(String.format("%s,%s,%s,%s\n",
                        escapeCsv(item.section()),
                        escapeCsv(item.code()),
                        escapeCsv(item.name()),
                        formatMoneyCsv(item.amountMinor())));
            }
        }
    }

    public void exportIncomeStatementCsv(String startDate, String endDate, Path targetFile) throws IOException {
        List<FinancialStatementItem> items = getIncomeStatement(startDate, endDate);
        try (BufferedWriter writer = Files.newBufferedWriter(targetFile, StandardCharsets.UTF_8)) {
            writer.write('\ufeff');
            writer.write("報表分類,科目代號,科目名稱,金額\n");
            for (FinancialStatementItem item : items) {
                writer.write(String.format("%s,%s,%s,%s\n",
                        escapeCsv(item.section()),
                        escapeCsv(item.code()),
                        escapeCsv(item.name()),
                        formatMoneyCsv(item.amountMinor())));
            }
        }
    }

    public void exportEquityChangesCsv(String startDate, String endDate, Path targetFile) throws IOException {
        List<FinancialStatementItem> items = getEquityChanges(startDate, endDate);
        try (BufferedWriter writer = Files.newBufferedWriter(targetFile, StandardCharsets.UTF_8)) {
            writer.write('\ufeff');
            writer.write("報表分類,科目代號,科目名稱,金額\n");
            for (FinancialStatementItem item : items) {
                writer.write(String.format("%s,%s,%s,%s\n",
                        escapeCsv(item.section()),
                        escapeCsv(item.code()),
                        escapeCsv(item.name()),
                        formatMoneyCsv(item.amountMinor())));
            }
        }
    }

    public void exportCashFlowCsv(String startDate, String endDate, Path targetFile) throws IOException {
        List<FinancialStatementItem> items = getCashFlow(startDate, endDate);
        try (BufferedWriter writer = Files.newBufferedWriter(targetFile, StandardCharsets.UTF_8)) {
            writer.write('\ufeff');
            writer.write("報表分類,科目代號,科目名稱,金額\n");
            for (FinancialStatementItem item : items) {
                writer.write(String.format("%s,%s,%s,%s\n",
                        escapeCsv(item.section()),
                        escapeCsv(item.code()),
                        escapeCsv(item.name()),
                        formatMoneyCsv(item.amountMinor())));
            }
        }
    }

    public void exportGeneralLedgerCsv(long accountId, String accountName, String startDate, String endDate, Path targetFile) throws IOException {
        List<GeneralLedgerItem> items = getGeneralLedger(accountId, startDate, endDate);
        try (BufferedWriter writer = Files.newBufferedWriter(targetFile, StandardCharsets.UTF_8)) {
            writer.write('\ufeff');
            writer.write(String.format("總分類帳 - %s\n", escapeCsv(accountName)));
            writer.write("傳票日期,傳票編號,摘要,分錄序號,備註,借方金額,貸方金額,累積餘額\n");
            for (GeneralLedgerItem item : items) {
                writer.write(String.format("%s,%s,%s,%d,%s,%s,%s,%s\n",
                        escapeCsv(item.voucherDate()),
                        escapeCsv(item.voucherNo()),
                        escapeCsv(item.summary()),
                        item.lineNo(),
                        escapeCsv(item.memo()),
                        formatMoneyCsv(item.debitMinor()),
                        formatMoneyCsv(item.creditMinor()),
                        formatMoneyCsv(item.balanceMinor())));
            }
        }
    }

    // ------------------------------------------------------------------
    // Excel (.xlsx) 匯出（Apache POI）
    //
    // 公式注入防護規則（與 CSV 匯出的 escapeCsv 相同威脅模型，見 OWASP
    // CSV/Spreadsheet Injection）：試算表應用程式會把以 =、+、-、@ 開頭的
    // 儲存格內容解讀為公式／命令，攻擊者可藉由傳票摘要、備註等使用者可控
    // 文字觸發任意命令執行。因此：
    //   1. 所有文字一律以 STRING 型別儲存格寫入，永不建立 FORMULA 型別儲存格；
    //   2. 任何文字值在去除前導空白後若以 =、+、-、@ 開頭，一律在最前面加上
    //      一個單引號（'），使任何試算表應用程式都將其視為純文字；
    //   3. 此規則由唯一的共用 helper safeXlsxText() 強制執行，所有六份
    //      報表的文字儲存格（包含標題列與工作表標題）都經過它，金額與序號
    //      則以 NUMERIC 儲存格寫入，不受此規則影響。
    // ------------------------------------------------------------------

    /**
     * 公式注入防護：將文字值轉為可安全寫入試算表儲存格的字串。
     * 去除前導空白後若以 {@code =}、{@code +}、{@code -}、{@code @} 開頭，
     * 在原始值最前面加一個單引號（{@code '}），使試算表應用程式將其視為
     * 純文字而非公式。所有 XLSX 匯出的文字儲存格都必須經由此方法寫入；
     * 本方法絕不產生公式，呼叫端亦不得建立 FORMULA 型別儲存格。
     */
    private static String safeXlsxText(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.stripLeading();
        if (!trimmed.isEmpty()) {
            char first = trimmed.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@') {
                return "'" + value;
            }
        }
        return value;
    }

    /** 以 STRING 型別儲存格寫入文字（經 safeXlsxText 防護，永不為公式）。 */
    private static void setTextCell(Row row, int col, String value) {
        Cell cell = row.createCell(col, CellType.STRING);
        cell.setCellValue(safeXlsxText(value));
    }

    /** 以 NUMERIC 型別儲存格寫入金額（分轉元，與 CSV 的 formatMoneyCsv 數值相同）。 */
    private static void setMoneyCell(Row row, int col, long minor, CellStyle moneyStyle) {
        Cell cell = row.createCell(col, CellType.NUMERIC);
        cell.setCellValue(MoneyUtil.toMajor(minor).doubleValue());
        cell.setCellStyle(moneyStyle);
    }

    /** 以 NUMERIC 型別儲存格寫入整數（例如分錄序號）。 */
    private static void setIntCell(Row row, int col, int value) {
        Cell cell = row.createCell(col, CellType.NUMERIC);
        cell.setCellValue(value);
    }

    /**
     * 將一張報表寫入 .xlsx 檔。先寫入同一目錄下的暫存檔，成功後以原子移動
     * 取代目標檔；任何步驟失敗時刪除暫存檔，絕不留下寫一半的目標檔。
     *
     * @param targetFile 目標 .xlsx 檔
     * @param sheetName  工作表名稱
     * @param title      標題列文字（可為 null，表示無標題列；例如總分類帳沿用 CSV 的標題列）
     * @param headers    欄位標題列（粗體）
     * @param rows       資料列；每個元素為 String（文字儲存格）、Long（金額，分，寫為元數值）
     *                   或 Integer（整數數值），null 視為空文字
     */
    private void writeXlsx(Path targetFile, String sheetName, String title,
                           String[] headers, List<Object[]> rows) throws IOException {
        Path parent = targetFile.toAbsolutePath().getParent();
        Path tmp = Files.createTempFile(parent, targetFile.getFileName().toString(), ".tmp");
        try (Workbook wb = new XSSFWorkbook()) {
            Font headerFont = wb.createFont();
            headerFont.setBold(true);
            CellStyle headerStyle = wb.createCellStyle();
            headerStyle.setFont(headerFont);

            CellStyle moneyStyle = wb.createCellStyle();
            moneyStyle.setDataFormat(wb.createDataFormat().getFormat("#,##0.00"));

            Sheet sheet = wb.createSheet(sheetName);
            int rowIdx = 0;
            if (title != null) {
                Row titleRow = sheet.createRow(rowIdx++);
                setTextCell(titleRow, 0, title);
            }
            Row headerRow = sheet.createRow(rowIdx++);
            for (int i = 0; i < headers.length; i++) {
                Cell cell = headerRow.createCell(i, CellType.STRING);
                cell.setCellValue(safeXlsxText(headers[i]));
                cell.setCellStyle(headerStyle);
            }
            for (Object[] values : rows) {
                Row row = sheet.createRow(rowIdx++);
                for (int i = 0; i < values.length; i++) {
                    Object v = values[i];
                    if (v instanceof Long minor) {
                        setMoneyCell(row, i, minor, moneyStyle);
                    } else if (v instanceof Integer number) {
                        setIntCell(row, i, number);
                    } else if (v instanceof String text) {
                        setTextCell(row, i, text);
                    } else if (v == null) {
                        setTextCell(row, i, "");
                    } else {
                        setTextCell(row, i, String.valueOf(v));
                    }
                }
            }
            for (int i = 0; i < headers.length; i++) {
                sheet.autoSizeColumn(i);
            }
            try (OutputStream out = Files.newOutputStream(tmp)) {
                wb.write(out);
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(tmp);
            throw e;
        }
        try {
            Files.move(tmp, targetFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, targetFile, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private void writeXlsx(Path targetFile, String sheetName, String[] headers, List<Object[]> rows) throws IOException {
        writeXlsx(targetFile, sheetName, null, headers, rows);
    }

    /** 試算表 Excel 匯出。欄位與 exportTrialBalanceCsv 完全相同。 */
    public void exportTrialBalanceXlsx(String startDate, String endDate, Path targetFile) throws IOException {
        List<TrialBalanceItem> items = getTrialBalance(startDate, endDate);
        List<Object[]> rows = new ArrayList<>();
        for (TrialBalanceItem item : items) {
            rows.add(new Object[]{
                    item.accountCode(), item.accountName(), item.accountType(), item.normalSide(),
                    item.totalDebitMinor(), item.totalCreditMinor(), item.netMinor()});
        }
        writeXlsx(targetFile, "試算表",
                new String[]{"科目代號", "科目名稱", "科目類別", "借貸性別", "借方金額", "貸方金額", "淨餘額"},
                rows);
    }

    /** 資產負債表 Excel 匯出。欄位與 exportBalanceSheetCsv 完全相同。 */
    public void exportBalanceSheetXlsx(String asOfDate, Path targetFile) throws IOException {
        List<FinancialStatementItem> items = getBalanceSheet(asOfDate);
        List<Object[]> rows = new ArrayList<>();
        for (FinancialStatementItem item : items) {
            rows.add(new Object[]{item.section(), item.code(), item.name(), item.amountMinor()});
        }
        writeXlsx(targetFile, "資產負債表",
                new String[]{"報表分類", "科目代號", "科目名稱", "金額"},
                rows);
    }

    /** 損益表 Excel 匯出。欄位與 exportIncomeStatementCsv 完全相同。 */
    public void exportIncomeStatementXlsx(String startDate, String endDate, Path targetFile) throws IOException {
        List<FinancialStatementItem> items = getIncomeStatement(startDate, endDate);
        List<Object[]> rows = new ArrayList<>();
        for (FinancialStatementItem item : items) {
            rows.add(new Object[]{item.section(), item.code(), item.name(), item.amountMinor()});
        }
        writeXlsx(targetFile, "損益表",
                new String[]{"報表分類", "科目代號", "科目名稱", "金額"},
                rows);
    }

    /** 權益變動表 Excel 匯出。欄位與 exportEquityChangesCsv 完全相同。 */
    public void exportEquityChangesXlsx(String startDate, String endDate, Path targetFile) throws IOException {
        List<FinancialStatementItem> items = getEquityChanges(startDate, endDate);
        List<Object[]> rows = new ArrayList<>();
        for (FinancialStatementItem item : items) {
            rows.add(new Object[]{item.section(), item.code(), item.name(), item.amountMinor()});
        }
        writeXlsx(targetFile, "權益變動表",
                new String[]{"報表分類", "科目代號", "科目名稱", "金額"},
                rows);
    }

    /** 現金流量表 Excel 匯出。欄位與 exportCashFlowCsv 完全相同。 */
    public void exportCashFlowXlsx(String startDate, String endDate, Path targetFile) throws IOException {
        List<FinancialStatementItem> items = getCashFlow(startDate, endDate);
        List<Object[]> rows = new ArrayList<>();
        for (FinancialStatementItem item : items) {
            rows.add(new Object[]{item.section(), item.code(), item.name(), item.amountMinor()});
        }
        writeXlsx(targetFile, "現金流量表",
                new String[]{"報表分類", "科目代號", "科目名稱", "金額"},
                rows);
    }

    /** 總分類帳 Excel 匯出。欄位與 exportGeneralLedgerCsv 完全相同（含標題列）。 */
    public void exportGeneralLedgerXlsx(long accountId, String accountName, String startDate, String endDate, Path targetFile) throws IOException {
        List<GeneralLedgerItem> items = getGeneralLedger(accountId, startDate, endDate);
        List<Object[]> rows = new ArrayList<>();
        for (GeneralLedgerItem item : items) {
            rows.add(new Object[]{
                    item.voucherDate(), item.voucherNo(), item.summary(), item.lineNo(), item.memo(),
                    item.debitMinor(), item.creditMinor(), item.balanceMinor()});
        }
        writeXlsx(targetFile, "總分類帳", "總分類帳 - " + accountName,
                new String[]{"傳票日期", "傳票編號", "摘要", "分錄序號", "備註", "借方金額", "貸方金額", "累積餘額"},
                rows);
    }
}
