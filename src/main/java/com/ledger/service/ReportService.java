package com.ledger.service;

import com.ledger.dao.ReportDao;
import com.ledger.dao.ReportDaoExtra;
import com.ledger.dao.ReportNoteDao;
import com.ledger.dao.ReportNoteDao.ReportNote;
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
import java.util.Map;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.streaming.SXSSFSheet;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;

public class ReportService {

    /** SXSSF 串流視窗：記憶體保留的最近列數（C5），其餘列 flush 至暫存檔。 */
    static final int ROW_ACCESS_WINDOW = 100;

    private final ReportDao reportDao;
    private final ReportDaoExtra reportDaoExtra;
    private final ReportNoteService noteService;

    public ReportService() {
        this(new ReportDao(), new ReportDaoExtra());
    }

    public ReportService(ReportDao reportDao, ReportDaoExtra reportDaoExtra) {
        this(reportDao, reportDaoExtra, new ReportNoteService());
    }

    public ReportService(ReportDao reportDao, ReportDaoExtra reportDaoExtra, ReportNoteService noteService) {
        this.reportDao = reportDao;
        this.reportDaoExtra = reportDaoExtra;
        this.noteService = noteService;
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
            List<FinancialStatementItem> items = new ArrayList<>(reportDao.getIncomeStatement(startDate, endDate));
            // P1-01：損益表增加 OCI 段落——本期淨利之後列示 34xx 明細、
            // 其他綜合損益合計，再得綜合損益總額（本期淨利＋其他綜合損益）。
            // 代號／名稱刻意避開 "NET" 與「本期淨利」，以免勾稽服務誤取綜合損益總額為淨利。
            long netIncome = 0;
            for (FinancialStatementItem item : items) {
                if ("NET_INCOME".equals(item.code())) netIncome = item.amountMinor();
            }
            long oci = 0;
            for (FinancialStatementItem detail : reportDaoExtra.getOciDetails(startDate, endDate)) {
                items.add(new FinancialStatementItem("其他綜合損益",
                        detail.code(), detail.name(), detail.amountMinor()));
                oci += detail.amountMinor();
            }
            items.add(new FinancialStatementItem("其他綜合損益", "OCI", "其他綜合損益合計", oci));
            items.add(new FinancialStatementItem("結算", "TOTAL_COMPREHENSIVE_INCOME",
                    "綜合損益總額", netIncome + oci));
            return items;
        } catch (SQLException e) {
            throw new BusinessException("查詢損益表失敗: " + e.getMessage(), e);
        }
    }

    /** 本期其他綜合損益（分）：期間內 34xx 權益科目貸方淨額變動合計。 */
    public long getOciChange(String startDate, String endDate) {
        try {
            return reportDaoExtra.ociChange(startDate, endDate);
        } catch (SQLException e) {
            throw new BusinessException("查詢其他綜合損益失敗: " + e.getMessage(), e);
        }
    }

    /** 本期其他綜合損益明細（分）：逐一列示有變動的 34xx 科目。 */
    public List<FinancialStatementItem> getOciDetails(String startDate, String endDate) {
        try {
            return reportDaoExtra.getOciDetails(startDate, endDate);
        } catch (SQLException e) {
            throw new BusinessException("查詢其他綜合損益失敗: " + e.getMessage(), e);
        }
    }

    /** 某年度財務報表附註最新版（各類型一列）。 */
    public List<ReportNote> getReportNotes(int fiscalYear) {
        return noteService.listLatest(fiscalYear);
    }

    /** 流動與非流動分類標準揭露文字（優先取當年度人工附註，否則為預設文字）。 */
    public String getClassificationDisclosure(int fiscalYear) {
        return noteService.getClassificationDisclosure(fiscalYear);
    }

    /** 由日期推年度（無法解析或為空時取今年），供匯出附註區段使用。 */
    static int fiscalYearOf(String date) {
        if (date != null && !date.isBlank()) {
            try {
                return LocalDate.parse(date.trim()).getYear();
            } catch (DateTimeParseException ignored) {
                // 退回今年
            }
        }
        return LocalDate.now().getYear();
    }

    /**
     * 當年度是否有人工分類標準文字（P3 四處揭露統一口徑）：分類標準
     * 附註存在且說明欄位非空白才算人工版；僅有結構化欄位、說明空白
     * 者揭露文字仍取預設（與
     * {@link ReportNoteService#getClassificationDisclosure} 同口徑），
     * 匯出須另附預設揭露列。資產負債表單期／比較期 × CSV／xlsx
     * 四處共用本判定：人工版出現一次、無人工版時預設列出現一次，
     * 不重複、不缺漏。
     */
    private static boolean hasManualClassificationText(List<ReportNote> notes) {
        return notes.stream().anyMatch(n ->
                ReportNoteDao.NoteType.CLASSIFICATION_STANDARD.code().equals(n.noteType())
                        && n.content() != null && !n.content().isBlank());
    }

    /**
     * 在 CSV 匯出檔尾附加附註區段（P1-03）。當年度無附註且不需分類標準時
     * 不附加任何內容，既有匯出輸出完全不變。
     * 附註內容的換行在 CSV 內以空白取代（維持每筆附註一行，利於逐行讀取）；
     * 「內容」為說明欄位值，結構化欄位值另列「欄位明細」欄（標籤=值）；
     * OCI 附註勾稽不一致時欄位明細加註差異金額（M4，見
     * {@link #fieldDetailTextWithOciWarning}）。
     * 分類標準揭露（P3）：人工版優先且只出現一次（即附註列本身）；
     * 無人工文字時另附預設列（標題「流動與非流動分類標準（預設）」），
     * 與 xlsx 附註工作表同口徑。
     */
    private void appendNotesSection(BufferedWriter writer, int fiscalYear,
                                    boolean includeClassificationDisclosure) throws IOException {
        List<ReportNote> notes = noteService.listLatest(fiscalYear);
        boolean hasClassification = hasManualClassificationText(notes);
        if (notes.isEmpty() && !includeClassificationDisclosure) {
            return;
        }
        writer.write("\n財務報表附註\n");
        writer.write("附註類型,標題,版本,內容,欄位明細\n");
        for (ReportNote note : notes) {
            writer.write(String.format("%s,%s,%s,%s,%s\n",
                    escapeCsv(note.typeLabel()),
                    escapeCsv(note.title()),
                    escapeCsv("v" + note.version()),
                    escapeCsv(note.content().replaceAll("\\R", " ")),
                    escapeCsv(fieldDetailTextWithOciWarning(note))));
        }
        if (includeClassificationDisclosure && !hasClassification) {
            writer.write(String.format("%s,%s,%s,%s,%s\n",
                    escapeCsv(ReportNoteDao.NoteType.CLASSIFICATION_STANDARD.label()),
                    escapeCsv("流動與非流動分類標準（預設）"),
                    escapeCsv("—"),
                    escapeCsv(noteService.getClassificationDisclosure(fiscalYear).replaceAll("\\R", " ")),
                    escapeCsv("")));
        }
    }

    /**
     * 匯出「欄位明細」文字（M4）：OCI 附註本期金額與該年度 34xx
     * 淨變動不一致時，於欄位明細加註差異金額（差異＝附註金額 −
     * 34xx 淨變動，帶正負號；勾稽口徑見
     * {@link ReportNoteService#checkOciReconciliation}）。一致、未填
     * 本期金額或非 OCI 附註時與原欄位明細相同。僅加註，不阻擋匯出、
     * 不改寫附註或帳務任一邊。
     */
    private String fieldDetailTextWithOciWarning(ReportNote note) {
        String detail = note.fieldDetailText();
        var reconciliation = noteService.checkOciReconciliation(note);
        if (reconciliation.isEmpty() || reconciliation.get().matches()) {
            return detail;
        }
        String annotation = reconciliation.get().exportAnnotation();
        return detail.isEmpty() ? annotation : detail + "；" + annotation;
    }

    /** 某年度附註單獨 CSV 匯出（最新版，各類型一列）。 */
    public void exportNotesCsv(int fiscalYear, Path targetFile) throws IOException {
        List<ReportNote> notes = noteService.listLatest(fiscalYear);
        try (BufferedWriter writer = Files.newBufferedWriter(targetFile, StandardCharsets.UTF_8)) {
            writer.write('\ufeff');
            writer.write("年度,附註類型,標題,版本,建立者,更新時間,內容,欄位明細\n");
            for (ReportNote note : notes) {
                writer.write(String.format("%d,%s,%s,%s,%s,%s,%s,%s\n",
                        note.fiscalYear(),
                        escapeCsv(note.typeLabel()),
                        escapeCsv(note.title()),
                        escapeCsv("v" + note.version()),
                        escapeCsv(note.createdBy()),
                        escapeCsv(note.updatedAt()),
                        escapeCsv(note.content().replaceAll("\\R", " ")),
                        escapeCsv(fieldDetailTextWithOciWarning(note))));
            }
        }
    }

    /** 某年度附註單獨 Excel 匯出（最新版，各類型一列；文字經公式注入防護）。 */
    public void exportNotesXlsx(int fiscalYear, Path targetFile) throws IOException {
        List<ReportNote> notes = noteService.listLatest(fiscalYear);
        List<Object[]> rows = new ArrayList<>();
        for (ReportNote note : notes) {
            rows.add(new Object[]{
                    note.fiscalYear(), note.typeLabel(), note.title(), note.version(),
                    note.createdBy(), note.updatedAt(), note.content(), fieldDetailTextWithOciWarning(note)});
        }
        writeXlsx(targetFile, "附註",
                new String[]{"年度", "附註類型", "標題", "版本", "建立者", "更新時間", "內容", "欄位明細"},
                rows);
    }

    public List<GeneralLedgerItem> getGeneralLedger(long accountId, String startDate, String endDate) {
        try {
            return reportDao.getGeneralLedger(accountId, startDate, endDate);
        } catch (SQLException e) {
            throw new BusinessException("查詢總分類帳失敗: " + e.getMessage(), e);
        }
    }

    /** 明細分類帳（port 自 r13） */
    public Map<String, List<GeneralLedgerItem>> getSubLedger(String accountCodePrefix, String startDate, String endDate) {
        try {
            return reportDao.getSubLedger(accountCodePrefix, startDate, endDate);
        } catch (SQLException e) {
            throw new BusinessException("查詢明細分類帳失敗: " + e.getMessage(), e);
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

    /** 現金流量表（完整間接法：淨利＋非現金加回＋營運資金變動，分營業／投資／籌資活動） */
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

    // ------------------------------------------------------------------
    // 比較期報表（v6；依《商業會計處理準則》，對外財務報表採兩期對照）
    //
    // 本期與上期各自以既有查詢取得後，依科目代號合併：本期有的列在前（維持
    // 本期順序），僅上期有的列補在後（依代號排序）。金額皆為分；上期無該科目
    // 時上期金額為 0。總分類帳為逐筆明細，不做比較期欄位。
    // ------------------------------------------------------------------

    /** 比較期報表列：本期金額＋上期金額（皆為分）。 */
    public record ComparativeRow(String section, String code, String name,
                                 long amountMinor, long priorAmountMinor) {
    }

    /** 比較期試算表列：本期借／貸／淨額＋上期借／貸／淨額（皆為分）。 */
    public record ComparativeTrialRow(String accountCode, String accountName, String accountType,
                                      String normalSide,
                                      long totalDebitMinor, long totalCreditMinor, long netMinor,
                                      long priorTotalDebitMinor, long priorTotalCreditMinor,
                                      long priorNetMinor) {
    }

    private static List<ComparativeRow> mergeComparative(
            List<FinancialStatementItem> current, List<FinancialStatementItem> prior) {
        java.util.Map<String, Long> priorByCode = new java.util.LinkedHashMap<>();
        for (FinancialStatementItem item : prior) {
            priorByCode.put(item.code(), item.amountMinor());
        }
        List<ComparativeRow> rows = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (FinancialStatementItem item : current) {
            rows.add(new ComparativeRow(item.section(), item.code(), item.name(),
                    item.amountMinor(), priorByCode.getOrDefault(item.code(), 0L)));
            seen.add(item.code());
        }
        List<FinancialStatementItem> priorOnly = new ArrayList<>();
        for (FinancialStatementItem item : prior) {
            if (!seen.contains(item.code())) {
                priorOnly.add(item);
            }
        }
        priorOnly.sort(java.util.Comparator.comparing(FinancialStatementItem::code));
        for (FinancialStatementItem item : priorOnly) {
            rows.add(new ComparativeRow(item.section(), item.code(), item.name(),
                    0L, item.amountMinor()));
        }
        return rows;
    }

    /** 試算表比較期（本期與上期皆僅計已過帳分錄）。 */
    public List<ComparativeTrialRow> getTrialBalanceComparison(
            String startDate, String endDate, String priorStartDate, String priorEndDate) {
        List<TrialBalanceItem> current = getTrialBalance(startDate, endDate);
        List<TrialBalanceItem> prior = getTrialBalance(priorStartDate, priorEndDate);
        java.util.Map<String, TrialBalanceItem> priorByCode = new java.util.LinkedHashMap<>();
        for (TrialBalanceItem item : prior) {
            priorByCode.put(item.accountCode(), item);
        }
        List<ComparativeTrialRow> rows = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (TrialBalanceItem item : current) {
            TrialBalanceItem p = priorByCode.get(item.accountCode());
            rows.add(new ComparativeTrialRow(item.accountCode(), item.accountName(), item.accountType(),
                    item.normalSide(), item.totalDebitMinor(), item.totalCreditMinor(), item.netMinor(),
                    p == null ? 0L : p.totalDebitMinor(),
                    p == null ? 0L : p.totalCreditMinor(),
                    p == null ? 0L : p.netMinor()));
            seen.add(item.accountCode());
        }
        List<TrialBalanceItem> priorOnly = new ArrayList<>();
        for (TrialBalanceItem item : prior) {
            if (!seen.contains(item.accountCode())) {
                priorOnly.add(item);
            }
        }
        priorOnly.sort(java.util.Comparator.comparing(TrialBalanceItem::accountCode));
        for (TrialBalanceItem item : priorOnly) {
            rows.add(new ComparativeTrialRow(item.accountCode(), item.accountName(), item.accountType(),
                    item.normalSide(), 0L, 0L, 0L,
                    item.totalDebitMinor(), item.totalCreditMinor(), item.netMinor()));
        }
        return rows;
    }

    /** 資產負債表比較期（本期截止日與上期截止日）。 */
    public List<ComparativeRow> getBalanceSheetComparison(String asOfDate, String priorAsOfDate) {
        return mergeComparative(getBalanceSheet(asOfDate), getBalanceSheet(priorAsOfDate));
    }

    /** 損益表比較期。 */
    public List<ComparativeRow> getIncomeStatementComparison(
            String startDate, String endDate, String priorStartDate, String priorEndDate) {
        return mergeComparative(getIncomeStatement(startDate, endDate),
                getIncomeStatement(priorStartDate, priorEndDate));
    }

    /** 權益變動表比較期。 */
    public List<ComparativeRow> getEquityChangesComparison(
            String startDate, String endDate, String priorStartDate, String priorEndDate) {
        return mergeComparative(getEquityChanges(startDate, endDate),
                getEquityChanges(priorStartDate, priorEndDate));
    }

    /** 現金流量表比較期。 */
    public List<ComparativeRow> getCashFlowComparison(
            String startDate, String endDate, String priorStartDate, String priorEndDate) {
        return mergeComparative(getCashFlow(startDate, endDate),
                getCashFlow(priorStartDate, priorEndDate));
    }

    /** 試算表比較期 CSV 匯出。欄位：本期借／貸／淨額＋上期借／貸／淨額。 */
    public void exportTrialBalanceComparisonCsv(String startDate, String endDate,
                                                String priorStartDate, String priorEndDate,
                                                Path targetFile) throws IOException {
        List<ComparativeTrialRow> rows = getTrialBalanceComparison(startDate, endDate, priorStartDate, priorEndDate);
        try (BufferedWriter writer = Files.newBufferedWriter(targetFile, StandardCharsets.UTF_8)) {
            writer.write('\ufeff');
            writer.write("科目代號,科目名稱,科目類別,借貸性別,本期借方金額,本期貸方金額,本期淨餘額,上期借方金額,上期貸方金額,上期淨餘額\n");
            for (ComparativeTrialRow row : rows) {
                writer.write(String.format("%s,%s,%s,%s,%s,%s,%s,%s,%s,%s\n",
                        escapeCsv(row.accountCode()),
                        escapeCsv(row.accountName()),
                        escapeCsv(row.accountType()),
                        escapeCsv(row.normalSide()),
                        formatMoneyCsv(row.totalDebitMinor()),
                        formatMoneyCsv(row.totalCreditMinor()),
                        formatMoneyCsv(row.netMinor()),
                        formatMoneyCsv(row.priorTotalDebitMinor()),
                        formatMoneyCsv(row.priorTotalCreditMinor()),
                        formatMoneyCsv(row.priorNetMinor())));
            }
            appendNotesSection(writer, fiscalYearOf(endDate), false);
        }
    }

    /** 試算表比較期 Excel 匯出。欄位與 CSV 版完全相同。 */
    public void exportTrialBalanceComparisonXlsx(String startDate, String endDate,
                                                 String priorStartDate, String priorEndDate,
                                                 Path targetFile) throws IOException {
        List<ComparativeTrialRow> rows = getTrialBalanceComparison(startDate, endDate, priorStartDate, priorEndDate);
        List<Object[]> xlsxRows = new ArrayList<>();
        for (ComparativeTrialRow row : rows) {
            xlsxRows.add(new Object[]{
                    row.accountCode(), row.accountName(), row.accountType(), row.normalSide(),
                    row.totalDebitMinor(), row.totalCreditMinor(), row.netMinor(),
                    row.priorTotalDebitMinor(), row.priorTotalCreditMinor(), row.priorNetMinor()});
        }
        writeXlsx(targetFile, "試算表",
                new String[]{"科目代號", "科目名稱", "科目類別", "借貸性別",
                        "本期借方金額", "本期貸方金額", "本期淨餘額",
                        "上期借方金額", "上期貸方金額", "上期淨餘額"},
                xlsxRows, fiscalYearOf(endDate));
    }

    private void exportComparativeCsv(List<ComparativeRow> rows, int fiscalYear,
                                      boolean includeClassificationDisclosure, Path targetFile) throws IOException {
        try (BufferedWriter writer = Files.newBufferedWriter(targetFile, StandardCharsets.UTF_8)) {
            writer.write('\ufeff');
            writer.write("報表分類,科目代號,科目名稱,本期金額,上期金額\n");
            for (ComparativeRow row : rows) {
                writer.write(String.format("%s,%s,%s,%s,%s\n",
                        escapeCsv(row.section()),
                        escapeCsv(row.code()),
                        escapeCsv(row.name()),
                        formatMoneyCsv(row.amountMinor()),
                        formatMoneyCsv(row.priorAmountMinor())));
            }
            appendNotesSection(writer, fiscalYear, includeClassificationDisclosure);
        }
    }

    private void exportComparativeXlsx(List<ComparativeRow> rows, String sheetName,
                                       int notesFiscalYear, Path targetFile) throws IOException {
        List<Object[]> xlsxRows = new ArrayList<>();
        for (ComparativeRow row : rows) {
            xlsxRows.add(new Object[]{row.section(), row.code(), row.name(),
                    row.amountMinor(), row.priorAmountMinor()});
        }
        writeXlsx(targetFile, sheetName,
                new String[]{"報表分類", "科目代號", "科目名稱", "本期金額", "上期金額"},
                xlsxRows, notesFiscalYear);
    }

    /** 資產負債表比較期 CSV／Excel 匯出（附分類標準揭露）。 */
    public void exportBalanceSheetComparisonCsv(String asOfDate, String priorAsOfDate, Path targetFile) throws IOException {
        exportComparativeCsv(getBalanceSheetComparison(asOfDate, priorAsOfDate),
                fiscalYearOf(asOfDate), true, targetFile);
    }

    public void exportBalanceSheetComparisonXlsx(String asOfDate, String priorAsOfDate, Path targetFile) throws IOException {
        exportComparativeXlsx(getBalanceSheetComparison(asOfDate, priorAsOfDate), "資產負債表",
                fiscalYearOf(asOfDate), targetFile);
    }

    /** 損益表比較期 CSV／Excel 匯出。 */
    public void exportIncomeStatementComparisonCsv(String startDate, String endDate,
                                                   String priorStartDate, String priorEndDate,
                                                   Path targetFile) throws IOException {
        exportComparativeCsv(getIncomeStatementComparison(startDate, endDate, priorStartDate, priorEndDate),
                fiscalYearOf(endDate), false, targetFile);
    }

    public void exportIncomeStatementComparisonXlsx(String startDate, String endDate,
                                                    String priorStartDate, String priorEndDate,
                                                    Path targetFile) throws IOException {
        exportComparativeXlsx(getIncomeStatementComparison(startDate, endDate, priorStartDate, priorEndDate), "損益表",
                fiscalYearOf(endDate), targetFile);
    }

    /** 權益變動表比較期 CSV／Excel 匯出。 */
    public void exportEquityChangesComparisonCsv(String startDate, String endDate,
                                                 String priorStartDate, String priorEndDate,
                                                 Path targetFile) throws IOException {
        exportComparativeCsv(getEquityChangesComparison(startDate, endDate, priorStartDate, priorEndDate),
                fiscalYearOf(endDate), false, targetFile);
    }

    public void exportEquityChangesComparisonXlsx(String startDate, String endDate,
                                                  String priorStartDate, String priorEndDate,
                                                  Path targetFile) throws IOException {
        exportComparativeXlsx(getEquityChangesComparison(startDate, endDate, priorStartDate, priorEndDate), "權益變動表",
                fiscalYearOf(endDate), targetFile);
    }

    /** 現金流量表比較期 CSV／Excel 匯出。 */
    public void exportCashFlowComparisonCsv(String startDate, String endDate,
                                            String priorStartDate, String priorEndDate,
                                            Path targetFile) throws IOException {
        exportComparativeCsv(getCashFlowComparison(startDate, endDate, priorStartDate, priorEndDate),
                fiscalYearOf(endDate), false, targetFile);
    }

    public void exportCashFlowComparisonXlsx(String startDate, String endDate,
                                             String priorStartDate, String priorEndDate,
                                             Path targetFile) throws IOException {
        exportComparativeXlsx(getCashFlowComparison(startDate, endDate, priorStartDate, priorEndDate), "現金流量表",
                fiscalYearOf(endDate), targetFile);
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
            appendNotesSection(writer, fiscalYearOf(endDate), false);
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
            appendNotesSection(writer, fiscalYearOf(asOfDate), true);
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
            appendNotesSection(writer, fiscalYearOf(endDate), false);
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
            appendNotesSection(writer, fiscalYearOf(endDate), false);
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
            appendNotesSection(writer, fiscalYearOf(endDate), false);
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
            appendNotesSection(writer, fiscalYearOf(endDate), false);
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
        writeXlsx(targetFile, sheetName, title, headers, rows, null);
    }

    /**
     * 將一張報表寫入 .xlsx 檔；{@code notesFiscalYear} 非空時另加「附註」工作表
     *（P1-03：當年度附註最新版各類型一列；無附註時寫入一列「本年度尚無已登錄之附註」；
     * 附註文字同樣經 safeXlsxText 防護，永不產生公式儲存格）。
     * 主工作表的欄位／列數與舊版完全相同，既有匯出測試不受影響。
     */
    private void writeXlsx(Path targetFile, String sheetName, String title,
                           String[] headers, List<Object[]> rows, Integer notesFiscalYear) throws IOException {
        Path parent = targetFile.toAbsolutePath().getParent();
        Path tmp = Files.createTempFile(parent, targetFile.getFileName().toString(), ".tmp");
        // C5：SXSSF 串流寫入——記憶體僅保留最近 ROW_ACCESS_WINDOW 列，
        // 已 flush 的列落入暫存檔；本方法逐列循序建立、不回頭存取舊列，
        // 與 SXSSF 相容。dispose() 釋放暫存檔，close() 釋放工作簿資源。
        SXSSFWorkbook wb = new SXSSFWorkbook(ROW_ACCESS_WINDOW);
        try {
            Font headerFont = wb.createFont();
            headerFont.setBold(true);
            CellStyle headerStyle = wb.createCellStyle();
            headerStyle.setFont(headerFont);

            CellStyle moneyStyle = wb.createCellStyle();
            moneyStyle.setDataFormat(wb.createDataFormat().getFormat("#,##0.00"));

            SXSSFSheet sheet = wb.createSheet(sheetName);
            // SXSSF 的 autoSizeColumn 須在寫列前啟用欄寬追蹤，否則僅量測
            // 仍在視窗內的列；追蹤成本為每欄一個最大寬度，與列數無關。
            sheet.trackAllColumnsForAutoSizing();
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
            if (notesFiscalYear != null) {
                addNotesSheet(wb, headerStyle, notesFiscalYear);
            }
            try (OutputStream out = Files.newOutputStream(tmp)) {
                wb.write(out);
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(tmp);
            throw e;
        } finally {
            wb.close(); // POI close() 一併清除 SXSSF 暫存檔（dispose 已 deprecated）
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

    private void writeXlsx(Path targetFile, String sheetName, String[] headers,
                           List<Object[]> rows, int notesFiscalYear) throws IOException {
        writeXlsx(targetFile, sheetName, null, headers, rows, notesFiscalYear);
    }

    /**
     * 在工作簿內新增「附註」工作表（P1-03，P3 統一口徑）：當年度附註
     * 最新版各類型一列；流動與非流動分類標準揭露與 CSV 同口徑——
     * 人工版即附註列本身、只出現一次（不再於末列重複揭露列），
     * 無人工文字時末列附預設列（標題「流動與非流動分類標準（預設）」、
     * 版本「—」，與 CSV 相同；供資產負債表以外的報表匯出亦可查閱）。
     */
    private void addNotesSheet(SXSSFWorkbook wb, CellStyle headerStyle, int fiscalYear) {
        SXSSFSheet sheet = wb.createSheet("附註");
        sheet.trackAllColumnsForAutoSizing();
        String[] headers = {"年度", "附註類型", "標題", "版本", "建立者", "更新時間", "內容", "欄位明細"};
        Row headerRow = sheet.createRow(0);
        for (int i = 0; i < headers.length; i++) {
            Cell cell = headerRow.createCell(i, CellType.STRING);
            cell.setCellValue(safeXlsxText(headers[i]));
            cell.setCellStyle(headerStyle);
        }
        List<ReportNote> notes = noteService.listLatest(fiscalYear);
        int rowIdx = 1;
        for (ReportNote note : notes) {
            Row row = sheet.createRow(rowIdx++);
            setIntCell(row, 0, note.fiscalYear());
            setTextCell(row, 1, note.typeLabel());
            setTextCell(row, 2, note.title());
            setIntCell(row, 3, note.version());
            setTextCell(row, 4, note.createdBy());
            setTextCell(row, 5, note.updatedAt());
            setTextCell(row, 6, note.content());
            setTextCell(row, 7, fieldDetailTextWithOciWarning(note));
        }
        if (notes.isEmpty()) {
            Row row = sheet.createRow(rowIdx++);
            setTextCell(row, 0, "本年度尚無已登錄之附註");
        }
        if (!hasManualClassificationText(notes)) {
            Row stdRow = sheet.createRow(rowIdx++);
            setIntCell(stdRow, 0, fiscalYear);
            setTextCell(stdRow, 1, ReportNoteDao.NoteType.CLASSIFICATION_STANDARD.label());
            setTextCell(stdRow, 2, "流動與非流動分類標準（預設）");
            setTextCell(stdRow, 3, "—");
            setTextCell(stdRow, 4, "");
            setTextCell(stdRow, 5, "");
            setTextCell(stdRow, 6, noteService.getClassificationDisclosure(fiscalYear));
            setTextCell(stdRow, 7, "");
        }
        for (int i = 0; i < headers.length; i++) {
            if (i == 6 || i == 7) {
                sheet.setColumnWidth(i, 120 * 256);
            } else {
                sheet.autoSizeColumn(i);
            }
        }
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
                rows, fiscalYearOf(endDate));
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
                rows, fiscalYearOf(asOfDate));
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
                rows, fiscalYearOf(endDate));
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
                rows, fiscalYearOf(endDate));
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
                rows, fiscalYearOf(endDate));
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
                rows, fiscalYearOf(endDate));
    }
}
