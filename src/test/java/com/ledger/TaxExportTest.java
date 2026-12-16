package com.ledger;

import com.ledger.exception.BusinessException;
import com.ledger.service.TaxExportService;
import com.ledger.service.TaxExportService.CitExportData;
import com.ledger.service.TaxExportService.Vat401Data;
import com.ledger.service.TaxExportService.WithholdingRow;
import com.ledger.util.MoneyUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P1-05 官方申報資料檔匯出測試（TaxExportService，純字串產生，無資料庫）。
 *
 * <p>驗證：401 CSV 與扣繳憑單 CSV／固定格式文字檔的欄位、金額、合計、
 * 檔頭定位文字（供外部官方申報系統使用的資料檔，非申報本身），以及
 * 輸入驗證。UI 按鈕不在本次範圍。</p>
 */
public class TaxExportTest {

    private final TaxExportService exportService = new TaxExportService();

    @Test
    @DisplayName("P1-05: 401 營業稅申報資料檔 CSV（欄位、金額、檔頭定位文字）")
    void exportVat401Csv() {
        // 銷售額 1,000,000 元、銷項 50,000 元、進項 30,000 元、上期留抵 5,000 元、
        // 應納 15,000 元、留抵 0 元
        String csv = exportService.exportVat401Csv(new Vat401Data(
                "22099131", "測試商行", 115, 2,
                MoneyUtil.toMinor("1000000"), MoneyUtil.toMinor("50000"),
                MoneyUtil.toMinor("30000"), MoneyUtil.toMinor("5000"),
                MoneyUtil.toMinor("15000"), 0L));

        String[] lines = csv.split("\n");
        assertEquals(3, lines.length);
        // 檔頭第一列即為定位文字：資料檔、非申報本身、官方申報系統辦理
        assertTrue(lines[0].contains("供外部官方申報系統使用的資料檔"));
        assertTrue(lines[0].contains("非申報本身"));
        assertTrue(lines[0].contains("官方申報系統辦理"));
        assertTrue(lines[1].contains("統一編號"));
        assertTrue(lines[1].contains("銷售額"));
        assertTrue(lines[1].contains("本期應納稅額"));
        assertTrue(lines[2].contains("22099131"));
        assertTrue(lines[2].contains("1000000"));
        assertTrue(lines[2].contains("50000"));
        assertTrue(lines[2].contains("30000"));
        assertTrue(lines[2].contains("15000"));
        // 絕對不宣稱可直接申報
        assertFalse(csv.contains("直接申報"));
        assertFalse(csv.contains("已完成申報"));
    }

    @Test
    @DisplayName("P1-05: 401 留抵情境（應納 0、留抵 15,000 元）")
    void exportVat401Carryforward() {
        String csv = exportService.exportVat401Csv(new Vat401Data(
                "22099131", "測試商行", 115, 2,
                MoneyUtil.toMinor("100000"), MoneyUtil.toMinor("5000"),
                MoneyUtil.toMinor("20000"), 0L, 0L, MoneyUtil.toMinor("15000")));
        assertTrue(csv.contains("15000"));
        assertTrue(csv.contains("非申報本身"));
    }

    @Test
    @DisplayName("P1-05: 401 輸入驗證（統編格式、期別、負金額拒絕）")
    void exportVat401Validation() {
        assertThrows(BusinessException.class, () -> exportService.exportVat401Csv(new Vat401Data(
                "1234567", "測試商行", 115, 2, 0L, 0L, 0L, 0L, 0L, 0L)));
        assertThrows(BusinessException.class, () -> exportService.exportVat401Csv(new Vat401Data(
                "22099131", "測試商行", 115, 7, 0L, 0L, 0L, 0L, 0L, 0L)));
        assertThrows(BusinessException.class, () -> exportService.exportVat401Csv(new Vat401Data(
                "22099131", "測試商行", 115, 2, -1L, 0L, 0L, 0L, 0L, 0L)));
        assertThrows(BusinessException.class, () -> exportService.exportVat401Csv(null));
        // N1：直接建構資料物件亦驗檢查碼（匯出共同路徑，不繞過組裝層）
        BusinessException guiEx = assertThrows(BusinessException.class,
                () -> exportService.exportVat401Csv(new Vat401Data(
                        "12345678", "測試商行", 115, 2, 0L, 0L, 0L, 0L, 0L, 0L)));
        assertTrue(guiEx.getMessage().contains("營業人統一編號未通過檢查碼"), guiEx.getMessage());
        assertTrue(guiEx.getMessage().contains("12345678"), guiEx.getMessage());
    }

