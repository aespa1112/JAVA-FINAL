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
 * U／V 批營所稅官方媒體檔案（.001）測試：引擎型態／長度／必填／
 * 固定值檢核、001/010/030/040/05A/05B/05C/060/151/160/110 組裝、
 * 與現行 10 欄 CSV 對帳、跨表勾稽、帳面虧損表達、勾稽拒絕、
 * 個資不回顯、DB 組裝整合。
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
        // V 批明細：成本歸 040 第 8500 欄、其他費用歸 05A 雜項支出
        return new CitOfficialExportService.BookData("22099131", "測試公司", 2025,
                yuan(1_000_000), nonDeductible, exempt, loss,
                taxable, yuan(200_000), income, balance,
                Map.of("8500", yuan(3_000_000)), Map.of(),
                List.of(new CitOfficialExportService.OtherExpenseItem(
                        "雜項支出", yuan(400_000))),
                List.of(), null);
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
        s.put("未分配註記", "2");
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
    @DisplayName("U+V: 完整匯出（67 筆、107/167 項目、對帳數字、表號序）")
    void exportThreeTables() {
        var result = exporter.exportOfficial(book(0, 0, 0), supp(supplement()));
        assertEquals("22099131.001", result.fileName());
        // 001×5 + 010×18 + 030×15 + 040×7 + 05A×1 + 05B×3 + 05C×4
        // + 151×10 + 160×4（060 未指定、110 方式 1 不產生）
        assertEquals(67, result.recordCount());
        assertEquals(1_000_000L, result.bookNetYuan());
        assertEquals(1_000_000L, result.taxableYuan());
        assertEquals(200_000L, result.taxYuan());
        assertEquals(2_000_000L, result.balanceTotalYuan());
        assertTrue(result.content().endsWith("\r\n"));
        assertFalse(result.content().contains("\n\n"));

        List<String[]> rows = records(result.content());
        assertEquals(67, rows.size());
        // 官方表號序（110 在 160 之後；本夾具方式 1 無 110）
        List<String> tableSequence = rows.stream().map(r -> r[1]).distinct().toList();
        assertEquals(List.of("001", "010", "030", "040", "05A", "05B", "05C",
                "151", "160"), tableSequence);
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
        // （V 批起 05A 明細調整欄須同步勾稽 010 第 32 欄）
        s.put("調整.32", "300000");
        s.put("其他費用調整.雜項支出", "300000");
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
        s.put("成本.8500", "1500000"); // V 批：040 合計勾稽 010 第 05 欄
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
    @DisplayName("U+V: 獨資組織 010 免填 16 欄、151/160 免填（91 項目、50 筆）")
    void soleProprietor() {
        Map<String, String> s = supplement();
        s.put("組織種類", "6");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        // 5 + (13+2) + 15 + 040×7 + 05A×1 + 05B×3 + 05C×4（151/160 免填）
        assertEquals(50, result.recordCount());
        assertTrue(records(result.content()).stream()
                .noneMatch(r -> "151".equals(r[1]) || "160".equals(r[1])));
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
    @DisplayName("U+V: 定位文字含 INTERNAL_ESTIMATE_ONLY 與已含表別／仍不完整揭露")
    void positioning() {
        assertTrue(CitOfficialExportService.OFFICIAL_POSITIONING
                .contains("INTERNAL_ESTIMATE_ONLY"));
        assertTrue(CitOfficialExportService.OFFICIAL_POSITIONING.contains("不完整"));
        assertTrue(CitOfficialExportService.OFFICIAL_POSITIONING.contains("Ver114.1"));
        assertTrue(CitOfficialExportService.OFFICIAL_POSITIONING.contains("機關團體"));
        for (String table : List.of("040", "05A", "05B", "05C", "060", "151", "160", "110")) {
            assertTrue(CitOfficialExportService.OFFICIAL_POSITIONING.contains(table),
                    table);
        }
    }

    // ------------------------------------------------------------------
    // V 批測試
    // ------------------------------------------------------------------

    /** 代號/帳載/調整三欄表（040/05B/05C）項目解析。 */
    private Map<String, String[]> tripleItems(String content, String table) {
        Map<String, String[]> items = new HashMap<>();
        for (String[] record : records(content)) {
            if (!table.equals(record[1])) {
                continue;
            }
            if ("040".equals(table) && Integer.parseInt(record[2]) >= 7) {
                continue;
            }
            for (int i = 3; i + 2 < record.length; i += 3) {
                items.put(record[i], new String[]{record[i + 1], record[i + 2]});
            }
        }
        return items;
    }

    /** 代號/金額兩欄表（151/160）項目解析。 */
    private Map<String, String> pairItems(String content, String table) {
        Map<String, String> items = new HashMap<>();
        for (String[] record : records(content)) {
            if (!table.equals(record[1])) {
                continue;
            }
            int start = "160".equals(table) ? 4 : 3;
            if (Integer.parseInt(record[2]) > ("160".equals(table) ? 2 : 9)) {
                continue;
            }
            for (int i = start; i + 1 < record.length; i += 2) {
                items.put(record[i], record[i + 1]);
            }
        }
        return items;
    }

    private List<String[]> tableRecords(String content, String table) {
        return records(content).stream().filter(r -> table.equals(r[1])).toList();
    }

    @Test
    @DisplayName("V: 040 成本公式/重分類/揭露卡/加減其他名稱/勾稽 010-05")
    void costTable() {
        Map<String, String> s = supplement();
        s.put("成本.8500", "2900000");
        s.put("成本.0304", "100000");
        s.put("成本名稱.0304", "盤盈調整");
        s.put("成本揭露盤盈", "100000");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        Map<String, String[]> cost = tripleItems(result.content(), "040");
        assertEquals(39, cost.size());
        assertEquals("100000", cost.get("0900")[0]); // 進銷成本
        assertEquals("3000000", cost.get("9000")[0]);
        assertEquals("3000000", cost.get("9000")[1]);
        List<String[]> costRecords = tableRecords(result.content(), "040");
        assertEquals(8, costRecords.size()); // 01 卡 6 + 02 卡 1 + 03 卡 1
        assertEquals(24, costRecords.get(0).length);
        assertEquals("0007", costRecords.get(6)[2]);
        assertEquals("100000", costRecords.get(6)[5]); // 盤盈揭露
        assertEquals("0304", costRecords.get(7)[3]);
        assertEquals("盤盈調整", costRecords.get(7)[4]);
    }

    @Test
    @DisplayName("V: 040 勾稽不一致/合計覆寫/加減其他缺名稱拒絕")
    void costRejections() {
        Map<String, String> mismatch = supplement();
        mismatch.put("成本.8500", "2999999");
        BusinessException e = assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(mismatch)));
        assertTrue(e.getMessage().contains("跨表勾稽不一致"));
        Map<String, String> override = supplement();
        override.put("成本.9000", "3000000");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(override)));
        Map<String, String> noName = supplement();
        noName.put("成本.8500", "2900000");
        noName.put("成本.0304", "100000");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(noName)));
        Map<String, String> badCode = supplement();
        badCode.put("成本.9999", "1");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(badCode)));
    }

    @Test
    @DisplayName("V: 05A 明細勾稽 010-32 與 67 條第 3 項剔除特殊項目")
    void otherExpenses673() {
        Map<String, String> s = supplement();
        s.put("調整.32", "300000");
        s.put("其他費用調整.雜項支出", "350000");
        s.put("其他費用剔除673", "50000");
        var result = exporter.exportOfficial(book(yuan(100_000), 0, 0), supp(s));
        List<String[]> rows = tableRecords(result.content(), "05A");
        assertEquals(1, rows.size());
        assertEquals("雜項支出", rows.get(0)[3]);
        assertEquals("＊＊＊６７３", rows.get(0)[6]);
        assertEquals("0", rows.get(0)[7]);
        assertEquals("50000", rows.get(0)[8]);
        // 明細合計與 010-32 不符拒絕
        Map<String, String> bad = supplement();
        bad.put("其他費用.雜項支出", "399999");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(bad)));
    }

    @Test
    @DisplayName("V: 05B 製造費用勾稽 040-1909、05C 研發費勾稽 010-29")
    void manufacturingAndResearch() {
        Map<Integer, Long> income = new LinkedHashMap<>();
        income.put(1, yuan(5_000_000));
        income.put(5, yuan(3_000_000));
        income.put(10, yuan(500_000));
        income.put(29, yuan(100_000));
        income.put(32, yuan(400_000));
        var custom = new CitOfficialExportService.BookData("22099131", "測試公司", 2025,
                yuan(1_000_000), 0, 0, 0, yuan(1_000_000), yuan(200_000),
                income, book(0, 0, 0).balanceMinor(),
                Map.of("8500", yuan(2_500_000), "1909", yuan(500_000)),
                Map.of("0090", yuan(500_000)),
                List.of(new CitOfficialExportService.OtherExpenseItem(
                        "雜項支出", yuan(400_000))),
                List.of(), null);
        Map<String, String> s = supplement();
        s.put("研發.2902", "100000");
        var result = exporter.exportOfficial(custom, supp(s));
        Map<String, String[]> mfg = tripleItems(result.content(), "05B");
        assertEquals(19, mfg.size());
        assertEquals("500000", mfg.get("0099")[0]);
        Map<String, String[]> rd = tripleItems(result.content(), "05C");
        assertEquals(22, rd.size());
        assertEquals("100000", rd.get("2900")[0]);
        assertEquals(3, tableRecords(result.content(), "05B").size());
        assertEquals(4, tableRecords(result.content(), "05C").size());
        // 製造明細與 040-1909 不符拒絕
        Map<String, String> bad = supplement();
        bad.put("研發.2902", "100000");
        bad.put("製造.0090", "499999");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(custom, supp(bad)));
        // 研發明細與 010-29 不符拒絕
        Map<String, String> badRd = supplement();
        badRd.put("研發.2902", "99999");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(custom, supp(badRd)));
    }

    @Test
    @DisplayName("V: 060 超限衍生與 0016 說明一合計（含無獨立超限欄之加班費）")
    void limitExcessAndSummary() {
        Map<String, String> s = supplement();
        s.put("限額卡", "0001,0016");
        s.put("限額.0001.4", "100000"); // 加班費限額 (A)
        s.put("限額.0001.5", "150000"); // 帳載 (B)
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        List<String[]> rows = tableRecords(result.content(), "060");
        assertEquals(2, rows.size());
        assertEquals(5, rows.get(0).length);
        assertEquals(10, rows.get(1).length);
        assertEquals("50000", rows.get(1)[9]); // 說明一序號 10
    }

    @Test
    @DisplayName("V: 060 十六卡全納入（225 欄、A011 順序、欄數逐卡）")
    void limitAllCards() {
        Map<String, String> s = supplement();
        s.put("限額卡", "0001,0002,0003,0004,0006,0007,0008,0009,0010,0011,"
                + "A011,0012,0014,0015,0016");
        s.put("限額.0007.9", "12345678"); // 職工福利委員會統編
        s.put("限額.0002.17", "6.00");    // 提繳率上限 6%
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        List<String[]> rows = tableRecords(result.content(), "060");
        assertEquals(15, rows.size()); // 0005/0006 互斥，本例納入 0006
        List<String> serials = rows.stream().map(r -> r[2]).toList();
        assertEquals(List.of("0001", "0002", "0003", "0004", "0006", "0007",
                "0008", "0009", "0010", "0011", "A011", "0012", "0014",
                "0015", "0016"), serials);
        int totalFields = rows.stream().mapToInt(r -> r.length).sum();
        assertEquals(225 - 16, totalFields); // 全十六卡 225 欄減 0005 卡 16 欄
    }

    @Test
    @DisplayName("V: 060 交際費限額合計衍生與超限")
    void limitEntertainment() {
        Map<String, String> s = supplement();
        s.put("限額.0006.6", "10000000"); // 銷貨淨額
        s.put("限額.0006.7", "45000");    // 規定限額 (A)
        s.put("限額.0006.15", "60000");   // 帳載 (B)
        s.put("限額卡", "0016");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        List<String[]> rows = tableRecords(result.content(), "060");
        assertEquals("0006", rows.get(0)[2]);
        assertEquals("45000", rows.get(0)[13]); // 序號 14 限額合計
        assertEquals("15000", rows.get(0)[15]); // 序號 16 超限
        assertEquals("15000", rows.get(1)[9]);  // 說明一
    }

    @Test
    @DisplayName("V: 060 拒絕（衍生覆寫/交際互斥/缺 0016/B 合計不符/比率超限）")
    void limitRejections() {
        Map<String, String> derived = supplement();
        derived.put("限額.0002.7", "1");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(derived)));
        Map<String, String> both = supplement();
        both.put("限額卡", "0005,0006");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(both)));
        Map<String, String> noSummary = supplement();
        noSummary.put("限額.0001.4", "100000");
        noSummary.put("限額.0001.5", "150000");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(noSummary)));
        Map<String, String> badDonation = supplement();
        badDonation.put("限額.0004.4", "1"); // 捐贈 B 合計 ≠ 010-21（0）
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(badDonation)));
        Map<String, String> badRatio = supplement();
        badRatio.put("限額.0002.17", "6.01");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(badRatio)));
        Map<String, String> negative = supplement();
        negative.put("限額.0001.4", "-1"); // 限額欄不可為負
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(negative)));
    }

    @Test
    @DisplayName("V: 151 盈餘分配公式/期末勾稽 030/分配日、160 項次勾稽")
    void earningsAndUndistributed() {
        Map<String, Long> balance = new LinkedHashMap<>();
        balance.put("1112", yuan(3_000_000));
        balance.put("3110", yuan(1_000_000));
        balance.put("3432", yuan(1_000_000)); // 030 第 3432 欄累積盈虧
        balance.put("3440", yuan(1_000_000));
        var custom = new CitOfficialExportService.BookData("22099131", "測試公司", 2025,
                yuan(1_000_000), 0, 0, 0, yuan(1_000_000), yuan(200_000),
                book(0, 0, 0).incomeBookMinor(), balance,
                Map.of("8500", yuan(3_000_000)), Map.of(),
                List.of(new CitOfficialExportService.OtherExpenseItem(
                        "雜項支出", yuan(400_000))),
                List.of(), yuan(1_000_000));
        Map<String, String> s = supplement();
        s.put("盈餘.01", "500000");
        s.put("盈餘.15", "100000");
        s.put("盈餘.24", "400000");
        s.put("盈餘分配日1", "1140630");
        var result = exporter.exportOfficial(custom, supp(s));
        Map<String, String> earnings = pairItems(result.content(), "151");
        assertEquals(58, earnings.size());
        assertEquals("1000000", earnings.get("07")); // 前年度稅後淨利自動帶
        assertEquals("1500000", earnings.get("13")); // 可供分配合計
        assertEquals("400000", earnings.get("26"));  // 分配合計
        assertEquals("1000000", earnings.get("46")); // 期末累積＝030-3430
        assertEquals(10, tableRecords(result.content(), "151").size());
        Map<String, String> undistributed = pairItems(result.content(), "160");
        assertEquals(24, undistributed.size());
        assertEquals("1000000", undistributed.get("1"));
        assertEquals("1000000", undistributed.get("22"));
        assertEquals("50000", undistributed.get("23")); // 5%
        assertEquals("50000", undistributed.get("27"));
    }

    @Test
    @DisplayName("V: 151 期末勾稽不一致/分配缺日期/合作社項目拒絕")
    void earningsRejections() {
        Map<String, String> mismatch = supplement();
        mismatch.put("盈餘.01", "1"); // 46（0）≠ 50+43（1）
        BusinessException e = assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(mismatch)));
        assertTrue(e.getMessage().contains("跨表勾稽不一致"));
        Map<String, String> noDate = supplement();
        noDate.put("盈餘.24", "400000");
        noDate.put("盈餘.02", "400000"); // 使期末勾稽成立，僅缺分配日
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(noDate)));
        Map<String, String> cooperative = supplement();
        cooperative.put("盈餘.31", "1");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(cooperative)));
        Map<String, String> derived = supplement();
        derived.put("盈餘.46", "0");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(derived)));
    }

    @Test
    @DisplayName("V: 151/160 免填組織填入盈餘鍵拒絕、新設立免填")
    void earningsExempt() {
        Map<String, String> sole = supplement();
        sole.put("組織種類", "6");
        sole.put("盈餘.01", "1");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(sole)));
        Map<String, String> newBusiness = supplement();
        newBusiness.put("開業日期", "1140101"); // 開業年度＝所得年度
        newBusiness.remove("未分配註記");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(newBusiness));
        assertTrue(tableRecords(result.content(), "151").isEmpty());
        assertTrue(tableRecords(result.content(), "160").isEmpty());
    }

    @Test
    @DisplayName("V: 160 公式 22/222/23/27、項次 26 自 010-116、名稱卡與拆分卡")
    void undistributedFormula() {
        Map<String, String> s = supplement();
        s.put("未分配.3", "100000");
        s.put("未分配名稱.3", "其他加項");
        s.put("未分配.6", "50000");
        s.put("未分配.221", "10000");
        s.put("稅額.62", "300000");  // 暫繳使應退 100,000
        s.put("稅額.116", "30000");  // 抵繳金額
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        Map<String, String> v = pairItems(result.content(), "160");
        assertEquals("50000", v.get("22"));  // 100,000-50,000
        assertEquals("40000", v.get("222")); // 50,000-10,000
        assertEquals("2000", v.get("23"));   // 40,000×5%
        assertEquals("30000", v.get("26"));  // 自 010-116
        assertEquals("0", v.get("27"));      // 下限 0
        List<String[]> rows = tableRecords(result.content(), "160");
        assertEquals(5, rows.size()); // 01 卡 2 + 名稱卡 1 + 03 卡 1 + 04 卡 1
        assertEquals("3", rows.get(2)[3]);
        assertEquals("其他加項", rows.get(2)[4]);
        // 項次金額非零缺名稱拒絕；衍生欄覆寫拒絕；拆分合計不符拒絕
        Map<String, String> noName = supplement();
        noName.put("未分配.3", "100000");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(noName)));
        Map<String, String> derived = supplement();
        derived.put("未分配.23", "1");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(derived)));
        Map<String, String> badSplit = supplement();
        badSplit.put("未分配.11", "10000");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(badSplit)));
    }

    @Test
    @DisplayName("V: 110 財產目錄人工輸入（23 欄、衍生欄、土地免方法）")
    void propertyManual() {
        Map<String, String> s = supplement();
        s.put("財產目錄方式", "2");
        s.put("財產1.名稱", "機器設備");
        s.put("財產1.分類", "07");
        s.put("財產1.地址", "臺北市中正區測試路1號");
        s.put("財產1.取得日期", "1100101");
        s.put("財產1.原價", "1000000");
        s.put("財產1.殘值", "100000");
        s.put("財產1.耐用年數", "10");
        s.put("財產1.本期提列", "90000");
        s.put("財產1.累計", "450000");
        s.put("財產2.名稱", "土地");
        s.put("財產2.分類", "01");
        s.put("財產2.地址", "臺北市中正區測試路1號");
        s.put("財產2.取得日期", "1000101");
        s.put("財產2.原價", "5000000");
        s.put("財產2.耐用年數", "1");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        List<String[]> rows = tableRecords(result.content(), "110");
        assertEquals(2, rows.size());
        assertEquals(23, rows.get(0).length);
        assertEquals("900000", rows.get(0)[13]);  // 原價-殘值
        assertEquals("550000", rows.get(0)[19]);  // 未折減餘額
        assertEquals("", rows.get(1)[4]);         // 土地免填折舊方法
        // 110 在 160 之後（官方表號序）
        List<String[]> all = records(result.content());
        assertEquals("110", all.get(all.size() - 1)[1]);
    }

    @Test
    @DisplayName("V: 110 方式矛盾/方式 2 無財產/分類代號錯誤拒絕")
    void propertyRejections() {
        Map<String, String> method1 = supplement();
        method1.put("財產1.名稱", "機器");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(method1)));
        Map<String, String> empty = supplement();
        empty.put("財產目錄方式", "2");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(empty)));
        Map<String, String> badCategory = supplement();
        badCategory.put("財產目錄方式", "2");
        badCategory.put("財產1.名稱", "機器");
        badCategory.put("財產1.分類", "99");
        badCategory.put("財產1.地址", "臺北市");
        badCategory.put("財產1.取得日期", "1100101");
        badCategory.put("財產1.原價", "1000");
        badCategory.put("財產1.耐用年數", "5");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(badCategory)));
    }

    @Test
    @DisplayName("V: 110 自固定資產帳帶入＋地址/分類補充覆寫")
    void propertyFromBook() {
        var item = new CitOfficialExportService.PropertyItem("FA-001", "生產設備",
                "10", "", "1", "式", "1120101", yuan(2_000_000), 0,
                yuan(200_000), 10, yuan(180_000), yuan(540_000), "1", "", 0);
        var custom = new CitOfficialExportService.BookData("22099131", "測試公司", 2025,
                yuan(1_000_000), 0, 0, 0, yuan(1_000_000), yuan(200_000),
                book(0, 0, 0).incomeBookMinor(), book(0, 0, 0).balanceMinor(),
                Map.of("8500", yuan(3_000_000)), Map.of(),
                List.of(new CitOfficialExportService.OtherExpenseItem(
                        "雜項支出", yuan(400_000))),
                List.of(item), null);
        Map<String, String> s = supplement();
        s.put("財產目錄方式", "2");
        s.put("財產地址.FA-001", "新北市板橋區工廠路1號");
        s.put("財產分類.FA-001", "07");
        var result = exporter.exportOfficial(custom, supp(s));
        List<String[]> rows = tableRecords(result.content(), "110");
        assertEquals(1, rows.size());
        assertEquals("生產設備", rows.get(0)[5]);
        assertEquals("新北市板橋區工廠路1號", rows.get(0)[6]);
        assertEquals("1460000", rows.get(0)[19]); // 2,000,000-540,000
        assertEquals("07", rows.get(0)[21]);
        // 未填地址（登記簿無地址欄）方式 2 拒絕，不靜默空白
        Map<String, String> noAddress = supplement();
        noAddress.put("財產目錄方式", "2");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(custom, supp(noAddress)));
    }

    @Test
    @DisplayName("V: 補充新鍵解析（財產序號鍵/限額鍵）與未知鍵拒絕")
    void supplementalNewKeys() {
        var parsed = exporter.parseSupplementalText(
                "限額.0001.4=100\n財產1.名稱=機器\n盈餘.01=1\n未分配.3=2\n");
        assertEquals("100", parsed.values().get("限額.0001.4"));
        assertThrows(BusinessException.class,
                () -> exporter.parseSupplementalText("財產.名稱=機器"));
        assertThrows(BusinessException.class,
                () -> exporter.parseSupplementalText("成本x.8500=1"));
    }
}
