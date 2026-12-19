package com.ledger;

import com.ledger.exception.BusinessException;
import com.ledger.service.TaxExportService;
import com.ledger.service.TaxExportService.WithholdingRow;
import com.ledger.service.WithholdingOfficialExportService;
import com.ledger.service.WithholdingOfficialExportService.ExportResult;
import com.ledger.service.WithholdingOfficialExportService.SupplementalInput;
import com.ledger.util.MoneyUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * T 批：扣繳官方分隔符號格式匯出測試（115 年 12 月修正版要點：
 * 一般所得資料 32 欄＋申報書資料 26 欄＋申報單位基本資料 18 欄）。
 */
public class WithholdingOfficialExportTest {

    private final WithholdingOfficialExportService exporter =
            new WithholdingOfficialExportService();

    private WithholdingRow salaryRow() {
        return new WithholdingRow("22099131", "測試商行", "王小明", "A123456789",
                "SALARY", LocalDate.of(2026, 1, 31),
                MoneyUtil.toMinor("600000"), MoneyUtil.toMinor("30000"));
    }

    private WithholdingRow rentRow() {
        return new WithholdingRow("22099131", "測試商行", "李房東", "B123456789",
                "RENT", LocalDate.of(2026, 2, 1),
                MoneyUtil.toMinor("30000"), MoneyUtil.toMinor("3000"));
    }