    @Test
    @DisplayName("P1-05: 扣繳憑單媒體申報資料檔 CSV（欄位、淨額、合計列、定位文字）")
    void exportWithholdingCsv() {
        List<WithholdingRow> rows = List.of(
                new WithholdingRow("22099131", "測試商行", "王小明", "A123456789", "RENT",
                        LocalDate.of(2026, 3, 1), MoneyUtil.toMinor("30000"), MoneyUtil.toMinor("3000")),
                new WithholdingRow("22099131", "測試商行", "陳大華", "B223456789", "PROFESSIONAL",
                        LocalDate.of(2026, 3, 15), MoneyUtil.toMinor("50000"), MoneyUtil.toMinor("5000")));
        String csv = exportService.exportWithholdingCsv(rows);

        String[] lines = csv.split("\n");
        assertEquals(5, lines.length); // 定位列＋標頭列＋2 資料列＋合計列
        assertTrue(lines[0].contains("供外部官方申報系統使用的資料檔"));
        assertTrue(lines[0].contains("非申報本身"));
        assertTrue(lines[1].contains("扣繳單位統一編號"));
        assertTrue(lines[1].contains("所得類別"));
        assertTrue(lines[1].contains("扣繳稅額"));
        assertTrue(lines[2].contains("王小明"));
        assertTrue(lines[2].contains("30000"));
        assertTrue(lines[2].contains("3000"));
        assertTrue(lines[2].contains("27000")); // 給付淨額 30,000 − 3,000
        assertTrue(lines[3].contains("陳大華"));
        // 合計：給付總額 80,000、扣繳稅額 8,000、淨額 72,000
        assertTrue(lines[4].contains("合計"));
        assertTrue(lines[4].contains("80000"));
        assertTrue(lines[4].contains("8000"));
        assertTrue(lines[4].contains("72000"));
        assertFalse(csv.contains("直接申報"));
    }

    @Test
    @DisplayName("P1-05: 扣繳憑單固定格式文字檔（欄位位置、給付日期、金額靠右）")
    void exportWithholdingFixedWidth() {
        List<WithholdingRow> rows = List.of(
                new WithholdingRow("22099131", "測試商行", "王小明", "A123456789", "RENT",
                        LocalDate.of(2026, 3, 1), MoneyUtil.toMinor("30000"), MoneyUtil.toMinor("3000")));
        String text = exportService.exportWithholdingFixedWidth(rows);

        String[] lines = text.split("\n");
        // L3：末列新增 # 合計說明列（總額核對），2 列 → 3 列
        assertEquals(3, lines.length);
        assertTrue(lines[0].startsWith("#"));
        assertTrue(lines[0].contains("非申報本身"));
        assertTrue(lines[2].startsWith("# 合計"));
        assertTrue(lines[2].contains("筆數=1"));
        assertTrue(lines[2].contains("給付總額=30000"));
        assertTrue(lines[2].contains("扣繳稅額=3000"));
        assertTrue(lines[2].contains("給付淨額=27000"));
        assertTrue(lines[2].contains("INTERNAL_ESTIMATE_ONLY"));
        String row = lines[1];
        assertEquals(102, row.length());
        assertEquals("22099131", row.substring(0, 8));
        assertTrue(row.substring(8, 28).startsWith("王小明"));
        assertTrue(row.substring(28, 38).startsWith("A123456789"));
        assertTrue(row.substring(38, 58).startsWith("RENT"));
        assertEquals("20260301", row.substring(58, 66));
        assertEquals("30000", row.substring(66, 78).strip());
        assertEquals("3000", row.substring(78, 90).strip());
        assertEquals("27000", row.substring(90, 102).strip());
    }

