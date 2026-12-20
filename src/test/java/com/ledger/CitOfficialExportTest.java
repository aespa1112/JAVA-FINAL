package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.CitMediaFormatEngine;
import com.ledger.service.CitOfficialExportService;
import com.ledger.service.TaxExportAssemblyService;
import com.ledger.service.VoucherService;
import com.ledger.util.MoneyUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * U 批營所稅官方媒體檔案（.001）測試：引擎型態／長度／必填／固定值
 * 檢核、001/010/030 三表組裝、與現行 10 欄 CSV 對帳、帳面虧損
 * 表達、勾稽拒絕、個資不回顯、DB 組裝整合。
 *
 * <p>格式來源：財政資訊中心 114 年度本稅檔案格式 Ver114.1
 * （115 年 2 月 3 日）；項目代號取自 114 年度申報書第 1／3 頁。</p>
 */
public class CitOfficialExportTest {

    private static final String TEST_DB_PATH = "data/test_cit_official.db";
    private final CitOfficialExportService exporter = new CitOfficialExportService();

    @BeforeEach
    void setUp() throws Exception {
        DbManager.closeCurrent();
        Files.deleteIfExists(Paths.get(TEST_DB_PATH));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));
        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    private static long yuan(long value) {
        return value * 100L;
    }

    /** 合成帳上資料：營收 5,000,000、成本 3,000,000、薪資 600,000、其他費用 400,000。 */
    private CitOfficialExportService.BookData book(long nonDeductible, long exempt, long loss) {
        Map<Integer, Long> income = new LinkedHashMap<>();
        income.put(1, yuan(5_000_000));
        income.put(5, yuan(3_000_000));
        income.put(10, yuan(600_000));
        income.put(32, yuan(400_000));
        Map<String, Long> balance = new LinkedHashMap<>();
        balance.put("1112", yuan(2_000_000));
        balance.put("3110", yuan(1_000_000));
        balance.put("3440", yuan(1_000_000));
        long taxable = Math.max(0L, yuan(1_000_000) + nonDeductible - exempt - loss);
        return new CitOfficialExportService.BookData("22099131", "測試公司", 2025,
                yuan(1_000_000), nonDeductible, exempt, loss,
                taxable, yuan(200_000), income, balance);
    }

    private Map<String, String> supplement() {
        Map<String, String> s = new LinkedHashMap<>();
        s.put("開業日期", "1000101");
        s.put("營業地址", "臺北市中正區測試路1號");
        s.put("組織種類", "2");
        s.put("負責人姓名", "王小明");
        s.put("負責人地址", "臺北市中正區測試路2號");
        s.put("負責人身分證", "A123456789");
        s.put("負責人證號註記", "0");
        s.put("營業種類", "2");
        s.put("稅籍編號", "123456789");
        s.put("行業標準代號", "451011");
        s.put("縣市別", "A");
        s.put("附件註記", "2");
        s.put("特殊年度核准日期", "0000000");
        s.put("特殊年度核准文號", "無");
        s.put("電子郵件", "test@example.com");
        s.put("英文名稱", "TEST CO LTD");
        s.put("記帳情形", "0");
        s.put("記帳人姓名", "陳小華");
        s.put("記帳人身分證", "B123456789");
        s.put("記帳人證號註記", "0");
        s.put("記帳人住址", "臺北市大安區測試路3號");
        s.put("記帳起日", "1140101");
        s.put("記帳迄日", "1141231");
        s.put("簽證別", "9");
        s.put("代辦情形", "1");
        s.put("調節.68", "5000000");
        for (String row : List.of("89", "91", "94", "138")) {
            s.put("標準" + row + "代號", "451011");
            s.put("標準" + row + "小業別", "批發業");
            s.put("標準" + row + "率", "6");
        }
        s.put("分類90金額", "5000000");
        s.put("分類92金額", "0");
        s.put("分類96金額", "0");
        s.put("分類139金額", "0");
        s.put("營業稅退回折讓128", "0");
        s.put("存貨計價延用變更", "a");
        s.put("盤存制度", "c");
        s.put("存貨評價基礎", "e");
        s.put("存貨計價方法註記", "g");
        s.put("揭露進貨成本", "0");
        s.put("揭露費用損失", "0");
        s.put("房地合一適用", "N");
        s.put("財產目錄方式", "1");
        return s;
    }

    private CitOfficialExportService.SupplementalInput supp(Map<String, String> map) {
        return CitOfficialExportService.SupplementalInput.of(map);
    }

    /** 解析匯出內容為紀錄列（表號|流水號|...）。 */
    private List<String[]> records(String content) {
        return java.util.Arrays.stream(content.split("\r\n"))
                .filter(line -> !line.isEmpty())
                .map(line -> line.split("\\|", -1))
                .toList();
    }

    private Map<Integer, String[]> incomeItems(String content) {
        Map<Integer, String[]> items = new HashMap<>();
        for (String[] record : records(content)) {
            if (!"010".equals(record[1])) {
                continue;
            }
            int serial = Integer.parseInt(record[2]);
            if (serial >= 17) {
                continue;
            }
            for (int i = 3; i + 2 < record.length; i += 3) {
                items.put(Integer.parseInt(record[i]),
                        new String[]{record[i + 1], record[i + 2]});
            }
        }
        return items;
    }

    private Map<String, String> balanceItems(String content) {
        Map<String, String> items = new HashMap<>();
        for (String[] record : records(content)) {
            if (!"030".equals(record[1]) || "0015".equals(record[2])) {
                continue;
            }
            for (int i = 3; i + 1 < record.length; i += 2) {
                items.put(record[i], record[i + 1]);
            }
        }
        return items;
    }

    @Test
    @DisplayName("U: 引擎欄位檢核（型態/長度/必填/固定值/允許值/負值/日期/分隔符）")
    void engineFieldValidation() {
        var card = new CitMediaFormatEngine.CardDef("001", "0001", List.of(
                CitMediaFormatEngine.FieldDef.v(1, "統編", 8, true),
                CitMediaFormatEngine.FieldDef.v(2, "表號", 3, true).fixed("001"),
                CitMediaFormatEngine.FieldDef.n(3, "金額", 14, true, false),
                CitMediaFormatEngine.FieldDef.d(4, "日期", 7, true),
                CitMediaFormatEngine.FieldDef.v(5, "代號", 1, false).allowed("Y", "N")));
        var ok = CitMediaFormatEngine.buildRecord(card,
                List.of("22099131", "001", "100", "1140101", ""));
        assertEquals("22099131|001|100|1140101|", ok.line());
        assertThrows(BusinessException.class, () -> CitMediaFormatEngine.buildRecord(card,
                List.of("2209913", "002", "100", "1140101", "Y"))); // 固定值
        assertThrows(BusinessException.class, () -> CitMediaFormatEngine.buildRecord(card,
                List.of("", "001", "100", "1140101", "Y"))); // 必填
        assertThrows(BusinessException.class, () -> CitMediaFormatEngine.buildRecord(card,
                List.of("22099131", "001", "-100", "1140101", "Y"))); // 不可負
        assertThrows(BusinessException.class, () -> CitMediaFormatEngine.buildRecord(card,
                List.of("22099131", "001", "100", "1141301", "Y"))); // 日期月份
        assertThrows(BusinessException.class, () -> CitMediaFormatEngine.buildRecord(card,
                List.of("22099131", "001", "100", "1140101", "X"))); // 允許值
        assertThrows(BusinessException.class, () -> CitMediaFormatEngine.buildRecord(card,
                List.of("22099131", "001", "100", "1140101", "Y|N"))); // 分隔符
        assertThrows(BusinessException.class, () -> CitMediaFormatEngine.buildRecord(card,
                List.of("220991310", "001", "100", "1140101", "Y"))); // 長度
        assertEquals("22099131.001", CitMediaFormatEngine.fileName("22099131"));
    }

    @Test
    @DisplayName("U: 引擎整檔組裝（表號序/CRLF/UTF-8 無 BOM）")
    void engineAssembleFile() {
        var card = new CitMediaFormatEngine.CardDef("001", "0001", List.of(
                CitMediaFormatEngine.FieldDef.v(1, "統編", 8, true)));
        var record = CitMediaFormatEngine.buildRecord(card, List.of("22099131"));
        String content = CitMediaFormatEngine.assembleFile(
                List.of(record), List.of("001", "010", "030"));
        assertEquals("22099131\r\n", content);
        byte[] bytes = CitMediaFormatEngine.toBytes(content);
        assertFalse(bytes.length >= 3 && bytes[0] == (byte) 0xEF
                && bytes[1] == (byte) 0xBB && bytes[2] == (byte) 0xBF);
        var late = CitMediaFormatEngine.buildRecord(
                new CitMediaFormatEngine.CardDef("030", "0001", card.fields()),
                List.of("22099131"));
        assertThrows(BusinessException.class, () -> CitMediaFormatEngine.assembleFile(
                List.of(late, record), List.of("001", "010", "030")));
    }

    @Test
    @DisplayName("U: 三表完整匯出（38 筆、107/167 項目、對帳數字）")
    void exportThreeTables() {
        var result = exporter.exportOfficial(book(0, 0, 0), supp(supplement()));
        assertEquals("22099131.001", result.fileName());
        assertEquals(38, result.recordCount()); // 001×5 + 010×18 + 030×15
        assertEquals(1_000_000L, result.bookNetYuan());
        assertEquals(1_000_000L, result.taxableYuan());
        assertEquals(200_000L, result.taxYuan());
        assertEquals(2_000_000L, result.balanceTotalYuan());
        assertTrue(result.content().endsWith("\r\n"));
        assertFalse(result.content().contains("\n\n"));

        List<String[]> rows = records(result.content());
        assertEquals(38, rows.size());
        // 001 01 卡 32 欄、版本 V114、申報別 1
        assertEquals(32, rows.get(0).length);
        assertEquals("V114", rows.get(0)[30]);
        assertEquals("1", rows.get(0)[31]);
        assertEquals("1140101", rows.get(0)[4]);
        assertEquals("1141231", rows.get(0)[5]);
        // 010 107 項目、030 167 項目
        Map<Integer, String[]> income = incomeItems(result.content());
        assertEquals(107, income.size());
        assertEquals("5000000", income.get(1)[0]);
        assertEquals("1000000", income.get(53)[0]);
        assertEquals("1000000", income.get(53)[1]);
        assertEquals("0", income.get(59)[0]); // 單一金額帳載 0
        assertEquals("1000000", income.get(59)[1]);
        assertEquals("200000", income.get(60)[1]);
        assertEquals("40.00", income.get(7)[1]); // 毛利率 (5M-3M)/5M
        Map<String, String> balance = balanceItems(result.content());
        assertEquals(167, balance.size());
        assertEquals("2000000", balance.get("1000"));
        assertEquals("2000000", balance.get("9000"));
        assertEquals("1000000", balance.get("3440"));
    }

    @Test
    @DisplayName("U: 調整欄對帳（不可扣抵費用淨效果、免稅/虧損欄位）")
    void adjustmentReconciliation() {
        Map<String, String> s = supplement();
        // 不可扣抵 100,000：其他費用調整後 400,000→300,000
        s.put("調整.32", "300000");
        var result = exporter.exportOfficial(
                book(yuan(100_000), yuan(50_000), yuan(70_000)), supp(s));
        Map<Integer, String[]> income = incomeItems(result.content());
        assertEquals("1100000", income.get(53)[1]);
        assertEquals("50000", income.get(57)[1]);
        assertEquals("70000", income.get(55)[1]);
        assertEquals("980000", income.get(59)[1]);
        assertEquals(196_000L, result.taxYuan());
        // 調整淨效果與不可扣抵不一致 → 拒絕
        Map<String, String> bad = supplement();
        bad.put("調整.32", "350000");
        BusinessException e = assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(yuan(100_000), 0, 0), supp(bad)));
        assertTrue(e.getMessage().contains("差額"));
        // 合計欄不得人工覆寫
        Map<String, String> override = supplement();
        override.put("調整.53", "1");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(override)));
    }

    @Test
    @DisplayName("U: 人工稅額欄效果與補繳/退稅衍生（62/63/64/65）")
    void manualTaxItems() {
        Map<String, String> s = supplement();
        s.put("稅額.99", "200000"); // 停徵證券交易所得
        s.put("稅額.62", "100000"); // 暫繳
        s.put("稅額.63", "20000");  // 扣繳抵繳
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        Map<Integer, String[]> income = incomeItems(result.content());
        assertEquals("800000", income.get(59)[1]);
        assertEquals("160000", income.get(60)[1]);
        assertEquals("40000", income.get(64)[1]); // 160k-100k-20k
        assertEquals("0", income.get(65)[1]);
        // 暫繳超過應納 → 退稅
        s.put("稅額.62", "300000");
        var refund = exporter.exportOfficial(book(0, 0, 0), supp(s));
        Map<Integer, String[]> refundIncome = incomeItems(refund.content());
        assertEquals("0", refundIncome.get(64)[1]);
        assertEquals("160000", refundIncome.get(65)[1]); // 300k+20k-160k
    }

    @Test
    @DisplayName("U: 帳面虧損可表達（不沿用 CSV 拒絕組裝）")
    void bookLoss() {
        Map<Integer, Long> income = Map.of(1, yuan(1_000_000), 5, yuan(1_500_000));
        Map<String, Long> balance = Map.of(
                "1112", yuan(500_000), "3110", yuan(1_000_000), "3440", yuan(-500_000));
        var lossBook = new CitOfficialExportService.BookData("22099131", "測試公司", 2025,
                yuan(-500_000), 0, 0, 0, 0, 0, income, balance);
        Map<String, String> s = supplement();
        s.put("調節.68", "1000000");
        s.put("分類90金額", "1000000");
        var result = exporter.exportOfficial(lossBook, supp(s));
        Map<Integer, String[]> items = incomeItems(result.content());
        assertEquals("-500000", items.get(53)[0]);
        assertEquals("0", items.get(59)[1]);
        assertEquals("0", items.get(60)[1]);
        assertEquals("-500000", balanceItems(result.content()).get("3440"));
    }

    @Test
    @DisplayName("U: 勾稽拒絕（非整元/資產負債不平衡/調節不一致/分類不一致/缺必填）")
    void reconciliationRejections() {
        // 非整元
        Map<Integer, Long> income = new LinkedHashMap<>();
        income.put(1, yuan(5_000_000) + 50);
        income.put(5, yuan(3_000_000));
        income.put(10, yuan(600_000));
        income.put(32, yuan(400_000));
        var badBook = new CitOfficialExportService.BookData("22099131", "測試公司", 2025,
                yuan(1_000_000) + 50, 0, 0, 0, 0, 0, income,
                Map.of("1112", yuan(2_000_000), "3110", yuan(1_000_000),
                        "3440", yuan(1_000_000)));
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(badBook, supp(supplement())));
        // 資產負債不平衡
        var unbalanced = new CitOfficialExportService.BookData("22099131", "測試公司", 2025,
                yuan(1_000_000), 0, 0, 0, yuan(1_000_000), yuan(200_000),
                book(0, 0, 0).incomeBookMinor(),
                Map.of("1112", yuan(2_000_000), "3110", yuan(900_000),
                        "3440", yuan(1_000_000)));
        BusinessException e = assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(unbalanced, supp(supplement())));
        assertTrue(e.getMessage().contains("不平衡"));
        // 調節不一致
        Map<String, String> badAdjust = supplement();
        badAdjust.put("調節.68", "4900000");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(badAdjust)));
        // 分類不一致
        Map<String, String> badClass = supplement();
        badClass.put("分類90金額", "4900000");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(badClass)));
        // 缺必填（負責人姓名）且錯誤訊息不回顯個資
        Map<String, String> missing = supplement();
        missing.remove("負責人姓名");
        BusinessException missingEx = assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(missing)));
        assertFalse(missingEx.getMessage().contains("A123456789"));
        assertFalse(missingEx.getMessage().contains("王小明"));
    }

    @Test
    @DisplayName("U: 條件必填（記帳情形2/簽證別9/代辦情形1 矛盾輸入拒絕）")
    void conditionalRequirements() {
        Map<String, String> s = supplement();
        s.put("記帳情形", "2");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(s)));
        s.put("記帳報酬扣繳", "N");
        s.put("記帳證書別", "2");
        s.put("記帳證書年度", "096");
        s.put("記帳證書號碼", "1234567");
        s.put("記帳委任內容", "2");
        assertDoesNotThrow(() -> exporter.exportOfficial(book(0, 0, 0), supp(s)));

        Map<String, String> cert = supplement();
        cert.put("會計師姓名", "李會計師"); // 簽證別 9 不得有值
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(cert)));

        Map<String, String> agent = supplement();
        agent.put("代辦人姓名", "張代辦"); // 代辦情形 1 免填
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(agent)));
    }

    @Test
    @DisplayName("U: 獨資組織 010 免填 16 欄（91 項目、35 筆紀錄）")
    void soleProprietor() {
        Map<String, String> s = supplement();
        s.put("組織種類", "6");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        assertEquals(35, result.recordCount()); // 5 + (13+2) + 15
        assertEquals(91, incomeItems(result.content()).size());
        assertFalse(incomeItems(result.content()).containsKey(60));
    }

    @Test
    @DisplayName("U: 補充輸入解析（未知鍵/重複鍵拒絕）")
    void supplementalParsing() {
        var parsed = exporter.parseSupplementalText("# 說明\n組織種類=2\n\n調節.68=100\n");
        assertEquals("2", parsed.values().get("組織種類"));
        assertThrows(BusinessException.class,
                () -> exporter.parseSupplementalText("未知鍵=1"));
        assertThrows(BusinessException.class,
                () -> exporter.parseSupplementalText("組織種類=2\n組織種類=1"));
        assertThrows(BusinessException.class,
                () -> exporter.parseSupplementalText("沒有等號"));
    }

    @Test
    @DisplayName("U: DB 組裝整合（科目對映＋與 CSV 對帳＋匯出檔案）")
    void assemblyIntegration(@TempDir Path tempDir) throws Exception {
        VoucherService voucherService = new VoucherService();
        AccountDao accountDao = new AccountDao();
        java.util.function.BiFunction<String, String, VoucherEntry> debit = (code, amount) -> {
            try {
                Account acc = accountDao.findByCode(code).orElseThrow();
                return new VoucherEntry(0, acc.id(), "U 批測試",
                        new BigDecimal(amount), BigDecimal.ZERO);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
        java.util.function.BiFunction<String, String, VoucherEntry> credit = (code, amount) -> {
            try {
                Account acc = accountDao.findByCode(code).orElseThrow();
                return new VoucherEntry(0, acc.id(), "U 批測試",
                        BigDecimal.ZERO, new BigDecimal(amount));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
        java.util.function.Consumer<List<VoucherEntry>> post = entries -> {
            Voucher draft = voucherService.createDraft("2025-06-15", "U 批測試", "Amy", entries);
            voucherService.post(draft.id(), "Bob", "U 批測試補登");
        };
        // 資本 1,000,000；銷貨 5,000,000（應收）；成本 3,000,000（存貨）；
        // 薪資 600,000、雜項 400,000（銀行存款支付）
        post.accept(List.of(debit.apply("1102", "1000000"), credit.apply("3101", "1000000")));
        post.accept(List.of(debit.apply("1122", "5000000"), credit.apply("4101", "5000000")));
        post.accept(List.of(debit.apply("1201", "3000000"), credit.apply("2122", "3000000")));
        post.accept(List.of(debit.apply("5101", "3000000"), credit.apply("1201", "3000000")));
        post.accept(List.of(debit.apply("5201", "600000"), credit.apply("1102", "600000")));
        post.accept(List.of(debit.apply("5301", "400000"), credit.apply("1102", "400000")));

        TaxExportAssemblyService assembly = new TaxExportAssemblyService();
        var csv = assembly.assembleCit("22099131", "測試公司", 2025, 0, 0, 0);
        var bookData = assembly.assembleCitOfficialBook("22099131", "測試公司", 2025, 0, 0, 0);
        assertEquals(csv.bookNetIncomeMinor(), bookData.bookNetIncomeMinor());
        assertEquals(csv.taxableIncomeMinor(), bookData.taxableIncomeMinor());
        assertEquals(csv.taxPayableMinor(), bookData.taxPayableMinor());
        assertEquals(MoneyUtil.toMinor("1000000"), bookData.bookNetIncomeMinor());

        var result = exporter.exportOfficial(bookData, supp(supplement()));
        Map<String, String> balance = balanceItems(result.content());
        assertEquals("5000000", balance.get("1123")); // 應收帳款
        assertEquals("3000000", balance.get("2121")); // 應付帳款
        assertEquals("5000000", balance.get("1000"));
        assertEquals("5000000", balance.get("9000"));
        Path target = tempDir.resolve(result.fileName());
        exporter.exportOfficialToFile(bookData, supp(supplement()), target);
        byte[] bytes = Files.readAllBytes(target);
        assertEquals(result.content(), new String(bytes, StandardCharsets.UTF_8));
        assertFalse(bytes[0] == (byte) 0xEF); // UTF-8 無 BOM
    }

    @Test
    @DisplayName("U: 定位文字含 INTERNAL_ESTIMATE_ONLY 與三表不完整揭露")
    void positioning() {
        assertTrue(CitOfficialExportService.OFFICIAL_POSITIONING
                .contains("INTERNAL_ESTIMATE_ONLY"));
        assertTrue(CitOfficialExportService.OFFICIAL_POSITIONING.contains("不完整"));
        assertTrue(CitOfficialExportService.OFFICIAL_POSITIONING.contains("Ver114.1"));
        assertTrue(CitOfficialExportService.OFFICIAL_POSITIONING.contains("機關團體"));
    }
}