    private Map<String, String> baseValues() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("稽徵機關代號", "A01");
        m.put("起始流水號", "00000001");
        m.put("檔案製作日期", "1150201");
        m.put("憑單填發方式", "2");
        m.put("代號.SALARY", "50");
        m.put("代號.RENT", "51");
        m.put("列1.證號別", "0");
        m.put("列1.地址", "臺北市信義區市府路1號");
        m.put("列1.所屬期間", "1150111501");
        m.put("列1.錯誤註記", "");
        m.put("列1.提撥金額", "6000");
        m.put("列2.證號別", "0");
        m.put("列2.地址", "臺北市大安區和平東路2號");
        m.put("列2.所屬期間", "1150211502");
        m.put("列2.錯誤註記", "");
        m.put("列2.共用代號", "A12345678901");
        m.put("申報書.稅籍編號", "123456789");
        m.put("申報書.房屋稅籍編號", "A12345678901");
        m.put("申報書.來源標籤", "C");
        m.put("單位.地址", "臺北市信義區松仁路3號");
        m.put("單位.扣繳義務人名稱", "王大明");
        m.put("單位.聯絡人姓名", "陳小華");
        m.put("單位.聯絡電話", "02-23456789");
        m.put("單位.電子郵件", "");
        m.put("單位.稅籍編號", "123456789");
        m.put("單位.總分支註記", "");
        m.put("單位.申報次數", "1");
        m.put("單位.重複申報原因", "");
        m.put("單位.上市櫃註記", "N");
        m.put("單位.金融機構註記", "");
        m.put("單位.負責人姓名", "王大明");
        m.put("單位.委任", "N");
        return m;
    }

    private SupplementalInput supp(Map<String, String> values) {
        return new SupplementalInput(values);
    }

    private List<String[]> records(String content) {
        assertTrue(content.endsWith("\r\n"), "記錄須以 CRLF 結尾");
        String[] lines = content.split("\r\n", -1);
        assertEquals("", lines[lines.length - 1]);
        List<String[]> out = new ArrayList<>();
        for (int i = 0; i < lines.length - 1; i++) {
            assertFalse(lines[i].contains("\n"));
            out.add(lines[i].split("\\|", -1));
        }
        return out;
    }

    @Test
    @DisplayName("T: 一般所得32欄/申報書26欄/單位18欄、分隔符、固定空值、推導與分組勾稽")
    void basicResidentExport() {
        ExportResult r = exporter.exportOfficial(
                List.of(salaryRow(), rentRow()), supp(baseValues()));
        assertEquals("22099131.115.U8", r.fileName());
        assertEquals(2, r.rowCount());
        assertEquals(2, r.declarationGroupCount());
        assertEquals(630000, r.grossYuan());
        assertEquals(33000, r.withheldYuan());
        assertEquals(597000, r.netYuan());
        List<String[]> rec = records(r.content());
        assertEquals(5, rec.size());
        String[] salary = rec.get(0);
        assertEquals(32, salary.length);
        assertEquals("A01", salary[0]);
        assertEquals("00000001", salary[1]);
        assertEquals("22099131", salary[2]);
        assertEquals("", salary[3]);          // 所得註記空值
        assertEquals("50", salary[4]);
        assertEquals("A123456789", salary[5]);
        assertEquals("0", salary[6]);
        assertEquals("600000", salary[7]);
        assertEquals("30000", salary[8]);
        assertEquals("570000", salary[9]);
        assertEquals("", salary[10]);
        assertEquals("", salary[11]);         // 固定空值
        assertEquals("", salary[12]);
        assertEquals("", salary[13]);         // 軟體註記空值
        assertEquals("", salary[14]);
        assertEquals("115", salary[15]);
        assertEquals("王小明", salary[16]);
        assertEquals("臺北市信義區市府路1號", salary[17]);
        assertEquals("1150111501", salary[18]);
        assertEquals("6000", salary[19]);     // 提撥不計入薪資課稅
        assertEquals("", salary[20]);
        assertEquals("", salary[24]);         // 扣抵稅額註記
        assertEquals("2", salary[25]);        // 憑單填發方式
        assertEquals("", salary[26]);         // 183天不適用
        assertEquals("", salary[27]);
        assertEquals("", salary[28]);
        assertEquals("", salary[29]);         // 固定空值
        assertEquals("0201", salary[30]);     // 檔案製作日期月日
        assertEquals("", salary[31]);         // TIN 不適用
        String[] rent = rec.get(1);
        assertEquals("00000002", rent[1]);
        assertEquals("51", rent[4]);
        assertEquals("A12345678901", rent[10]); // 租賃房屋稅籍編號
        assertEquals("", rent[19]);             // 非薪資提撥固定空值
        String[] declSalary = rec.get(2);
        assertEquals(26, declSalary.length);
        assertEquals("ZZ000010", declSalary[1]);
        assertEquals("9", declSalary[3]);
        assertEquals("1", declSalary[4]);     // 國內
        assertEquals("1", declSalary[5]);     // 個人
        assertEquals("3", declSalary[6]);     // 薪資類別
        assertEquals("", declSalary[7]);      // 類別區分固定空值
        assertEquals("1", declSalary[8]);
        assertEquals("600000", declSalary[9]);
        assertEquals("30000", declSalary[10]);
        assertEquals("115", declSalary[15]);
        assertEquals("1150201", declSalary[16]);
        assertEquals("00000001", declSalary[17]);
        assertEquals("00000001", declSalary[18]);
        assertEquals("", declSalary[19]);     // 稅額扣抵比率
        assertEquals("6000", declSalary[22]); // 提撥合計
        assertEquals("", declSalary[24]);     // 空白
        assertEquals("C", declSalary[25]);
        String[] declRent = rec.get(3);
        assertEquals("5", declRent[6]);
        assertEquals("1", declRent[7]);       // 租賃區分
        assertEquals("30000", declRent[9]);
        assertEquals("0", declRent[22]);
        String[] unit = rec.get(4);
        assertEquals(18, unit.length);
        assertEquals("", unit[1]);            // 流水號固定空值
        assertEquals("1", unit[3]);           // 資料區分固定1
        assertEquals("測試商行", unit[4]);
        assertEquals("N", unit[16]);          // 無委任/無檔案識別碼
    }

    @Test
    @DisplayName("T: 白名單9類代號對照寫死（附件4），DIVIDEND/COMMISSION無支援代號")
    void categoryVariantTable() {
        var table = WithholdingOfficialExportService.CATEGORY_VARIANTS;
        assertEquals(9, table.size());
        assertEquals(Set.of("50", "50C"), table.get("SALARY").keySet());
        assertEquals(Set.of("51", "51I", "51J", "51K", "51L"), table.get("RENT").keySet());
        assertEquals(Set.of("9A"), table.get("PROFESSIONAL").keySet());
        assertEquals(Set.of("53", "9B"), table.get("ROYALTY").keySet());
        assertTrue(table.get("COMMISSION").isEmpty());
        assertEquals(Set.of("52H", "5A", "5B", "5C", "60", "61"),
                table.get("INTEREST").keySet());
        assertEquals(Set.of("91", "91D"), table.get("COMPETITION_PRIZE").keySet());
        assertEquals(Set.of("93"), table.get("RETIREMENT_SEVERANCE").keySet());
        assertTrue(table.get("DIVIDEND").isEmpty());
        // 格式/註記拆分與申報書類別
        assertEquals("C", table.get("SALARY").get("50C").note());
        assertEquals("D", table.get("INTEREST").get("5C").note());
        assertEquals("5C", table.get("INTEREST").get("5C").format());
        assertEquals("2", table.get("ROYALTY").get("9B").declarationCategory());
        assertEquals("5", table.get("ROYALTY").get("53").declarationCategory());
        assertEquals(32, WithholdingOfficialExportService.INCOME_FIELD_DEFS.size());
        assertEquals(26, WithholdingOfficialExportService.DECLARATION_FIELD_DEFS.size());
        assertEquals(18, WithholdingOfficialExportService.UNIT_FIELD_DEFS.size());
    }

    private WithholdingRow rowOf(String category) {
        return new WithholdingRow("22099131", "測試商行", "王小明", "A123456789",
                category, LocalDate.of(2026, 1, 31),
                MoneyUtil.toMinor("10000"), MoneyUtil.toMinor("1000"));
    }

    private Map<String, String> singleValues(String category, String code) {
        Map<String, String> m = baseValues();
        m.remove("代號.SALARY");
        m.remove("代號.RENT");
        m.remove("列2.證號別");
        m.remove("列2.地址");
        m.remove("列2.所屬期間");
        m.remove("列2.錯誤註記");
        m.remove("列2.共用代號");
        if (code != null) {
            m.put("代號." + category, code);
        }
        return m;
    }

    @Test
    @DisplayName("T: DIVIDEND與COMMISSION明示拒絕並指出原因")
    void dividendAndCommissionRejected() {
        var e1 = assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(rowOf("DIVIDEND")), supp(singleValues("DIVIDEND", "54C"))));
        assertTrue(e1.getMessage().contains("股利憑單"));
        assertTrue(e1.getMessage().contains("自訂"));
        var e2 = assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(rowOf("COMMISSION")), supp(singleValues("COMMISSION", "92"))));
        assertTrue(e2.getMessage().contains("無佣金對應格式代號"));
        assertTrue(e2.getMessage().contains("不得推定"));
    }

    @Test
    @DisplayName("T: 一類對多碼未明示整批拒絕；專用紀錄代號明示拒絕")
    void variantMustBeExplicit() {
        Map<String, String> m = baseValues();
        m.remove("代號.RENT");
        var e = assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(salaryRow(), rentRow()), supp(m)));
        assertTrue(e.getMessage().contains("代號.RENT"));
        Map<String, String> m2 = singleValues("SALARY", "50E");
        var e2 = assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(rowOf("SALARY")), supp(m2)));
        assertTrue(e2.getMessage().contains("員工分紅"));
        Map<String, String> m3 = singleValues("RENT", "51Q");
        m3.remove("列1.提撥金額");
        var e3 = assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(rowOf("RENT")), supp(m3)));
        assertTrue(e3.getMessage().contains("住宅法"));
        Map<String, String> m4 = singleValues("INTEREST", "52");
        m4.remove("列1.提撥金額");
        assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(rowOf("INTEREST")), supp(m4)));
    }

    @Test
    @DisplayName("T: 執行業務業別/稿費費用別/利息分離課稅註記/土地租賃共用欄")
    void sharedCodeVariants() {
        Map<String, String> prof = singleValues("PROFESSIONAL", "9A");
        prof.remove("列1.提撥金額");
        prof.put("列1.共用代號", "10");
        var r1 = exporter.exportOfficial(List.of(rowOf("PROFESSIONAL")), supp(prof));
        assertEquals("9A", records(r1.content()).get(0)[4]);
        assertEquals("10", records(r1.content()).get(0)[10]);
        assertEquals("2", records(r1.content()).get(1)[6]);
        assertEquals("1", records(r1.content()).get(1)[7]);

        Map<String, String> royalty = singleValues("ROYALTY", "9B");
        royalty.remove("列1.提撥金額");
        royalty.put("列1.共用代號", "98");
        var r2 = exporter.exportOfficial(List.of(rowOf("ROYALTY")), supp(royalty));
        assertEquals("98", records(r2.content()).get(0)[10]);
        royalty.put("列1.共用代號", "97");
        assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(rowOf("ROYALTY")), supp(royalty)));

        Map<String, String> interest = singleValues("INTEREST", "5C");
        interest.remove("列1.提撥金額");
        var r3 = exporter.exportOfficial(List.of(rowOf("INTEREST")), supp(interest));
        assertEquals("D", records(r3.content()).get(0)[3]);
        assertEquals("5C", records(r3.content()).get(0)[4]);
        assertEquals("4", records(r3.content()).get(1)[6]);

        Map<String, String> land = singleValues("RENT", "51L");
        land.remove("列1.提撥金額");
        land.put("列1.土地地段", "信義段一小段");
        land.put("列1.土地地號", "0001-0002");
        var r4 = exporter.exportOfficial(List.of(rowOf("RENT")), supp(land));
        assertEquals("L", records(r4.content()).get(0)[3]);
        assertEquals("信義段一小段", records(r4.content()).get(0)[20]);
        assertEquals("0001-0002", records(r4.content()).get(0)[21]);
    }

    @Test
    @DisplayName("T: 非居住者分檔（183/居住地/協定/TIN/給付月日/檔名/流水號）")
    void nonresidentExport() {
        WithholdingRow row = new WithholdingRow("22099131", "測試商行", "John Smith",
                "19750101JS", "ROYALTY", LocalDate.of(2026, 3, 5),
                MoneyUtil.toMinor("100000"), MoneyUtil.toMinor("20000"));
        Map<String, String> m = singleValues("ROYALTY", "53");
        m.remove("列1.提撥金額");
        m.put("起始流水號", "00A00001");
        m.put("列1.證號別", "7");
        m.put("列1.滿183天", "N");
        m.put("列1.居住地代碼", "US");
        m.put("列1.協定代碼", "");
        m.put("列1.地址", "1 Main Street");
        ExportResult r = exporter.exportOfficial(List.of(row), supp(mWithTin(m)));
        assertEquals("22099131.1150305.U8", r.fileName());
        String[] f = records(r.content()).get(0);
        assertEquals("00A00001", f[1]);
        assertEquals("N", f[26]);
        assertEquals("US", f[27]);
        assertEquals("", f[28]);
        assertEquals("0305", f[30]);
        assertEquals("NOTIN", f[31]);
        String[] decl = records(r.content()).get(1);
        assertEquals("ZZ000011", decl[1]); // 國外第8位=1
        assertEquals("2", decl[4]);
    }

    private Map<String, String> mWithTin(Map<String, String> m) {
        m.put("列1.TIN", "NOTIN");
        return m;
    }

    @Test
    @DisplayName("T: 居住者與非居住者混列拒絕；條件欄不適用填寫拒絕；個資不回顯")
    void mixedAndConditionalRejected() {
        Map<String, String> m = baseValues();
        m.put("列2.證號別", "7");
        m.put("列2.滿183天", "N");
        m.put("列2.居住地代碼", "US");
        m.put("列2.協定代碼", "");
        m.put("列2.TIN", "SECRET-TIN-123");
        WithholdingRow nonresidentRent = new WithholdingRow("22099131", "測試商行",
                "Jane Doe", "19800101AB", "RENT", LocalDate.of(2026, 2, 1),
                MoneyUtil.toMinor("30000"), MoneyUtil.toMinor("3000"));
        var e = assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(salaryRow(), nonresidentRent), supp(m)));
        assertTrue(e.getMessage().contains("分檔"));
        assertFalse(e.getMessage().contains("SECRET-TIN-123"));

        Map<String, String> m2 = baseValues();
        m2.put("列1.TIN", "SECRET-TIN-123");
        var e2 = assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(salaryRow(), rentRow()), supp(m2)));
        assertFalse(e2.getMessage().contains("SECRET-TIN-123"));

        Map<String, String> m3 = baseValues();
        m3.put("列1.地址", "臺北市" + "路".repeat(120));
        var e3 = assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(salaryRow(), rentRow()), supp(m3)));
        assertTrue(e3.getMessage().contains("拒絕截斷"));
        assertFalse(e3.getMessage().contains("路路路"));
    }

    @Test
    @DisplayName("T: 申報書預期合計勾稽不一致整批拒絕並指出差額")
    void expectedTotalsReconciliation() {
        Map<String, String> m = baseValues();
        m.put("申報書.預期件數", "2");
        m.put("申報書.預期給付總額", "630000");
        m.put("申報書.預期扣繳稅額", "33000");
        assertDoesNotThrow(() -> exporter.exportOfficial(
                List.of(salaryRow(), rentRow()), supp(m)));
        m.put("申報書.預期給付總額", "629000");
        var e = assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(salaryRow(), rentRow()), supp(m)));
        assertTrue(e.getMessage().contains("差額 1000"));
    }

    @Test
    @DisplayName("T: 非整元拒絕不四捨五入；欄寬超限拒絕")
    void nonWholeYuanAndWidth() {
        WithholdingRow row = new WithholdingRow("22099131", "測試商行", "王小明",
                "A123456789", "SALARY", LocalDate.of(2026, 1, 31), 100050, 0);
        var e = assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(row), supp(singleValues("SALARY", "50"))));
        assertTrue(e.getMessage().contains("非整元"));
        assertTrue(e.getMessage().contains("不四捨五入"));
    }

    @Test
    @DisplayName("T: 委任明示拒絕；推導欄未知鍵拒絕；稅籍勾稽")
    void agentAndDerivedRejected() {
        Map<String, String> m = baseValues();
        m.put("單位.委任", "Y");
        var e = assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(salaryRow(), rentRow()), supp(m)));
        assertTrue(e.getMessage().contains("委任"));
        Map<String, String> m2 = baseValues();
        m2.put("事務所.名稱", "某會計師事務所");
        assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(salaryRow(), rentRow()), supp(m2)));
        Map<String, String> m3 = baseValues();
        m3.put("申報書.件數", "2");
        var e3 = assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(salaryRow(), rentRow()), supp(m3)));
        assertTrue(e3.getMessage().contains("推導欄不得人工填寫"));
        Map<String, String> m4 = baseValues();
        m4.put("申報書.稅籍編號", "987654321");
        assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(salaryRow(), rentRow()), supp(m4)));
    }

    @Test
    @DisplayName("T: 檔案識別碼案件流水號與檔名；未明示識別碼拒絕")
    void fileIdCase() {
        Map<String, String> m = baseValues();
        m.put("檔案識別碼", "B");
        m.put("起始流水號", "B0000001");
        ExportResult r = exporter.exportOfficial(List.of(salaryRow(), rentRow()), supp(m));
        assertEquals("22099131.B.115.U8", r.fileName());
        assertEquals("B0000001", records(r.content()).get(0)[1]);
        assertEquals("B0000002", records(r.content()).get(1)[1]);
        assertEquals("Y", records(r.content()).get(4)[16]);
        m.remove("檔案識別碼");
        assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(salaryRow(), rentRow()), supp(m)));
    }

    @Test
    @DisplayName("T: 補充文字解析（鍵=值、空值明示、重複/未知鍵指出行號不回顯個資）")
    void parseSupplementalText() {
        StringBuilder sb = new StringBuilder("# 說明\n");
        baseValues().forEach((k, v) -> sb.append(k).append('=').append(v).append('\n'));
        SupplementalInput parsed = exporter.parseSupplementalText(sb.toString());
        assertDoesNotThrow(() -> exporter.exportOfficial(
                List.of(salaryRow(), rentRow()), parsed));
        var e = assertThrows(BusinessException.class,
                () -> exporter.parseSupplementalText("稽徵機關代號=A01\n稽徵機關代號=A02"));
        assertTrue(e.getMessage().contains("第 2 行"));
        var e2 = assertThrows(BusinessException.class,
                () -> exporter.parseSupplementalText("列1.地址=秘密地址\n未知鍵=x"));
        assertTrue(e2.getMessage().contains("第 2 行"));
        assertFalse(e2.getMessage().contains("秘密地址"));
    }

    @Test
    @DisplayName("T: 寫檔 UTF-8 無 BOM；定位文字含 INTERNAL_ESTIMATE_ONLY")
    void writeFile(@TempDir Path dir) throws Exception {
        Path target = dir.resolve("22099131.115.U8");
        exporter.exportOfficialToFile(List.of(salaryRow(), rentRow()),
                supp(baseValues()), target);
        byte[] bytes = Files.readAllBytes(target);
        assertFalse(bytes.length >= 3 && bytes[0] == (byte) 0xEF
                && bytes[1] == (byte) 0xBB && bytes[2] == (byte) 0xBF);
        String content = new String(bytes, StandardCharsets.UTF_8);
        assertTrue(content.contains("王小明"));
        assertTrue(WithholdingOfficialExportService.OFFICIAL_POSITIONING
                .contains("INTERNAL_ESTIMATE_ONLY"));
        assertTrue(WithholdingOfficialExportService.OFFICIAL_POSITIONING
                .contains("115 年 12 月修正版"));
        // 自訂格式維持可用（DIVIDEND 亦可）
        String csv = new TaxExportService().exportWithholdingCsv(List.of(rowOf("DIVIDEND")));
        assertTrue(csv.contains("DIVIDEND"));
    }

    @Test
    @DisplayName("T: 逐筆必填與格式驗證（證號別/所屬期間/憑單填發/薪資提撥明示）")
    void perRowValidation() {
        Map<String, String> m = baseValues();
        m.remove("列1.證號別");
        assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(salaryRow(), rentRow()), supp(m)));
        Map<String, String> m2 = baseValues();
        m2.put("列1.所屬期間", "1151311501");
        assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(salaryRow(), rentRow()), supp(m2)));
        Map<String, String> m3 = baseValues();
        m3.remove("憑單填發方式");
        var e3 = assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(salaryRow(), rentRow()), supp(m3)));
        assertTrue(e3.getMessage().contains("憑單填發方式"));
        Map<String, String> m4 = baseValues();
        m4.remove("列1.提撥金額");
        assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(salaryRow(), rentRow()), supp(m4)));
        Map<String, String> m5 = baseValues();
        m5.put("列2.提撥金額", "100");
        assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                List.of(salaryRow(), rentRow()), supp(m5)));
    }
}