    @Test
    @DisplayName("P1-05: 扣繳憑單輸入驗證（空列、扣繳稅額大於給付總額拒絕）")
    void exportWithholdingValidation() {
        assertThrows(BusinessException.class, () -> exportService.exportWithholdingCsv(List.of()));
        assertThrows(BusinessException.class, () -> exportService.exportWithholdingCsv(null));
        assertThrows(BusinessException.class, () -> exportService.exportWithholdingCsv(List.of(
                new WithholdingRow("22099131", "測試商行", "王小明", "A123456789", "RENT",
                        LocalDate.of(2026, 3, 1), MoneyUtil.toMinor("3000"), MoneyUtil.toMinor("3001")))));
        assertThrows(BusinessException.class, () -> exportService.exportWithholdingFixedWidth(List.of()));
        // N1：扣繳單位統編檢查碼不通過逐筆拒絕；所得人 8 碼統編同理
        BusinessException guiEx = assertThrows(BusinessException.class,
                () -> exportService.exportWithholdingCsv(List.of(
                        new WithholdingRow("12345678", "測試商行", "王小明", "A123456789", "RENT",
                                LocalDate.of(2026, 3, 1), MoneyUtil.toMinor("30000"), MoneyUtil.toMinor("3000")))));
        assertTrue(guiEx.getMessage().contains("第 1 筆"), guiEx.getMessage());
        assertTrue(guiEx.getMessage().contains("扣繳單位統一編號未通過檢查碼"), guiEx.getMessage());
        guiEx = assertThrows(BusinessException.class,
                () -> exportService.exportWithholdingCsv(List.of(
                        new WithholdingRow("22099131", "測試商行", "某公司", "12345678", "RENT",
                                LocalDate.of(2026, 3, 1), MoneyUtil.toMinor("30000"), MoneyUtil.toMinor("3000")))));
        assertTrue(guiEx.getMessage().contains("所得人統一編號未通過檢查碼"), guiEx.getMessage());
    }

    @Test
    @DisplayName("P1-05: 匯出檔寫入檔案（UTF-8 含 BOM，可由 Excel 開啟中文）")
    void exportToFile(@TempDir Path tempDir) throws Exception {
        Path target = tempDir.resolve("vat401-11502.csv");
        exportService.exportVat401CsvToFile(new Vat401Data(
                "22099131", "測試商行", 115, 2,
                MoneyUtil.toMinor("1000000"), MoneyUtil.toMinor("50000"),
                MoneyUtil.toMinor("30000"), MoneyUtil.toMinor("5000"),
                MoneyUtil.toMinor("15000"), 0L), target);
        assertTrue(Files.exists(target));
        byte[] bytes = Files.readAllBytes(target);
        assertEquals((byte) 0xEF, bytes[0]);
        assertEquals((byte) 0xBB, bytes[1]);
        assertEquals((byte) 0xBF, bytes[2]);
        String content = Files.readString(target, StandardCharsets.UTF_8);
        assertTrue(content.contains("22099131"));
        assertTrue(content.contains("非申報本身"));
    }

    @Test
    @DisplayName("P1-05: 營所稅結算申報資料檔 CSV（欄位、金額、稅率、檔頭定位文字）")
    void exportCitCsv() {
        String csv = exportService.exportCitCsv(new CitExportData(
                "22099131", "測試公司", 2026,
                MoneyUtil.toMinor("300000"), 0L, 0L, 0L,
                MoneyUtil.toMinor("300000"), new java.math.BigDecimal("0.20"),
                MoneyUtil.toMinor("60000")));
        assertTrue(csv.contains("非申報本身"), "檔頭須載明定位文字");
        assertTrue(csv.contains("22099131"));
        assertTrue(csv.contains("測試公司"));
        assertTrue(csv.contains("2026"));
        assertTrue(csv.contains("300000"), "帳面淨利與課稅所得額 300,000 元");
        assertTrue(csv.contains("20%"), "適用稅率 20%");
        assertTrue(csv.contains("60000"), "應納稅額 60,000 元");
    }

    @Test
    @DisplayName("P1-05: 營所稅申報資料檔含虧損扣抵與免稅所得，寫檔含 BOM")
    void exportCitCsvWithLossAndExempt(@TempDir Path tempDir) throws Exception {
        Path target = tempDir.resolve("cit-2026.csv");
        exportService.exportCitCsvToFile(new CitExportData(
                "22099131", "測試公司", 2026,
                MoneyUtil.toMinor("500000"), MoneyUtil.toMinor("20000"),
                MoneyUtil.toMinor("50000"), MoneyUtil.toMinor("100000"),
                MoneyUtil.toMinor("370000"), new java.math.BigDecimal("0.20"),
                MoneyUtil.toMinor("74000")), target);
        String content = Files.readString(target, StandardCharsets.UTF_8);
        assertTrue(content.contains("500000"));
        assertTrue(content.contains("20000"));
        assertTrue(content.contains("50000"));
        assertTrue(content.contains("100000"));
        assertTrue(content.contains("370000"));
        assertTrue(content.contains("74000"));
        byte[] bytes = Files.readAllBytes(target);
        assertEquals((byte) 0xEF, bytes[0]);
        assertEquals((byte) 0xBB, bytes[1]);
        assertEquals((byte) 0xBF, bytes[2]);
    }

    @Test
    @DisplayName("P1-05: 營所稅申報資料輸入驗證（統編格式、年度、負金額、稅率、應納大於課稅所得拒絕）")
    void exportCitValidation() {
        CitExportData base = new CitExportData(
                "22099131", "測試公司", 2026,
                MoneyUtil.toMinor("300000"), 0L, 0L, 0L,
                MoneyUtil.toMinor("300000"), new java.math.BigDecimal("0.20"),
                MoneyUtil.toMinor("60000"));
        assertThrows(BusinessException.class, () -> exportService.exportCitCsv(null));
        assertThrows(BusinessException.class, () -> exportService.exportCitCsv(new CitExportData(
                "123", base.companyName(), base.taxYear(),
                base.bookNetIncomeMinor(), 0L, 0L, 0L,
                base.taxableIncomeMinor(), base.taxRate(), base.taxPayableMinor())));
        assertThrows(BusinessException.class, () -> exportService.exportCitCsv(new CitExportData(
                base.gui(), base.companyName(), 1900,
                base.bookNetIncomeMinor(), 0L, 0L, 0L,
                base.taxableIncomeMinor(), base.taxRate(), base.taxPayableMinor())));
        assertThrows(BusinessException.class, () -> exportService.exportCitCsv(new CitExportData(
                base.gui(), base.companyName(), base.taxYear(),
                -1L, 0L, 0L, 0L,
                base.taxableIncomeMinor(), base.taxRate(), base.taxPayableMinor())));
        assertThrows(BusinessException.class, () -> exportService.exportCitCsv(new CitExportData(
                base.gui(), base.companyName(), base.taxYear(),
                base.bookNetIncomeMinor(), 0L, 0L, 0L,
                base.taxableIncomeMinor(), java.math.BigDecimal.ZERO, base.taxPayableMinor())));
        assertThrows(BusinessException.class, () -> exportService.exportCitCsv(new CitExportData(
                base.gui(), base.companyName(), base.taxYear(),
                base.bookNetIncomeMinor(), 0L, 0L, 0L,
                base.taxableIncomeMinor(), base.taxRate(), base.taxableIncomeMinor() + 1)));
    }

    @Test
    @DisplayName("L3: 扣繳多筆逐筆驗證（任一筆不合法整批拒絕並指出第幾筆；CSV 與固定格式皆然）")
    void withholdingMultiRowValidationRowIndex() {
        WithholdingRow ok = new WithholdingRow("22099131", "測試商行", "王小明", "A123456789", "RENT",
                LocalDate.of(2026, 3, 1), MoneyUtil.toMinor("30000"), MoneyUtil.toMinor("3000"));
        WithholdingRow badAmount = new WithholdingRow("22099131", "測試商行", "陳大華", "B223456789", "RENT",
                LocalDate.of(2026, 3, 2), MoneyUtil.toMinor("3000"), MoneyUtil.toMinor("3001"));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> exportService.exportWithholdingCsv(List.of(ok, badAmount, ok)));
        assertTrue(ex.getMessage().contains("第 2 筆"), ex.getMessage());
        ex = assertThrows(BusinessException.class,
                () -> exportService.exportWithholdingFixedWidth(List.of(ok, ok, badAmount)));
        assertTrue(ex.getMessage().contains("第 3 筆"), ex.getMessage());
        // 必填欄位空白指出該筆
        WithholdingRow blankName = new WithholdingRow("22099131", "測試商行", " ", "C323456789", "RENT",
                LocalDate.of(2026, 3, 3), MoneyUtil.toMinor("10000"), MoneyUtil.toMinor("1000"));
        ex = assertThrows(BusinessException.class,
                () -> exportService.validateWithholdingRows(List.of(ok, blankName)));
        assertTrue(ex.getMessage().contains("第 2 筆"), ex.getMessage());
        assertTrue(ex.getMessage().contains("所得人姓名"), ex.getMessage());
    }

    @Test
    @DisplayName("M2: 扣繳所得類別白名單——未知類別逐筆拒絕指出筆號（CSV／固定格式／合計共同路徑），正規化大小寫與空白")
    void withholdingCategoryWhitelist() {
        WithholdingRow ok = new WithholdingRow("22099131", "測試商行", "王小明", "A123456789", "RENT",
                LocalDate.of(2026, 3, 1), MoneyUtil.toMinor("30000"), MoneyUtil.toMinor("3000"));
        // 白名單全類別皆可匯出
        for (String cat : TaxExportService.WITHHOLDING_INCOME_CATEGORIES) {
            WithholdingRow row = new WithholdingRow("22099131", "測試商行", "王小明", "A123456789", cat,
                    LocalDate.of(2026, 3, 1), MoneyUtil.toMinor("30000"), MoneyUtil.toMinor("3000"));
            assertTrue(exportService.exportWithholdingCsv(List.of(row)).contains(cat), cat);
        }
        assertEquals(List.of("SALARY", "RENT", "PROFESSIONAL", "ROYALTY",
                        "COMMISSION", "INTEREST", "COMPETITION_PRIZE",
                        "RETIREMENT_SEVERANCE", "DIVIDEND"),
                TaxExportService.WITHHOLDING_INCOME_CATEGORIES);
        // 未知類別：第 2 筆拒絕，訊息指出筆號、類別與白名單（系統設計、非法規列舉）
        WithholdingRow unknown = new WithholdingRow("22099131", "測試商行", "陳大華", "B223456789", "LOTTERY",
                LocalDate.of(2026, 3, 2), MoneyUtil.toMinor("30000"), MoneyUtil.toMinor("3000"));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> exportService.exportWithholdingCsv(List.of(ok, unknown)));
        assertTrue(ex.getMessage().contains("第 2 筆"), ex.getMessage());
        assertTrue(ex.getMessage().contains("LOTTERY"), ex.getMessage());
        assertTrue(ex.getMessage().contains("白名單"), ex.getMessage());
        assertTrue(ex.getMessage().contains("非法規列舉"), ex.getMessage());
        // 固定格式與合計走同一共同驗證路徑，同樣拒絕
        ex = assertThrows(BusinessException.class,
                () -> exportService.exportWithholdingFixedWidth(List.of(unknown)));
        assertTrue(ex.getMessage().contains("第 1 筆"), ex.getMessage());
        assertThrows(BusinessException.class,
                () -> exportService.summarizeWithholding(List.of(ok, unknown)));
        // 退職類別經核准納入白名單（與 L4 種子類別一致）：CSV 與固定格式皆成功
        WithholdingRow retirement = new WithholdingRow("22099131", "測試商行", "陳大華", "B223456789",
                "RETIREMENT_SEVERANCE", LocalDate.of(2026, 3, 2),
                MoneyUtil.toMinor("30000"), MoneyUtil.toMinor("1800"));
        assertTrue(exportService.exportWithholdingCsv(List.of(retirement))
                .contains("\"RETIREMENT_SEVERANCE\""));
        String retirementFixed = exportService.exportWithholdingFixedWidth(List.of(retirement));
        assertEquals("RETIREMENT_SEVERANCE",
                retirementFixed.split("\n")[1].substring(38, 58));
        // 正規化：前後空白＋小寫 → 大寫輸出（CSV 與固定格式皆然）
        WithholdingRow messy = new WithholdingRow("22099131", "測試商行", "王小明", "A123456789", " rent ",
                LocalDate.of(2026, 3, 1), MoneyUtil.toMinor("30000"), MoneyUtil.toMinor("3000"));
        assertTrue(exportService.exportWithholdingCsv(List.of(messy)).contains("\"RENT\""));
        String fixed = exportService.exportWithholdingFixedWidth(List.of(messy));
        assertTrue(fixed.split("\n")[1].substring(38, 58).startsWith("RENT"), fixed);
        assertEquals("RENT", TaxExportService.normalizeIncomeCategory(" rent "));
        assertEquals("", TaxExportService.normalizeIncomeCategory(null));
    }

    @Test
    @DisplayName("L3: 扣繳多筆合計核對（summarize 與 CSV 合計列筆數；合計溢位整批拒絕）")
    void withholdingTotalsSummary() {
        List<WithholdingRow> rows = List.of(
                new WithholdingRow("22099131", "測試商行", "王小明", "A123456789", "RENT",
                        LocalDate.of(2026, 3, 1), MoneyUtil.toMinor("30000"), MoneyUtil.toMinor("3000")),
                new WithholdingRow("22099131", "測試商行", "陳大華", "B223456789", "PROFESSIONAL",
                        LocalDate.of(2026, 3, 15), MoneyUtil.toMinor("50000"), MoneyUtil.toMinor("5000")),
                new WithholdingRow("22099131", "測試商行", "林小美", "C323456789", "SALARY",
                        LocalDate.of(2026, 3, 31), MoneyUtil.toMinor("40000"), MoneyUtil.toMinor("2000")));
        var totals = exportService.summarizeWithholding(rows);
        assertEquals(3, totals.rowCount());
        assertEquals(MoneyUtil.toMinor("120000"), totals.grossMinor());
        assertEquals(MoneyUtil.toMinor("10000"), totals.withheldMinor());
        assertEquals(MoneyUtil.toMinor("110000"), totals.netMinor());
        String csv = exportService.exportWithholdingCsv(rows);
        assertTrue(csv.contains("合計（3 筆）"));
        assertTrue(csv.contains("INTERNAL_ESTIMATE_ONLY"));
        // 合計溢位拒絕（不靜默溢位給錯誤合計）
        WithholdingRow huge = new WithholdingRow("22099131", "測試商行", "王小明", "A123456789", "RENT",
                LocalDate.of(2026, 3, 1), Long.MAX_VALUE, 0L);
        assertThrows(BusinessException.class,
                () -> exportService.summarizeWithholding(List.of(huge, huge)));
    }

    @Test
    @DisplayName("L3: 扣繳固定格式多筆合計列與欄寬超限逐筆拒絕（不靜默截斷）")
    void withholdingFixedWidthMultiRowAndWidth() {
        List<WithholdingRow> rows = List.of(
                new WithholdingRow("22099131", "測試商行", "王小明", "A123456789", "RENT",
                        LocalDate.of(2026, 3, 1), MoneyUtil.toMinor("30000"), MoneyUtil.toMinor("3000")),
                new WithholdingRow("22099131", "測試商行", "陳大華", "B223456789", "PROFESSIONAL",
                        LocalDate.of(2026, 3, 15), MoneyUtil.toMinor("50000"), MoneyUtil.toMinor("5000")));
        String text = exportService.exportWithholdingFixedWidth(rows);
        String[] lines = text.split("\n");
        assertEquals(4, lines.length); // 定位列＋2 資料列＋合計列
        assertEquals(102, lines[1].length());
        assertEquals(102, lines[2].length());
        assertTrue(lines[3].contains("筆數=2"));
        assertTrue(lines[3].contains("給付總額=80000"));
        assertTrue(lines[3].contains("扣繳稅額=8000"));
        assertTrue(lines[3].contains("給付淨額=72000"));
        // 姓名逾 20 字元：第 2 筆拒絕（CSV 無欄寬限制仍可匯出）
        WithholdingRow longName = new WithholdingRow("22099131", "測試商行",
                "一二三四五六七八九十一二三四五六七八九十一", "B223456789", "RENT",
                LocalDate.of(2026, 3, 15), MoneyUtil.toMinor("50000"), MoneyUtil.toMinor("5000"));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> exportService.exportWithholdingFixedWidth(List.of(rows.get(0), longName)));
        assertTrue(ex.getMessage().contains("第 2 筆"), ex.getMessage());
        assertTrue(exportService.exportWithholdingCsv(List.of(rows.get(0), longName)).contains("合計（2 筆）"));
    }
}
