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
 * U／V／W／X／Y／Z／AA 批營所稅官方媒體檔案（.001＋另採獨立檔）測試：引擎型態／長度／必填／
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
        // W 批：020 免填、09A 薪資憑單金額勾稽 010-10、130 免填、C4 免填
        s.put("基本稅額免填", "Y");
        s.put("表一.10.憑單金額", "600000");
        s.put("投資人情形", "免填");
        s.put("是否需填C4", "N");
        // X 批：09C 免填、09D 無關係人負債／無關係人／無 CFC、
        // B30/B40/B50/B6/C1 宣告免填（09D 恆產出 1 筆）
        s.put("表三填寫", "N");
        s.put("表四.15", "Y");
        s.put("表四.16", "Y");
        s.put("表四.18", "N");
        s.put("關係人明細填寫", "N");
        s.put("關係人彙總填寫", "N");
        s.put("關係人交易明細填寫", "N");
        s.put("跨國揭露填寫", "N");
        s.put("房地44填寫", "N");
        s.put("房地245填寫", "N");
        // Y 批：租減 A1–A13 逐頁／逐表宣告免填（19 鍵必填）
        for (String key : List.of("租減A1填寫", "租減A20填寫", "租減A3填寫",
                "租減A4填寫", "租減A7填寫", "租減A81填寫", "租減A82填寫",
                "租減A84填寫", "租減A85填寫", "租減A91填寫", "租減A92填寫",
                "租減A93填寫", "租減A94填寫", "租減AA1填寫", "租減AA2填寫",
                "租減AA3填寫", "租減AB1填寫", "租減AC1填寫", "租減AD填寫")) {
            s.put(key, "N");
        }
        // Z 批：租減後段 A14 起逐頁宣告免填（21 鍵必填）
        for (String key : List.of("租減A14填寫", "租減A141填寫", "租減A142填寫",
                "租減A15填寫", "租減A151填寫", "租減A152填寫",
                "租減A153填寫", "租減A154填寫", "租減A16填寫",
                "租減A17填寫", "租減A18填寫", "租減A181填寫",
                "租減A19填寫", "租減A20頁填寫", "租減A21填寫",
                "租減A22填寫", "租減A27填寫", "租減A28填寫",
                "租減A29填寫", "租減A30填寫", "租減A32填寫")) {
            s.put(key, "N");
        }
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
    @DisplayName("U+V+W+X+Y: 完整匯出（87 筆、107/167 項目、對帳數字、表號序）")
    void exportThreeTables() {
        var result = exporter.exportOfficial(book(0, 0, 0), supp(supplement()));
        assertEquals("22099131.001", result.fileName());
        // 001×5 + 010×18 + 020×1（免填）+ 030×15 + 040×7 + 05A×1
        // + 05B×3 + 05C×4 + 09A×10 + 09B×7 + 09D×1（恆產出）
        // + 130×1（免填 ****）+ 151×10 + 160×4（060 未指定、
        // 05D 未填、09C/B 系列/C1 宣告免填、110 方式 1、
        // 120 C4 免填不產生）
        assertEquals(87, result.recordCount());
        assertEquals(1_000_000L, result.bookNetYuan());
        assertEquals(1_000_000L, result.taxableYuan());
        assertEquals(200_000L, result.taxYuan());
        assertEquals(2_000_000L, result.balanceTotalYuan());
        assertTrue(result.content().endsWith("\r\n"));
        assertFalse(result.content().contains("\n\n"));

        List<String[]> rows = records(result.content());
        assertEquals(87, rows.size());
        // 官方表號序（020 在 030 前、09A/09B/130 在 151 前、
        // 05D 在 160 後、120 在 110 後；本夾具無 05D/110/120）
        List<String> tableSequence = rows.stream().map(r -> r[1]).distinct().toList();
        assertEquals(List.of("001", "010", "020", "030", "040", "05A", "05B",
                "05C", "09A", "09B", "09D", "130", "151", "160"), tableSequence);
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
        s.put("表一.10.憑單金額", "0"); // W 批：本夾具無薪資，09A 勾稽 010-10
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
    @DisplayName("U+V+W+X: 獨資組織 010 免填 16 欄、151/160 免填（91 項目、70 筆）")
    void soleProprietor() {
        Map<String, String> s = supplement();
        s.put("組織種類", "6");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        // 5 + (13+2) + 020×1 + 15 + 040×7 + 05A×1 + 05B×3 + 05C×4
        // + 09A×10 + 09B×7 + 09D×1 + 130×1（151/160 免填）
        assertEquals(70, result.recordCount());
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
    @DisplayName("U+V+W+X+Y+Z+AA: 定位文字含 INTERNAL_ESTIMATE_ONLY 與全表完成／不可直接申報揭露")
    void positioning() {
        assertTrue(CitOfficialExportService.OFFICIAL_POSITIONING
                .contains("INTERNAL_ESTIMATE_ONLY"));
        // AA 批全表完成後不再宣稱檔案不完整，改揭露全表完成
        // 但仍非申報本身、不可直接申報
        assertFalse(CitOfficialExportService.OFFICIAL_POSITIONING.contains("不完整"));
        assertTrue(CitOfficialExportService.OFFICIAL_POSITIONING
                .contains("本稅＋租稅減免＋另採媒申全表完成"));
        assertTrue(CitOfficialExportService.OFFICIAL_POSITIONING
                .contains("不宣稱可直接申報"));
        assertTrue(CitOfficialExportService.OFFICIAL_POSITIONING.contains("Ver114.1"));
        assertTrue(CitOfficialExportService.OFFICIAL_POSITIONING.contains("Ver114.00"));
        assertTrue(CitOfficialExportService.OFFICIAL_POSITIONING.contains("機關團體"));
        for (String table : List.of("020", "040", "05A", "05B", "05C", "060",
                "09A", "09B", "09C", "09D", "130", "151", "160", "05D",
                "B10", "B20", "B30", "B40", "B50", "B51", "B60", "B61",
                "B70", "C10", "C11", "C12", "C20", "110", "120",
                "A11", "A12", "A20", "A31", "A33", "A41", "A42", "A43",
                "A44", "A61", "A62", "A64", "AP1", "AP9", "A81", "AA3",
                "AB1", "AC1", "AD1", "AD2", "AW1", "AW6", "AF1", "AF9",
                "AG1", "AH1", "AO1", "AU1", "AQ1", "AR1", "AS1", "AS97",
                "ASA8", "AT1", "AT4", "AV1", "AX1", "AY1", "租稅減免全表完成",
                "租稅減免", "另採媒申")) {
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
        s.put("表一.10.憑單金額", "500000"); // W 批：09A 薪資勾稽 010-10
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
        bad.put("表一.10.憑單金額", "500000");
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

    // ------------------------------------------------------------------
    // W 批測試
    // ------------------------------------------------------------------

    @Test
    @DisplayName("W: 020 免填僅 01 卡（36 欄其餘空白）、填入金額鍵矛盾拒絕")
    void basicTaxExempt() {
        var result = exporter.exportOfficial(book(0, 0, 0), supp(supplement()));
        List<String[]> rows = tableRecords(result.content(), "020");
        assertEquals(1, rows.size());
        assertEquals(36, rows.get(0).length);
        assertEquals("0001", rows.get(0)[2]);
        assertEquals("Y", rows.get(0)[3]);
        assertEquals("", rows.get(0)[4]);
        assertEquals("", rows.get(0)[35]);
        Map<String, String> conflict = supplement();
        conflict.put("基本稅額.02", "1");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(conflict)));
        Map<String, String> missing = supplement();
        missing.remove("基本稅額免填");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(missing)));
    }

    @Test
    @DisplayName("W: 020 應填 5 卡全產出（項目01自動帶010-59、條件必填、欄數核對）")
    void basicTaxFilled() {
        Map<String, String> s = supplement();
        s.put("基本稅額免填", "N");
        s.put("基本稅額.02", "100000");
        s.put("基本稅額明細.4", "50000");
        for (String seq : List.of("7", "10", "13", "16")) {
            s.put("基本稅額明細." + seq, "01");
        }
        s.put("基本稅額證券.4", "20000");
        s.put("基本稅額國際.4", "30000");
        s.put("基本稅額其他.16a", "40000");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        List<String[]> rows = tableRecords(result.content(), "020");
        assertEquals(5, rows.size());
        assertEquals(36, rows.get(0).length);
        assertEquals("N", rows.get(0)[3]);
        assertEquals("01", rows.get(0)[4]);
        assertEquals("1000000", rows.get(0)[5]); // 課稅所得額＝010-59
        assertEquals("02", rows.get(0)[6]);
        assertEquals("100000", rows.get(0)[7]);
        assertEquals(16, rows.get(1).length);
        assertEquals("50000", rows.get(1)[3]);
        assertEquals("01", rows.get(1)[6]); // 序號 7 條件
        assertEquals(26, rows.get(2).length);
        assertEquals("20000", rows.get(2)[3]);
        assertEquals(66, rows.get(3).length);
        assertEquals("30000", rows.get(3)[3]);
        assertEquals(6, rows.get(4).length);
        assertEquals("40000", rows.get(4)[3]);
        // 項目 01 人工覆寫拒絕；條件缺填拒絕；05 卡負值拒絕
        Map<String, String> override = new LinkedHashMap<>(s);
        override.put("基本稅額.01", "1");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(override)));
        Map<String, String> noCondition = new LinkedHashMap<>(s);
        noCondition.remove("基本稅額明細.7");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(noCondition)));
        Map<String, String> negative = new LinkedHashMap<>(s);
        negative.put("基本稅額其他.16b", "-1");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(negative)));
    }

    @Test
    @DisplayName("W: 09A 滿10筆/09B 7筆、調節等式衍生申報金額、推定勾稽010")
    void withholdingReconciliation() {
        Map<String, String> s = supplement();
        // 薪資：憑單 550,000＋本期應付 80,000－上期應付 30,000＝申報 600,000
        s.put("表一.10.憑單金額", "550000");
        s.put("表一.10.本期應付", "80000");
        s.put("表一.10.上期應付", "30000");
        s.put("表一.10.扣繳稅額", "20000");
        s.put("表一.10.提撥", "36000");
        s.put("表一.10.自提", "36000");
        s.put("表一附註二", "12345");
        // 表二利息：憑單 100,000＋本期應收 5,000－上期應收 3,000＝102,000
        s.put("表二.11.憑單金額", "100000");
        s.put("表二.11.本期應收", "5000");
        s.put("表二.11.上期應收", "3000");
        s.put("表二.90.其他名稱", "其他收益");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        List<String[]> payment = tableRecords(result.content(), "09A");
        assertEquals(10, payment.size());
        assertEquals(15, payment.get(0).length);
        assertEquals("10", payment.get(0)[3]);
        assertEquals("600000", payment.get(0)[10]); // 申報支出衍生
        assertEquals("36000", payment.get(0)[12]);
        assertEquals("0010", payment.get(9)[2]);
        assertEquals(6, payment.get(9).length);
        assertEquals("12345", payment.get(9)[5]);
        List<String[]> incomeRows = tableRecords(result.content(), "09B");
        assertEquals(7, incomeRows.size());
        assertEquals(14, incomeRows.get(0).length);
        assertEquals("102000", incomeRows.get(0)[10]);
        assertEquals("其他收益", incomeRows.get(6)[13]);
        // 申報金額衍生欄人工輸入拒絕；非薪資提撥非零拒絕；
        // 非 90 類別其他名稱拒絕；薪資勾稽不符拒絕
        Map<String, String> derived = supplement();
        derived.put("表一.10.申報支出", "600000");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(derived)));
        Map<String, String> pension = supplement();
        pension.put("表一.40.提撥", "1");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(pension)));
        Map<String, String> otherName = supplement();
        otherName.put("表二.11.其他名稱", "利息");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(otherName)));
        Map<String, String> mismatch = supplement();
        mismatch.put("表一.10.憑單金額", "599999");
        BusinessException e = assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(mismatch)));
        assertTrue(e.getMessage().contains("跨表勾稽不一致"));
    }

    @Test
    @DisplayName("W+AA: 130 免填 **** 主檔僅 01 卡、明細鍵矛盾拒絕；另採缺明細拒絕")
    void investorsExemptAndSeparate() {
        var result = exporter.exportOfficial(book(0, 0, 0), supp(supplement()));
        List<String[]> rows = tableRecords(result.content(), "130");
        assertEquals(1, rows.size());
        assertEquals(19, rows.get(0).length);
        assertEquals("****", rows.get(0)[2]);
        assertEquals("", rows.get(0)[3]);
        assertEquals("N", rows.get(0)[15]); // 是否需填 C4
        // AA 批起另採須附明細產出 .K01，缺明細整份拒絕
        Map<String, String> separate = supplement();
        separate.put("投資人情形", "另採媒申");
        separate.put("投資人另採方式", "1");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficialMulti(book(0, 0, 0), supp(separate)));
        Map<String, String> conflict = supplement();
        conflict.put("投資人1.姓名", "王小明");
        BusinessException e = assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(conflict)));
        assertFalse(e.getMessage().contains("王小明")); // 個資不回顯
    }

    @Test
    @DisplayName("W: 130 一般三卡（資本A衍生、投資額合計勾稽、序號26公式）")
    void investorsGeneral() {
        Map<String, String> s = supplement();
        s.put("投資人情形", "一般");
        s.put("投資人資本.B", "900000");
        s.put("投資人資本.C", "100000"); // A＝1,000,000
        s.put("投資人1.姓名", "王小明");
        s.put("投資人1.統編", "A123456789");
        s.put("投資人1.證號註記", "0");
        s.put("投資人1.出生年度", "070");
        s.put("投資人1.其他投資", "600000");
        s.put("投資人1.現金股利", "120000");
        s.put("投資人1.房地所得", "20000");
        s.put("投資人2.姓名", "測試公司");
        s.put("投資人2.統編", "22099131");
        s.put("投資人2.證號註記", "4");
        s.put("投資人2.出生年度", "000");
        s.put("投資人2.其他投資", "400000");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        List<String[]> rows = tableRecords(result.content(), "130");
        assertEquals(4, rows.size()); // 01＋02＋03×2
        assertEquals("0000", rows.get(0)[2]);
        assertEquals("1000000", rows.get(0)[3]); // A 衍生
        assertEquals("0001", rows.get(1)[2]);
        assertEquals(7, rows.get(1).length);
        assertEquals("0002", rows.get(2)[2]);
        assertEquals(26, rows.get(2).length);
        assertEquals("600000", rows.get(2)[10]); // 投資額合計衍生
        assertEquals("100000", rows.get(2)[25]); // (5)-(22)
        assertEquals("0", rows.get(2)[23]); // 無票面註記非 Y 持有股份 0
        // 投資額合計≠A 拒絕；衍生欄覆寫拒絕；缺投資人拒絕
        Map<String, String> mismatch = new LinkedHashMap<>(s);
        mismatch.put("投資人2.其他投資", "399999");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(mismatch)));
        Map<String, String> derived = new LinkedHashMap<>(s);
        derived.put("投資人1.合計", "600000");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(derived)));
        Map<String, String> noInvestor = supplement();
        noInvestor.put("投資人情形", "一般");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(noInvestor)));
    }

    @Test
    @DisplayName("W: 05D 退稅同意（銀行/郵局固定代號、無退稅矛盾、帳號不回顯）")
    void refundConsent() {
        // 暫繳 300,000 使應退稅額 117＝100,000
        Map<String, String> bank = supplement();
        bank.put("稅額.62", "300000");
        bank.put("退稅註記", "1");
        bank.put("退稅金融機構類別", "B");
        bank.put("退稅金融機構代號", "004");
        bank.put("退稅帳號", "12345678901234");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(bank));
        List<String[]> rows = tableRecords(result.content(), "05D");
        assertEquals(1, rows.size());
        assertEquals(8, rows.get(0).length);
        assertEquals("B", rows.get(0)[4]);
        assertEquals("12345678901234", rows.get(0)[6]);
        // 05D 在 160 之後、110 之前（本夾具無 110，次表為檔尾）
        List<String> sequence = records(result.content()).stream()
                .map(r -> r[1]).distinct().toList();
        assertEquals("05D", sequence.get(sequence.size() - 1));
        // 郵局存簿：代號自動 700、帳號 14 位
        Map<String, String> post = supplement();
        post.put("稅額.62", "300000");
        post.put("退稅金融機構類別", "P");
        post.put("退稅存款類別", "H");
        post.put("退稅帳號", "00012345678901");
        var postResult = exporter.exportOfficial(book(0, 0, 0), supp(post));
        assertEquals("700", tableRecords(postResult.content(), "05D").get(0)[5]);
        // 無退稅填 05D 拒絕且不回顯帳號；郵局帳號位數錯誤拒絕不回顯
        Map<String, String> noRefund = supplement();
        noRefund.put("退稅金融機構類別", "B");
        noRefund.put("退稅帳號", "98765432109876");
        BusinessException e1 = assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(noRefund)));
        assertFalse(e1.getMessage().contains("98765432109876"));
        Map<String, String> badAccount = supplement();
        badAccount.put("稅額.62", "300000");
        badAccount.put("退稅金融機構類別", "P");
        badAccount.put("退稅存款類別", "J");
        badAccount.put("退稅帳號", "123456789");
        BusinessException e2 = assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(badAccount)));
        assertFalse(e2.getMessage().contains("123456789"));
    }

    @Test
    @DisplayName("W+AA: 120 C4 一致性（N 矛盾拒絕、一般兩卡自動帶資產負債、另採缺明細拒絕）")
    void shareTransfer() {
        Map<String, String> conflict = supplement();
        conflict.put("轉讓1.出讓人姓名", "王小明");
        BusinessException e0 = assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(conflict)));
        assertFalse(e0.getMessage().contains("王小明"));
        Map<String, String> s = supplement();
        s.put("是否需填C4", "Y");
        s.put("股東轉讓情形", "一般");
        s.put("股東發行代號", "Y");
        s.put("股東每股面額", "10");
        s.put("股東每股淨值", "20.5");
        s.put("股東已發行股數", "100000");
        s.put("轉讓1.出讓人姓名", "王小明");
        s.put("轉讓1.出讓人統編", "A123456789");
        s.put("轉讓1.出讓人註記", "0");
        s.put("轉讓1.受讓人姓名", "陳小華");
        s.put("轉讓1.受讓人統編", "B123456789");
        s.put("轉讓1.受讓人註記", "0");
        s.put("轉讓1.轉讓日期", "1140601");
        s.put("轉讓1.成交單價", "25.5");
        s.put("轉讓1.轉讓股數", "1000");
        s.put("轉讓1.成交總金額", "25500");
        s.put("轉讓1.轉讓原因", "1");
        s.put("轉讓1.證券交易稅", "76");
        s.put("轉讓1.財產交易", "N");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        List<String[]> rows = tableRecords(result.content(), "120");
        assertEquals(2, rows.size());
        assertEquals(10, rows.get(0).length);
        assertEquals("####", rows.get(0)[2]);
        assertEquals("2000000", rows.get(0)[6]); // 資產總額自 030-1000
        assertEquals("0", rows.get(0)[7]); // 負債總額自 030-2000
        assertEquals(21, rows.get(1).length);
        assertEquals("25.5", rows.get(1)[14]);
        // 120 為表號序最後
        List<String> sequence = records(result.content()).stream()
                .map(r -> r[1]).distinct().toList();
        assertEquals("120", sequence.get(sequence.size() - 1));
        // AA 批起另採須附明細產出 .A01，缺明細整份拒絕
        Map<String, String> separate = supplement();
        separate.put("是否需填C4", "Y");
        separate.put("股東轉讓情形", "另採媒申");
        separate.put("股東另採方式", "2");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficialMulti(book(0, 0, 0), supp(separate)));
        // 原因 6 缺其他原因拒絕；身分證字號不回顯於錯誤訊息
        Map<String, String> badReason = new LinkedHashMap<>(s);
        badReason.put("轉讓1.轉讓原因", "6");
        BusinessException e1 = assertThrows(BusinessException.class, () ->
                exporter.exportOfficial(book(0, 0, 0), supp(badReason)));
        assertFalse(e1.getMessage().contains("A123456789"));
        assertFalse(e1.getMessage().contains("王小明"));
    }

    @Test
    @DisplayName("W: 補充新鍵解析（投資人/轉讓序號鍵、表一表二鍵）與未知鍵拒絕")
    void supplementalWKeys() {
        var parsed = exporter.parseSupplementalText(
                "基本稅額免填=Y\n表一.10.憑單金額=1\n投資人1.姓名=王小明\n"
                        + "轉讓1.成交單價=10.5\n是否需填C4=N\n");
        assertEquals("Y", parsed.values().get("基本稅額免填"));
        assertThrows(BusinessException.class,
                () -> exporter.parseSupplementalText("投資人.姓名=王小明"));
        assertThrows(BusinessException.class,
                () -> exporter.parseSupplementalText("基本稅額x.02=1"));
    }
    // ------------------------------------------------------------------
    // X 批測試（09C/09D/B 系列/C1）
    // ------------------------------------------------------------------

    private void fillSeq(Map<String, String> s, String prefix, int from, int to,
                         String value) {
        for (int seq = from; seq <= to; seq++) {
            s.put(prefix + seq, value);
        }
    }

    private void fillRelatedParty(Map<String, String> s) {
        s.put("表四.10", "Y");
        s.put("表四.15", "N");
        s.put("表四.16", "N");
        s.put("關係人明細填寫", "Y");
        s.put("關係人彙總填寫", "Y");
        s.put("關係人交易明細填寫", "Y");
        // B10
        s.put("關係人負債.4", "Y");
        fillSeq(s, "關係人負債.", 5, 17, "1000000");
        s.put("關係人負債明細1.4", "關係企業甲");
        s.put("關係人負債明細1.5", "RELATED CO");
        s.put("關係人負債明細1.6", "TIN-FAKE-001");
        s.put("關係人負債明細1.7", "臺灣");
        s.put("關係人負債明細1.8", "TW");
        fillSeq(s, "關係人負債明細1.", 9, 33, "N");
        s.put("關係人負債明細1.9", "Y");
        fillSeq(s, "關係人負債明細1.", 34, 46, "500000");
        s.put("關係人負債明細1.47", "10000");
        s.put("關係人負債明細1.48", "0");
        // B20（表四序號 10=Y，第 1–7 題須勾選）
        s.put("關係人基本.4", "Y");
        s.put("關係人基本.5", "Y");
        fillSeq(s, "關係人基本.", 6, 8, "N");
        s.put("關係人基本.9", "N");
        s.put("關係人基本.11", "Y");
        fillSeq(s, "關係人基本.", 12, 14, "N");
        s.put("關係人基本.19", "N");
        // B30
        s.put("關係人1.5", "關係企業甲");
        s.put("關係人1.6", "RELATED CO");
        s.put("關係人1.7", "TIN-FAKE-001");
        s.put("關係人1.8", "臺灣");
        s.put("關係人1.9", "TW");
        s.put("關係人1.10", "批發業");
        s.put("關係人1.11", "1000");
        s.put("關係人1.12", "100000");
        s.put("關係人1.13", "60.00");
        s.put("關係人1.14", "100000");
        s.put("關係人1.15", "120000");
        fillSeq(s, "關係人1.", 17, 41, "N");
        s.put("關係人1.17", "Y");
        s.put("關係人1.42", "N");
        s.put("關係人1.43", "Y");
        // B40（每種交易金額欄皆 1000，合計衍生）
        for (int record = 1; record <= 6; record++) {
            for (int slot = 0; slot < 4; slot++) {
                int entry = (record - 1) * 4 + slot;
                if (entry >= 22) {
                    continue;
                }
                int base = 4 + slot * 6;
                fillSeq(s, "關係人彙總" + record + ".", base + 2, base + 5, "1000");
            }
        }
        s.put("關係人彙總調整.4", "5000");
        s.put("關係人彙總調整.5", "1000");
        // B50/B51
        s.put("關係人交易1.4", "0001");
        s.put("關係人交易1.5", "N");
        s.put("關係人交易1.6", "1140101");
        s.put("關係人交易1.7", "1141231");
        fillSeq(s, "關係人交易1.", 8, 22, "1000");
        for (int seq : List.of(23, 28, 33, 38, 43, 52, 57)) {
            s.put("關係人交易1." + seq, "A");
        }
        for (int seq : List.of(24, 25, 26, 27, 29, 30, 31, 32, 34, 35, 36, 37,
                39, 40, 41, 42, 44, 45, 46, 47, 48, 49, 50, 51, 53, 54, 55, 56)) {
            s.put("關係人交易1." + seq, "1000");
        }
        s.put("交易表頭.4", "Y");
        s.put("交易表頭.6", "Y");
    }

    @Test
    @DisplayName("X: 09C 外籍專業人士明細（16 欄）與宣告矛盾／個資不回顯")
    void foreignProfessionals() {
        Map<String, String> s = supplement();
        s.put("表三填寫", "Y");
        s.put("外籍1.4", "假外籍人士");
        s.put("外籍1.5", "FAKE123456");
        s.put("外籍1.6", "2");
        fillSeq(s, "外籍1.", 7, 15, "10000");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        List<String[]> rows = tableRecords(result.content(), "09C");
        assertEquals(1, rows.size());
        assertEquals(16, rows.get(0).length);
        assertEquals("0001", rows.get(0)[2]);
        // 09D 恆產出 18 欄
        List<String[]> disclosure = tableRecords(result.content(), "09D");
        assertEquals(1, disclosure.size());
        assertEquals(18, disclosure.get(0).length);
        assertEquals("Y", disclosure.get(0)[14]);
        assertEquals("Y", disclosure.get(0)[15]);
        assertEquals("N", disclosure.get(0)[17]);
        // 宣告免填與明細鍵矛盾
        Map<String, String> conflict = supplement();
        conflict.put("外籍1.4", "假外籍人士");
        var ex = assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(conflict)));
        assertFalse(ex.getMessage().contains("假外籍人士"));
        // 證號註記代號錯誤不回顯姓名／證號
        Map<String, String> bad = new LinkedHashMap<>(s);
        bad.put("外籍1.6", "9");
        ex = assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(bad)));
        assertFalse(ex.getMessage().contains("假外籍人士"));
        assertFalse(ex.getMessage().contains("FAKE123456"));
        // 缺必填金額拒絕（不視為 0）
        Map<String, String> missing = new LinkedHashMap<>(s);
        missing.remove("外籍1.13");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(missing)));
    }

    @Test
    @DisplayName("X: B1–B5 關係人／移轉訂價（逐卡欄數、B40 合計衍生、表號序）")
    void relatedParty() {
        Map<String, String> s = supplement();
        fillRelatedParty(s);
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        assertEquals(17, tableRecords(result.content(), "B10").get(0).length);
        assertEquals(48, tableRecords(result.content(), "B10").get(1).length);
        assertEquals("0002", tableRecords(result.content(), "B10").get(1)[2]);
        assertEquals(26, tableRecords(result.content(), "B20").get(0).length);
        List<String[]> b30 = tableRecords(result.content(), "B30");
        assertEquals(43, b30.get(0).length);
        assertEquals("0001", b30.get(0)[3]); // 關係人項號自動帶入
        List<String[]> b40 = tableRecords(result.content(), "B40");
        assertEquals(7, b40.size());
        assertEquals(27, b40.get(0).length);
        assertEquals(5, b40.get(6).length);
        assertEquals("0007", b40.get(6)[2]);
        // 第 6 筆：交易類型 7a/7b 與合計 9a（關係企業 11 種）/9b（以外 11 種）
        String[] last = b40.get(5);
        assertEquals("7", last[3]);
        assertEquals("a", last[4]);
        assertEquals("9", last[15]);
        assertEquals("a", last[16]);
        assertEquals("11000", last[17]);
        assertEquals("11000", last[20]);
        assertEquals("9", last[21]);
        assertEquals("b", last[22]);
        assertEquals("11000", last[23]);
        assertEquals(57, tableRecords(result.content(), "B50").get(0).length);
        assertEquals(7, tableRecords(result.content(), "B51").get(0).length);
        List<String> sequence = records(result.content()).stream()
                .map(r -> r[1]).distinct().toList();
        assertTrue(sequence.indexOf("09D") < sequence.indexOf("130"));
        assertTrue(sequence.indexOf("05D") == -1
                || sequence.indexOf("05D") < sequence.indexOf("B10"));
        assertTrue(sequence.indexOf("B51") < sequence.indexOf("110")
                || !sequence.contains("110"));
    }

    @Test
    @DisplayName("X: B 系列宣告矛盾／衍生覆寫／項號對應／個資不回顯拒絕")
    void relatedPartyRejections() {
        // 09D 序號 16=Y 與 B30 宣告矛盾
        Map<String, String> s = supplement();
        s.put("關係人明細填寫", "Y");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(s)));
        // B40 合計衍生欄人工輸入拒絕
        Map<String, String> derived = supplement();
        fillRelatedParty(derived);
        derived.put("關係人彙總6.18", "1");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(derived)));
        // B50 項號未對應 B30
        Map<String, String> item = supplement();
        fillRelatedParty(item);
        item.put("關係人交易1.4", "0002");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(item)));
        // B30 缺必填且錯誤不回顯關係人識別資料
        Map<String, String> missing = supplement();
        fillRelatedParty(missing);
        missing.remove("關係人1.6");
        var ex = assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(missing)));
        assertFalse(ex.getMessage().contains("TIN-FAKE-001"));
        assertFalse(ex.getMessage().contains("關係企業甲"));
        // 比率超過 100 拒絕
        Map<String, String> percent = supplement();
        fillRelatedParty(percent);
        percent.put("關係人1.13", "100.01");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(percent)));
        // 未知序號拒絕
        Map<String, String> unknown = supplement();
        fillRelatedParty(unknown);
        unknown.put("關係人1.99", "1");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(unknown)));
    }

    @Test
    @DisplayName("X: B6 跨國揭露＋B7 CFC（逐卡欄數、B70 合計卡序、條件必填）")
    void multinationalAndCfc() {
        Map<String, String> s = supplement();
        s.put("表四.15", "Y");
        s.put("表四.16", "N");
        s.put("表四.18", "Y");
        s.put("關係人明細填寫", "Y");
        s.put("跨國集團成員", "Y");
        s.put("跨國揭露填寫", "Y");
        // B20 最小（表四序號 18=Y 須填第 2 題）
        s.put("關係人基本.9", "Y");
        // B30 一筆供 CFC 項號對應
        s.put("關係人1.5", "低稅負關係企業");
        s.put("關係人1.6", "CFC CO");
        s.put("關係人1.7", "TIN-FAKE-002");
        s.put("關係人1.8", "低稅負地區");
        s.put("關係人1.9", "XX");
        s.put("關係人1.10", "投資業");
        s.put("關係人1.11", "600");
        s.put("關係人1.12", "600000");
        s.put("關係人1.13", "60.00");
        s.put("關係人1.14", "600000");
        s.put("關係人1.15", "700000");
        s.put("關係人1.16", "60.00");
        fillSeq(s, "關係人1.", 17, 41, "N");
        s.put("關係人1.42", "Y");
        s.put("關係人1.43", "Y");
        // B60/B61
        s.put("集團主檔.4", "Y");
        s.put("集團主檔.5", "1");
        s.put("集團主檔.6", "1");
        s.put("集團主檔.10", "Y");
        s.put("集團成員1.4", "集團成員甲");
        s.put("集團成員1.5", "臺灣");
        s.put("集團成員1.6", "TW");
        s.put("集團成員1.7", "TIN-FAKE-003");
        s.put("國別揭露.18", "Y");
        s.put("國別揭露.19", "2");
        s.put("國別揭露.20", "TWD");
        s.put("國別揭露.21", "1000000");
        s.put("國別揭露.22", "Y");
        s.put("國別成員1.4", "集團成員甲");
        s.put("國別成員1.5", "臺灣");
        s.put("國別成員1.6", "TW");
        s.put("國別成員1.7", "TIN-FAKE-003");
        // B70–B73
        s.put("CFC1.4", "0001");
        s.put("CFC1.6", "Y");
        s.put("CFC1.7", "假地址1號");
        s.put("CFC1.8", "Y");
        s.put("CFC1.9", "5");
        s.put("CFC1.10", "N");
        s.put("CFC1.12", "Y");
        s.put("CFC1.14", "N");
        s.put("CFC1.21", "1");
        fillSeq(s, "CFC1.", 22, 28, "0");
        s.put("CFC1.22", "1000000");
        s.put("CFC1.29", "N");
        s.put("CFC1.36", "0");
        s.put("CFC1.37", "60.00");
        s.put("CFC合計.4", "1000000");
        s.put("CFC虧損1.4", "0001");
        s.put("CFC虧損1.5", "110");
        s.put("CFC虧損1.7", "200000");
        s.put("CFC虧損1.8", "50000");
        s.put("CFC虧損1.9", "0");
        s.put("CFC虧損1.10", "100000");
        s.put("CFC獲配1.4", "0001");
        s.put("CFC獲配1.5", "300000");
        s.put("CFC獲配1.6", "10000");
        s.put("CFC收益1.4", "0001");
        s.put("CFC收益1.5", "110");
        fillSeq(s, "CFC收益1.", 6, 16, "0");
        s.put("CFC收益1.6", "500000");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        List<String[]> b60 = tableRecords(result.content(), "B60");
        assertEquals(2, b60.size());
        assertEquals(10, b60.get(0).length);
        assertEquals("0000", b60.get(0)[2]);
        assertEquals(7, b60.get(1).length);
        List<String[]> b61 = tableRecords(result.content(), "B61");
        assertEquals(26, b61.get(0).length);
        assertEquals(7, b61.get(1).length);
        List<String[]> b70 = tableRecords(result.content(), "B70");
        assertEquals(2, b70.size());
        assertEquals(37, b70.get(0).length);
        assertEquals("0001", b70.get(0)[2]);
        assertEquals(4, b70.get(1).length);
        assertEquals("0000", b70.get(1)[2]); // 合計卡在明細之後（官方目錄序）
        assertEquals(10, tableRecords(result.content(), "B71").get(0).length);
        assertEquals(6, tableRecords(result.content(), "B72").get(0).length);
        assertEquals(16, tableRecords(result.content(), "B73").get(0).length);
        // B71 盈餘／虧損同時填寫拒絕
        Map<String, String> both = new LinkedHashMap<>(s);
        both.put("CFC虧損1.6", "1");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(both)));
        // 表四序號 18=N 與 CFC 明細矛盾
        Map<String, String> conflict = supplement();
        conflict.put("CFC1.4", "0001");
        var ex = assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(conflict)));
        assertFalse(ex.getMessage().contains("TIN-FAKE"));
    }

    @Test
    @DisplayName("X: C1 房地合一 C10/C11/C12/C20（欄數、交易所得衍生）")
    void realEstate() {
        Map<String, String> s = supplement();
        s.put("房地合一適用", "Y");
        s.put("房地44填寫", "Y");
        s.put("房地245填寫", "Y");
        fillSeq(s, "房地合計.", 4, 9, "0");
        s.put("房地合計.4", "100000");
        // C11 房屋及其坐落基地
        s.put("房地441.4", "1");
        s.put("房地441.5", "1");
        s.put("房地441.6", "0");
        s.put("房地441.7", "A");
        s.put("房地441.8", "中正區");
        s.put("房地441.9", "測試");
        s.put("房地441.11", "0001");
        s.put("房地441.12", "0000");
        s.put("房地441.13", "1");
        s.put("房地441.14", "2");
        s.put("房地441.15", "1100101");
        s.put("房地441.16", "TAX123");
        s.put("房地441.20", "臺北市中正區測試路1號");
        s.put("房地441.21", "1");
        s.put("房地441.22", "2");
        s.put("房地441.23", "1100101");
        s.put("房地441.40", "1140601");
        s.put("房地441.41", "10000000");
        s.put("房地441.42", "6000000");
        s.put("房地441.43", "500000");
        s.put("房地441.45", "1000000");
        // C11 股份或出資額＋C12 表五
        s.put("房地442.4", "2");
        s.put("房地442.6", "4");
        s.put("房地442.29", "0001");
        s.put("房地442.30", "被投資公司");
        s.put("房地442.32", "TW");
        s.put("房地442.33", "12345678");
        s.put("房地442.34", "60.00");
        s.put("房地442.35", "8000000");
        s.put("房地442.36", "10000000");
        s.put("房地442.39", "1100101");
        s.put("房地442.40", "1140701");
        s.put("房地442.41", "5000000");
        s.put("房地442.42", "3000000");
        s.put("房地442.43", "100000");
        s.put("房地442.45", "0");
        s.put("房地表五1.4", "0001");
        s.put("房地表五1.5", "1");
        s.put("房地表五1.6", "A");
        s.put("房地表五1.7", "中正區");
        // C20
        s.put("房地2451.4", "3");
        s.put("房地2451.5", "A");
        s.put("房地2451.6", "中正區");
        s.put("房地2451.7", "測試");
        s.put("房地2451.8", "一");
        s.put("房地2451.9", "0001");
        s.put("房地2451.10", "0000");
        s.put("房地2451.11", "1");
        s.put("房地2451.12", "2");
        s.put("房地2451.13", "TAX123");
        s.put("房地2451.14", "測試");
        s.put("房地2451.15", "一");
        s.put("房地2451.16", "0001");
        s.put("房地2451.17", "臺北市中正區測試路1號");
        s.put("房地2451.18", "1");
        s.put("房地2451.19", "2");
        s.put("房地2451.20", "1140601");
        s.put("房地2451.21", "1100101");
        s.put("房地2451.22", "1100101");
        s.put("房地2451.23", "8000000");
        s.put("房地2451.24", "5000000");
        s.put("房地2451.25", "200000");
        s.put("房地2451.27", "500000");
        s.put("房地2451.28", "500000");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        assertEquals(9, tableRecords(result.content(), "C10").get(0).length);
        List<String[]> c11 = tableRecords(result.content(), "C11");
        assertEquals(47, c11.get(0).length);
        assertEquals("3500000", c11.get(0)[43]);
        assertEquals("1900000", c11.get(1)[43]);
        assertEquals(20, tableRecords(result.content(), "C12").get(0).length);
        List<String[]> c20 = tableRecords(result.content(), "C20");
        assertEquals(30, c20.get(0).length);
        assertEquals("2800000", c20.get(0)[25]);
        // 衍生欄人工輸入拒絕
        Map<String, String> derived = new LinkedHashMap<>(s);
        derived.put("房地441.44", "1");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(derived)));
        // C12 序號未對應拒絕且不回顯地址
        Map<String, String> mismatch = new LinkedHashMap<>(s);
        mismatch.put("房地表五1.4", "0002");
        var ex = assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(mismatch)));
        assertFalse(ex.getMessage().contains("測試路"));
        // 適用註記 N 與宣告矛盾
        Map<String, String> conflict = supplement();
        conflict.put("房地44填寫", "Y");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(conflict)));
    }

    @Test
    @DisplayName("X: 補充新鍵解析（宣告／序號鍵）與未知鍵拒絕")
    void supplementalXKeys() {
        var parsed = exporter.parseSupplementalText(
                "表三填寫=N\n表四.15=Y\n表四.16=Y\n表四.18=N\n"
                        + "關係人明細填寫=N\n關係人彙總填寫=N\n"
                        + "關係人交易明細填寫=N\n跨國揭露填寫=N\n"
                        + "房地44填寫=N\n房地245填寫=N\n"
                        + "外籍1.4=假外籍人士\n關係人1.5=關係企業甲\n"
                        + "CFC1.4=0001\n房地441.4=1\n");
        assertEquals("Y", parsed.values().get("表四.15"));
        assertThrows(BusinessException.class,
                () -> exporter.parseSupplementalText("關係人.5=關係企業甲"));
        assertThrows(BusinessException.class,
                () -> exporter.parseSupplementalText("表五填寫=Y"));
    }


    // ------------------------------------------------------------------
    // Y 批測試（租稅減免前段 A1–A13）
    // ------------------------------------------------------------------

    private List<String[]> reliefRows(String content, String table) {
        return records(content).stream()
                .filter(r -> table.equals(r[1])).toList();
    }

    @Test
    @DisplayName("Y: 都更抵減 A11/A12＋通報單 A20/A81/AA2（共用 builder、未用組空白、租減接本稅後）")
    void reliefUrbanRenewalAndNotices() {
        Map<String, String> s = supplement();
        s.put("租減A1填寫", "Y");
        s.put("租減A11明細1.5", "測試都更地區");
        for (int seq = 6; seq <= 10; seq++) {
            s.put("租減A11明細1." + seq, "1140101");
        }
        s.put("租減A11明細1.11", "測都更字第1號");
        fillSeq(s, "租減A11明細1.", 12, 18, "10000");
        s.put("租減A11明細1.19", "20.00");
        fillSeq(s, "租減A11明細1.", 20, 23, "5000");
        fillSeq(s, "租減A12.", 5, 9, "1000");
        fillSeq(s, "租減A12.", 11, 15, "2000");
        fillSeq(s, "租減A12.", 17, 21, "3000");
        s.put("租減A20填寫", "Y");
        s.put("租減A20明細1.4", "0711");
        s.put("租減A20明細1.5", "C");
        s.put("租減A20明細1.6", "7000");
        s.put("租減A20明細1.7", "0711");
        s.put("租減A20明細1.8", "D");
        s.put("租減A20明細1.9", "3000");
        s.put("租減A81填寫", "Y");
        s.put("租減A81明細1.4", "3700");
        s.put("租減A81明細1.5", "C");
        s.put("租減A81明細1.6", "8000");
        s.put("租減AA2填寫", "Y");
        s.put("租減AA2明細1.4", "1000");
        s.put("租減AA2明細1.5", "E");
        s.put("租減AA2明細1.6", "9000");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        assertEquals(87 + 5, result.recordCount());
        List<String[]> rows = records(result.content());
        // 租減表接在本稅表之後、依租減目錄序（推定口徑）
        assertEquals(List.of("A11", "A12", "A20", "A81", "AA2"),
                rows.subList(87, rows.size()).stream().map(r -> r[1]).toList());
        assertEquals(23, reliefRows(result.content(), "A11").get(0).length);
        assertEquals("001", reliefRows(result.content(), "A11").get(0)[3]);
        assertEquals(21, reliefRows(result.content(), "A12").get(0).length);
        assertEquals("1", reliefRows(result.content(), "A12").get(0)[3]);
        assertEquals("2", reliefRows(result.content(), "A12").get(0)[9]);
        assertEquals("3", reliefRows(result.content(), "A12").get(0)[15]);
        String[] notice = reliefRows(result.content(), "A20").get(0);
        assertEquals(42, notice.length);
        assertEquals("0711", notice[3]);
        assertEquals("", notice[9]); // 未用尾組空白（推定口徑）
        assertEquals("E", reliefRows(result.content(), "AA2").get(0)[4]);
    }

    @Test
    @DisplayName("Y: 各年度投資抵減 A31/A33（法條對照、A33 勾稽 010-95/160-24）")
    void reliefAnnualCredit() {
        Map<String, String> s = supplement();
        s.put("租減A3填寫", "Y");
        s.put("租減A31明細1.4", "1");
        s.put("租減A31明細1.5", "1000");
        s.put("租減A31明細1.6", "1");
        fillSeq(s, "租減A31明細1.", 7, 11, "10000");
        s.put("租減A31明細1.12", "3");
        fillSeq(s, "租減A31明細1.", 13, 17, "4000");
        s.put("租減A33.4", "30000");
        s.put("租減A33.5", "2000");
        s.put("稅額.95", "30000");
        s.put("未分配.24", "2000");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        assertEquals(17, reliefRows(result.content(), "A31").get(0).length);
        assertEquals(5, reliefRows(result.content(), "A33").get(0).length);
        assertEquals("30000", reliefRows(result.content(), "A33").get(0)[3]);
        // A33 與 010 第 95 欄不一致拒絕
        Map<String, String> mismatch = new LinkedHashMap<>(s);
        mismatch.put("稅額.95", "29999");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(mismatch)));
        // 適用法條不在官方表一列示代號拒絕
        Map<String, String> badLaw = new LinkedHashMap<>(s);
        badLaw.put("租減A31明細1.5", "9999");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(badLaw)));
    }

    @Test
    @DisplayName("Y: 合併分割收購 A41-A44/A61/A62/A64（衍生、成對成套、A64 十一筆年度列）")
    void reliefMerger() {
        Map<String, String> s = supplement();
        s.put("租減A4填寫", "Y");
        s.put("租減A41明細1.4", "01");
        s.put("租減A41明細1.6", "消滅公司甲");
        s.put("租減A41明細1.7", "12345678");
        s.put("租減A41明細1.8", "1140101");
        s.put("租減A41明細1.9", "1");
        s.put("租減A42明細1.4", "01");
        s.put("租減A42明細1.6", "1");
        s.put("租減A42明細1.7", "4222");
        s.put("租減A42明細1.8", "1000");
        fillSeq(s, "租減A42明細1.", 10, 14, "1000");
        fillSeq(s, "租減A42明細1.", 16, 20, "2000");
        fillSeq(s, "租減A42明細1.", 22, 26, "3000");
        fillSeq(s, "租減A42明細1.", 28, 32, "4000");
        s.put("租減A42明細1.33", "50000");
        s.put("租減A43.5", "100000");
        s.put("租減A43.6", "30000");
        s.put("租減A43.7", "40000");
        s.put("租減A43.8", "10000");
        s.put("租減A43.10", "20000");
        s.put("租減A43.11", "50000");
        s.put("租減A43.12", "10000");
        s.put("租減A43.13", "20000");
        s.put("租減A43.14", "5000");
        s.put("租減A43.16", "5000");
        s.put("租減A44.5", "10000");
        s.put("租減A44.6", "5000");
        s.put("租減A44.7", "1000");
        s.put("租減A44.8", "2000");
        s.put("租減A44.9", "3000");
        s.put("租減A44.10", "30000");
        s.put("租減A44.11", "10000");
        s.put("租減A44.12", "4000");
        s.put("租減A44.13", "5000");
        s.put("租減A44.14", "6000");
        s.put("租減A61明細1.4", "1");
        s.put("租減A61明細1.5", "01");
        s.put("租減A61明細1.6", "1");
        s.put("租減A61明細1.7", "1000000");
        s.put("租減A61明細1.8", "1140101");
        s.put("租減A62明細1.4", "1");
        s.put("租減A62明細1.5", "01");
        s.put("租減A62明細1.6", "1");
        s.put("租減A62明細1.7", "01");
        s.put("租減A62明細1.8", "400000");
        s.put("租減A62明細1.9", "40.00");
        s.put("租減A62明細1.10", "0");
        s.put("租減A62明細1.11", "0");
        s.put("租減A62明細1.12", "1140101");
        for (int row = 1; row <= 11; row++) {
            String prefix = "租減A64明細" + row + ".";
            s.put(prefix + "4", "1");
            s.put(prefix + "5", "01");
            s.put(prefix + "6", "1");
            s.put(prefix + "7", "01");
            s.put(prefix + "8", String.format("%03d", 115 - row));
            s.put(prefix + "9", "100000");
            s.put(prefix + "10", "40000");
            s.put(prefix + "11", row <= 2 ? "0" : "10000");
            s.put(prefix + "12", row == 1 ? "0" : "5000");
        }
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        assertEquals(33, reliefRows(result.content(), "A42").get(0).length);
        assertEquals("1", reliefRows(result.content(), "A42").get(0)[8]);
        String[] a43 = reliefRows(result.content(), "A43").get(0);
        assertEquals("60000", a43[8]); // 序號 9 = (1)-(2) 衍生
        assertEquals("30000", a43[14]); // 序號 15 衍生
        List<String[]> a64 = reliefRows(result.content(), "A64");
        assertEquals(11, a64.size());
        assertEquals("0001", a64.get(0)[2]);
        assertEquals("0011", a64.get(10)[2]);
        assertEquals("0", a64.get(0)[13]); // 申報年度列 I2 填 0（官方備註）
        assertEquals("15000", a64.get(2)[12]); // H2=F2+G2 衍生
        assertEquals("25000", a64.get(2)[13]); // I2=E2-H2 衍生
        assertEquals("01", reliefRows(result.content(), "A61").get(0)[4]);
    }

    @Test
    @DisplayName("Y: 讓與分割免稅 AP1-AP9（公式衍生、合計列、股東明細）")
    void reliefTransfer() {
        Map<String, String> s = supplement();
        s.put("租減A7填寫", "Y");
        s.put("租減AP1明細1.4", "01");
        s.put("租減AP1明細1.5", "1");
        s.put("租減AP1明細1.6", "受讓公司乙");
        s.put("租減AP1明細1.7", "87654321");
        s.put("租減AP1明細1.8", "1140101");
        s.put("租減AP2.4", "測試營業項目");
        fillSeq(s, "租減AP2.", 5, 7, "600000");
        fillSeq(s, "租減AP2.", 8, 10, "1000000");
        fillSeq(s, "租減AP2.", 11, 13, "60.00");
        s.put("租減AP2.14", "500000");
        s.put("租減AP2.15", "300000");
        s.put("租減AP3明細1.4", "測試財產");
        s.put("租減AP3明細1.5", "200000");
        s.put("租減AP3明細1.6", "50000");
        s.put("租減AP4.4", "200000");
        s.put("租減AP4.5", "50000");
        s.put("租減AP4.7", "1000000");
        s.put("租減AP4.8", "15.00");
        s.put("租減AP4.9", "250000");
        s.put("租減AP4.11", "300000");
        s.put("租減AP4.12", "0");
        s.put("租減AP5明細1.4", "01");
        s.put("租減AP5明細1.5", "10000");
        s.put("租減AP5明細1.6", "600000");
        s.put("租減AP5明細1.7", "750000");
        s.put("租減AP5明細1.8", "80.00");
        s.put("租減AP5明細1.9", "300000");
        s.put("租減AP6明細1.5", "假股東甲");
        s.put("租減AP6明細1.6", "A123456789");
        s.put("租減AP6明細1.7", "0");
        s.put("租減AP6明細1.8", "0700101");
        s.put("租減AP6明細1.9", "臺北市測試路9號");
        s.put("租減AP6明細1.10", "10000");
        s.put("租減AP6明細1.11", "60.0");
        for (int row = 1; row <= 3; row++) {
            String prefix = "租減AP7明細" + row + ".";
            s.put(prefix + "4", "01");
            s.put(prefix + "10", "5000");
            s.put(prefix + "11", "300000");
            s.put(prefix + "12", "80.00");
        }
        s.put("租減AP7明細1.5", "存貨");
        s.put("租減AP7明細1.6", "100000");
        s.put("租減AP7明細1.7", "120000");
        s.put("租減AP7明細2.5", "設備");
        s.put("租減AP7明細2.6", "200000");
        s.put("租減AP7明細2.7", "180000");
        s.put("租減AP7明細3.5", "合計");
        s.put("租減AP7明細3.6", "300000");
        s.put("租減AP7明細3.7", "300000");
        s.put("租減AP8明細1.4", "01");
        s.put("租減AP8明細1.5", "0");
        s.put("租減AP9明細1.4", "01");
        s.put("租減AP9明細1.6", "假股東乙");
        s.put("租減AP9明細1.7", "B123456789");
        s.put("租減AP9明細1.8", "0");
        s.put("租減AP9明細1.9", "0700101");
        s.put("租減AP9明細1.10", "臺北市測試路10號");
        s.put("租減AP9明細1.11", "5000");
        s.put("租減AP9明細1.12", "60.0");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        assertEquals("200000",
                reliefRows(result.content(), "AP2").get(0)[15]);
        assertEquals("150000",
                reliefRows(result.content(), "AP3").get(0)[6]);
        assertEquals("100000",
                reliefRows(result.content(), "AP4").get(0)[9]);
        assertEquals("1", reliefRows(result.content(), "AP6").get(0)[3]);
        assertEquals("2", reliefRows(result.content(), "AP9").get(0)[4]);
        assertEquals("0", reliefRows(result.content(), "AP7").get(2)[7]);
        // AP2 比例未大於 50 拒絕（官方備註）
        Map<String, String> badRatio = new LinkedHashMap<>(s);
        badRatio.put("租減AP2.11", "50.00");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(badRatio)));
    }

    @Test
    @DisplayName("Y: 觀光 AB1＋縮短耐用年數 AC1＋設備技術 AD1/AD2（公式衍生）")
    void reliefTourismAcceleratedEquipment() {
        Map<String, String> s = supplement();
        s.put("租減AB1填寫", "Y");
        fillSeq(s, "租減AB1卡1.", 4, 21, "10000");
        fillSeq(s, "租減AB1卡2.", 5, 9, "1000");
        fillSeq(s, "租減AB1卡2.", 11, 15, "2000");
        fillSeq(s, "租減AB1卡2.", 17, 21, "3000");
        fillSeq(s, "租減AB1卡2.", 23, 27, "4000");
        s.put("租減AC1填寫", "Y");
        s.put("租減AC1明細1.4", "6");
        s.put("租減AC1明細1.5", "3");
        s.put("租減AC1明細1.6", "1");
        s.put("租減AC1明細1.7", "測試設備");
        s.put("租減AC1明細1.8", "1140101");
        s.put("租減AC1明細1.9", "測字第1號");
        s.put("租減AC1明細1.10", "台");
        s.put("租減AC1明細1.11", "1");
        s.put("租減AC1明細1.12", "1140101");
        s.put("租減AC1明細1.13", "1000000");
        s.put("租減AC1明細1.14", "100000");
        s.put("租減AC1明細1.16", "10");
        s.put("租減AC1明細1.17", "90000");
        s.put("租減AC1明細1.18", "5");
        s.put("租減AC1明細1.19", "180000");
        s.put("租減AC1明細1.21", "0");
        s.put("租減AD填寫", "Y");
        s.put("租減AD1明細1.4", "3700");
        s.put("租減AD1明細1.5", "1");
        s.put("租減AD1明細1.6", "測試機器");
        s.put("租減AD1明細1.7", "1");
        s.put("租減AD1明細1.8", "台");
        for (int seq = 9; seq <= 12; seq++) {
            s.put("租減AD1明細1." + seq, "1140101");
        }
        s.put("租減AD1明細1.13", "測字第2號");
        s.put("租減AD1明細1.14", "1");
        s.put("租減AD1明細1.15", "1000000");
        s.put("租減AD1明細1.16", "10.00");
        s.put("租減AD1明細1.17", "100000");
        s.put("租減AD1明細1.18", "20000");
        s.put("租減AD1明細1.19", "30000");
        s.put("租減AD1明細1.20", "0");
        s.put("租減AD1明細1.22", "114");
        s.put("租減AD1明細1.23", "118");
        s.put("租減AD2明細1.4", "3700");
        fillSeq(s, "租減AD2明細1.", 6, 10, "100000");
        fillSeq(s, "租減AD2明細1.", 12, 16, "20000");
        fillSeq(s, "租減AD2明細1.", 18, 22, "30000");
        fillSeq(s, "租減AD2明細1.", 24, 28, "50000");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        List<String[]> ab1 = reliefRows(result.content(), "AB1");
        assertEquals(2, ab1.size());
        assertEquals("0001", ab1.get(0)[2]);
        assertEquals("0002", ab1.get(1)[2]);
        assertEquals(21, ab1.get(0).length);
        assertEquals(27, ab1.get(1).length);
        String[] ac1 = reliefRows(result.content(), "AC1").get(0);
        assertEquals(25, ac1.length);
        assertEquals("900000", ac1[14]); // (A-B) 衍生
        assertEquals("90000", ac1[19]); // (D)-(C) 衍生
        assertEquals("180000", ac1[21]); // F=E+D 衍生
        assertEquals("820000", ac1[23]); // G=A-F 衍生
        assertEquals("50000",
                reliefRows(result.content(), "AD1").get(0)[20]); // Q 衍生
        assertEquals(28, reliefRows(result.content(), "AD2").get(0).length);
    }

    @Test
    @DisplayName("Y: 宣告矛盾／缺鍵／衍生覆寫／通報組別／非整元拒絕")
    void reliefRejections() {
        // 宣告免填但有明細鍵
        Map<String, String> exemptWithDetail = supplement();
        exemptWithDetail.put("租減A81明細1.4", "3700");
        assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                book(0, 0, 0), supp(exemptWithDetail)));
        // 宣告應填但缺明細
        Map<String, String> declaredNoDetail = supplement();
        declaredNoDetail.put("租減AC1填寫", "Y");
        assertThrows(BusinessException.class, () -> exporter.exportOfficial(
                book(0, 0, 0), supp(declaredNoDetail)));
        // 缺宣告鍵（既有補充文字缺新鍵被拒，比照 X 批）
        Map<String, String> missingDeclaration = supplement();
        missingDeclaration.remove("租減A1填寫");
        var ex = assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0),
                        supp(missingDeclaration)));
        assertTrue(ex.getMessage().contains("租減A1填寫"));
        // 衍生欄人工覆寫（A12 項次別）
        Map<String, String> override = supplement();
        override.put("租減A1填寫", "Y");
        override.put("租減A12.4", "1");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(override)));
        // 通報單組別跳號
        Map<String, String> gap = supplement();
        gap.put("租減A82填寫", "Y");
        gap.put("租減A82明細1.7", "7000");
        gap.put("租減A82明細1.8", "C");
        gap.put("租減A82明細1.9", "1000");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(gap)));
        // 通報單（條文代號，金額類別）重複
        Map<String, String> duplicate = supplement();
        duplicate.put("租減A82填寫", "Y");
        duplicate.put("租減A82明細1.4", "7000");
        duplicate.put("租減A82明細1.5", "C");
        duplicate.put("租減A82明細1.6", "1000");
        duplicate.put("租減A82明細1.7", "7000");
        duplicate.put("租減A82明細1.8", "C");
        duplicate.put("租減A82明細1.9", "2000");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(duplicate)));
        // A20 條文代號不在官方六碼內
        Map<String, String> badCode = supplement();
        badCode.put("租減A20填寫", "Y");
        badCode.put("租減A20明細1.4", "9999");
        badCode.put("租減A20明細1.5", "C");
        badCode.put("租減A20明細1.6", "1000");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(badCode)));
        // 非整元金額
        Map<String, String> fractional = supplement();
        fractional.put("租減A81填寫", "Y");
        fractional.put("租減A81明細1.4", "3700");
        fractional.put("租減A81明細1.5", "C");
        fractional.put("租減A81明細1.6", "1000.5");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(fractional)));
        // 未知序號
        Map<String, String> unknownSeq = supplement();
        unknownSeq.put("租減A81填寫", "Y");
        unknownSeq.put("租減A81明細1.99", "1");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(unknownSeq)));
    }

    @Test
    @DisplayName("Y: 股東識別資料錯誤不回顯（假資料）")
    void reliefPersonalDataNotEchoed() {
        Map<String, String> s = supplement();
        s.put("租減A7填寫", "Y");
        s.put("租減AP1明細1.4", "01");
        s.put("租減AP1明細1.5", "1");
        s.put("租減AP1明細1.6", "受讓公司乙");
        s.put("租減AP1明細1.7", "87654321");
        s.put("租減AP1明細1.8", "1140101");
        s.put("租減AP6明細1.5", "假股東丙");
        s.put("租減AP6明細1.6", "C123456789");
        s.put("租減AP6明細1.7", "0");
        s.put("租減AP6明細1.8", "0700101");
        s.put("租減AP6明細1.9", "臺北市假地址路99號");
        // 缺序號 10 分配股份數觸發拒絕
        var ex = assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(s)));
        assertFalse(ex.getMessage().contains("假股東丙"));
        assertFalse(ex.getMessage().contains("C123456789"));
        assertFalse(ex.getMessage().contains("假地址"));
    }

    @Test
    @DisplayName("Y: 補充新鍵解析（宣告／序號鍵）與未知鍵拒絕")
    void supplementalYKeys() {
        var parsed = exporter.parseSupplementalText(
                "租減A1填寫=N\n租減A20填寫=N\n租減AD填寫=Y\n"
                        + "租減A11明細1.5=測試地區\n租減A12.5=1000\n"
                        + "租減AB1卡1.4=10000\n租減AB1卡2.5=1000\n"
                        + "租減AA2明細1.4=1000\n");
        assertEquals("Y", parsed.values().get("租減AD填寫"));
        // Z 批起租減A14填寫為已知宣告鍵（Y 批未知鍵斷言更新）
        assertEquals("N", exporter.parseSupplementalText("租減A14填寫=N")
                .values().get("租減A14填寫"));
        assertThrows(BusinessException.class,
                () -> exporter.parseSupplementalText("租減A11.5=測試地區"));
    }


    // ------------------------------------------------------------------
    // Z 批測試（租稅減免後段 A14 起）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Z: A14 頁 AW1 兩卡＋AW2 宣告應填產出（流水號 0001／0002 起）")
    void reliefZA14() {
        Map<String, String> s = supplement();
        s.put("租減A14填寫", "Y");
        s.put("租減AW1卡1.4", "1");
        s.put("租減AW1卡1.5", "其他機關");
        s.put("租減AW1卡1.6", "1");
        s.put("租減AW1卡2明細1.4", "114");
        s.put("租減AW1卡2明細1.5", "1");
        s.put("租減AW1卡2明細1.6", "100000");
        s.put("租減AW1卡2明細1.7", "0");
        s.put("租減AW1卡2明細1.8", "100000");
        s.put("租減AW2卡3明細1.4", "智慧機械設備");
        s.put("租減AW2卡3明細1.5", "1");
        s.put("租減AW2卡3明細1.10", "1");
        s.put("租減AW2卡3明細1.11", "1140601");
        s.put("租減AW2卡3明細1.12", "2");
        s.put("租減AW2卡3明細1.13", "500000");
        s.put("租減AW2卡3明細1.14", "臺北市測試廠");
        s.put("租減AW2卡3明細1.15", "1000000");
        s.put("租減AW2卡3明細1.16", "1140101");
        s.put("租減AW2卡3明細1.17", "0");
        var result = exporter.exportOfficial(book(0, 0, 0), supp(s));
        List<String[]> aw1 = records(result.content()).stream()
                .filter(r -> "AW1".equals(r[1])).toList();
        assertEquals(2, aw1.size());
        assertEquals("0001", aw1.get(0)[2]);
        assertEquals("0002", aw1.get(1)[2]);
        assertEquals(8, aw1.get(0).length);
        List<String[]> aw2 = records(result.content()).stream()
                .filter(r -> "AW2".equals(r[1])).toList();
        assertEquals(1, aw2.size());
        assertEquals(17, aw2.get(0).length);
    }

    @Test
    @DisplayName("Z: 宣告免填有明細鍵／應填缺明細／未知序號／代號超限整份拒絕")
    void reliefZRejections() {
        Map<String, String> contradiction = supplement();
        contradiction.put("租減AW1卡1.4", "1");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(contradiction)));
        Map<String, String> missing = supplement();
        missing.put("租減A16填寫", "Y");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(missing)));
        Map<String, String> unknownSeq = supplement();
        unknownSeq.put("租減A16填寫", "Y");
        unknownSeq.put("租減AG1卡1明細1.99", "1");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(unknownSeq)));
        Map<String, String> badCode = supplement();
        badCode.put("租減A14填寫", "Y");
        badCode.put("租減AW1卡1.4", "9");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(badCode)));
        // AT4 官方應有 25 筆，筆數不符拒絕（先填 AT3 單筆必填）
        Map<String, String> at4 = supplement();
        at4.put("租減A28填寫", "Y");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(at4)));
    }

    @Test
    @DisplayName("Z: A29 AV1 合夥人個資錯誤訊息不回顯")
    void reliefZPersonalDataNotEchoed() {
        Map<String, String> s = supplement();
        s.put("租減A29填寫", "Y");
        // AV1 02 卡明細含合夥人識別資料，缺必填觸發拒絕
        s.put("租減AV1卡2明細1.4", "假合夥人丁");
        s.put("租減AV1卡2明細1.5", "D123456789");
        var ex = assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(s)));
        assertFalse(ex.getMessage().contains("假合夥人丁"));
        assertFalse(ex.getMessage().contains("D123456789"));
    }

    @Test
    @DisplayName("Z: 補充新鍵解析（宣告／卡序號鍵）與未知鍵拒絕")
    void supplementalZKeys() {
        var parsed = exporter.parseSupplementalText(
                "租減A14填寫=Y\n租減A20頁填寫=N\n"
                        + "租減AW1卡1.4=1\n租減AW2卡3明細1.4=設備\n"
                        + "租減ASA8卡8.4=1000\n");
        assertEquals("Y", parsed.values().get("租減A14填寫"));
        assertThrows(BusinessException.class,
                () -> exporter.parseSupplementalText("租減A26填寫=N"));
        assertThrows(BusinessException.class,
                () -> exporter.parseSupplementalText("租減AW1.4=1"));
    }


    // ------------------------------------------------------------------
    // AA 批測試（另採媒申七檔、三態宣告、遞送單、多檔寫入）
    // ------------------------------------------------------------------

    private void fillInvestorsDetail(Map<String, String> s) {
        s.put("投資人資本.B", "900000");
        s.put("投資人資本.C", "100000");
        s.put("投資人1.姓名", "王小明");
        s.put("投資人1.統編", "A123456789");
        s.put("投資人1.證號註記", "0");
        s.put("投資人1.出生年度", "070");
        s.put("投資人1.其他投資", "600000");
        s.put("投資人1.現金股利", "120000");
        s.put("投資人1.房地所得", "20000");
        s.put("投資人2.姓名", "測試公司");
        s.put("投資人2.統編", "22099131");
        s.put("投資人2.證號註記", "4");
        s.put("投資人2.出生年度", "000");
        s.put("投資人2.其他投資", "400000");
    }

    private void fillShareTransferDetail(Map<String, String> s) {
        s.put("股東發行代號", "Y");
        s.put("股東每股面額", "10");
        s.put("股東每股淨值", "20.5");
        s.put("股東已發行股數", "100000");
        s.put("轉讓1.出讓人姓名", "王小明");
        s.put("轉讓1.出讓人統編", "A123456789");
        s.put("轉讓1.出讓人註記", "0");
        s.put("轉讓1.受讓人姓名", "陳小華");
        s.put("轉讓1.受讓人統編", "B123456789");
        s.put("轉讓1.受讓人註記", "0");
        s.put("轉讓1.轉讓日期", "1140601");
        s.put("轉讓1.成交單價", "25.5");
        s.put("轉讓1.轉讓股數", "1000");
        s.put("轉讓1.成交總金額", "25500");
        s.put("轉讓1.轉讓原因", "1");
        s.put("轉讓1.證券交易稅", "76");
        s.put("轉讓1.財產交易", "N");
    }

    private void fillEquipmentDetail(Map<String, String> s) {
        s.put("租減AD1明細1.4", "3700");
        s.put("租減AD1明細1.5", "1");
        s.put("租減AD1明細1.6", "測試機器");
        s.put("租減AD1明細1.7", "1");
        s.put("租減AD1明細1.8", "台");
        for (int seq = 9; seq <= 12; seq++) {
            s.put("租減AD1明細1." + seq, "1140101");
        }
        s.put("租減AD1明細1.13", "測字第2號");
        s.put("租減AD1明細1.14", "1");
        s.put("租減AD1明細1.15", "1000000");
        s.put("租減AD1明細1.16", "10.00");
        s.put("租減AD1明細1.17", "100000");
        s.put("租減AD1明細1.18", "20000");
        s.put("租減AD1明細1.19", "30000");
        s.put("租減AD1明細1.20", "0");
        s.put("租減AD1明細1.22", "114");
        s.put("租減AD1明細1.23", "118");
        s.put("租減AD2明細1.4", "3700");
        fillSeq(s, "租減AD2明細1.", 6, 10, "100000");
        fillSeq(s, "租減AD2明細1.", 12, 16, "20000");
        fillSeq(s, "租減AD2明細1.", 18, 22, "30000");
        fillSeq(s, "租減AD2明細1.", 24, 28, "50000");
    }

    private void fillSalaryDetail(Map<String, String> s) {
        s.put("租減AO3卡1.4", "1");
        s.put("租減AO3卡1.5", "1000000");
        s.put("租減AO3卡1.6", "Y");
        s.put("租減AO3卡1.7", "Y");
        s.put("租減AO3卡1.8", "0");
        s.put("租減AO3卡1.9", "50000");
        fillSeq(s, "租減AO3卡2.", 4, 51, "1");
        s.put("租減AO4卡3明細1.4", "假員工甲");
        s.put("租減AO4卡3明細1.5", "A123456789");
        s.put("租減AO4卡3明細1.6", "0");
        s.put("租減AO4卡3明細1.7", "1140101");
        s.put("租減AO4卡3明細1.9", "1140601");
        s.put("租減AO4卡3明細1.10", "30000");
        s.put("租減AO4卡3明細1.11", "33000");
        s.put("租減AO4卡3明細1.12", "36000");
        s.put("租減AO4卡3明細1.13", "0");
    }

    private void fillStockDeferredDetail(Map<String, String> s) {
        s.put("租減AU1卡1明細1.4", "DOC123");
        s.put("租減AU1卡1明細1.5", "1140101");
        s.put("租減AU1卡1明細1.6", "假股東乙");
        s.put("租減AU1卡1明細1.7", "B123456789");
        s.put("租減AU1卡1明細1.8", "1");
        s.put("租減AU1卡1明細1.9", "10.5");
        s.put("租減AU1卡1明細1.10", "1140201");
        s.put("租減AU1卡1明細1.11", "1150201");
        s.put("租減AU1卡1明細1.12", "25.5");
        s.put("租減AU1卡1明細1.13", "1150201");
        s.put("租減AU1卡1明細1.14", "1000");
        s.put("租減AU1卡1明細1.15", "1000");
        s.put("租減AU1卡1明細1.16", "0");
        s.put("租減AU1卡1明細1.17", "00000001");
        s.put("租減AU1卡1明細1.18", "00000001");
        s.put("租減AU1卡1明細1.19", "22099131");
        s.put("租減AU1卡1明細1.20", "1");
    }

    private void fillTechDetail(Map<String, String> s) {
        s.put("租減AQ1卡1明細1.4", "1");
        s.put("租減AQ1卡1明細1.5", "測試專利");
        s.put("租減AQ1卡1明細1.6", "DOC456");
        s.put("租減AQ1卡1明細1.7", "114");
        s.put("租減AQ1卡1明細1.8", "6");
        s.put("租減AQ2卡2明細1.4", "1");
        s.put("租減AQ2卡2明細1.5", "假股東丙");
        s.put("租減AQ2卡2明細1.6", "C123456789");
        s.put("租減AQ2卡2明細1.7", "0");
        s.put("租減AQ2卡2明細1.8", "10.5");
        s.put("租減AQ2卡2明細1.9", "1000");
        s.put("租減AQ2卡2明細1.10", "10500");
        s.put("租減AQ2卡2明細1.11", "1");
        s.put("租減AQ2卡2明細1.12", "1000");
        s.put("租減AQ2卡2明細1.13", "0");
        s.put("租減AQ2卡2明細1.14", "6");
        s.put("租減AQ2卡2明細1.15", "00000002");
        s.put("租減AQ2卡2明細1.16", "00000002");
        s.put("租減AQ2卡2明細1.17", "22099131");
        s.put("租減AQ2卡2明細1.18", "12345678");
    }

    private void fillSubstantiveDetail(Map<String, String> s) {
        s.put("租減AX1卡1明細1.4", "2");
        s.put("租減AX1卡1明細1.5", "測試設備");
        s.put("租減AX1卡1明細1.6", "1");
        s.put("租減AX1卡1明細1.7", "台");
        s.put("租減AX1卡1明細1.8", "1140301");
        s.put("租減AX1卡1明細1.9", "500000");
        s.put("租減AX1卡1明細1.10", "500000");
        s.put("租減AX2卡2.4", "Y");
        s.put("租減AX2卡2.5", "1");
        s.put("租減AX2卡2.6", "1000000");
        s.put("租減AX2卡2.7", "500000");
    }

    private CitOfficialExportService.SeparateFile separateFile(
            CitOfficialExportService.MultiExportResult result, String ext) {
        return result.separateFiles().stream()
                .filter(f -> f.fileName().endsWith(ext)).findFirst()
                .orElseThrow(() -> new AssertionError("missing " + ext));
    }

    @Test
    @DisplayName("AA: 第9頁另採 .K01（主檔A000宣告、02/03/04卡18/6/25欄、年度欄衍生）")
    void separateInvestorsK01() {
        Map<String, String> s = supplement();
        s.put("投資人情形", "另採媒申");
        s.put("投資人另採方式", "1");
        fillInvestorsDetail(s);
        var result = exporter.exportOfficialMulti(book(0, 0, 0), supp(s));
        List<String[]> main130 = tableRecords(result.main().content(), "130");
        assertEquals(1, main130.size());
        assertEquals("A000", main130.get(0)[2]);
        assertEquals("1", main130.get(0)[18]);
        var file = separateFile(result, ".K01");
        assertEquals("22099131.K01", file.fileName());
        List<String[]> rows = records(file.content());
        assertEquals(4, rows.size()); // 02＋03＋04×2（無遞送單）
        assertEquals(18, rows.get(0).length);
        assertEquals("0000000", rows.get(0)[1]);
        assertEquals("1000000", rows.get(0)[2]); // 資本總額 A 衍生
        assertEquals("N", rows.get(0)[14]); // 是否需填 C4（另採序號15）
        assertEquals("114", rows.get(0)[17]); // 年度欄由課稅年度衍生
        assertEquals(6, rows.get(1).length);
        assertEquals("0000001", rows.get(1)[1]);
        assertEquals(25, rows.get(2).length);
        assertEquals("0000002", rows.get(2)[1]);
        assertEquals("王小明", rows.get(2)[2]);
        assertEquals("0000003", rows.get(3)[1]);
        // 單檔匯出含另採檔拒絕（不靜默遺失明細）
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficial(book(0, 0, 0), supp(s)));
    }

    @Test
    @DisplayName("AA: C4另採 .A01（主檔A000、02/03卡9/20欄、每股面額另採必填）")
    void separateShareTransferA01() {
        Map<String, String> s = supplement();
        s.put("是否需填C4", "Y");
        s.put("股東轉讓情形", "另採媒申");
        s.put("股東另採方式", "2");
        fillShareTransferDetail(s);
        var result = exporter.exportOfficialMulti(book(0, 0, 0), supp(s));
        List<String[]> main120 = tableRecords(result.main().content(), "120");
        assertEquals(1, main120.size());
        assertEquals("A000", main120.get(0)[2]);
        assertEquals("2", main120.get(0)[9]);
        var file = separateFile(result, ".A01");
        List<String[]> rows = records(file.content());
        assertEquals(2, rows.size());
        assertEquals(9, rows.get(0).length);
        assertEquals("0000000", rows.get(0)[1]);
        assertEquals("10", rows.get(0)[3]); // 每股面額（另採序號4）
        assertEquals("114", rows.get(0)[8]); // 年度欄
        assertEquals(20, rows.get(1).length);
        assertEquals("0000001", rows.get(1)[1]);
        assertEquals("25.5", rows.get(1)[13]); // 成交單價（另採序號14）
        // 每股面額主檔選填、另採必填：缺填拒絕
        Map<String, String> noPar = new LinkedHashMap<>(s);
        noPar.remove("股東每股面額");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficialMulti(book(0, 0, 0), supp(noPar)));
        // 一般情形每股面額仍選填
        Map<String, String> general = new LinkedHashMap<>(s);
        general.put("股東轉讓情形", "一般");
        general.remove("股東另採方式");
        general.remove("股東每股面額");
        assertDoesNotThrow(
                () -> exporter.exportOfficial(book(0, 0, 0), supp(general)));
    }

    @Test
    @DisplayName("AA: A13另採 .X01（S宣告、主檔AD1 A000空白宣告卡、資料別1/2、24/28欄）")
    void separateEquipmentX01() {
        Map<String, String> s = supplement();
        s.put("租減AD填寫", "S");
        fillEquipmentDetail(s);
        var result = exporter.exportOfficialMulti(book(0, 0, 0), supp(s));
        List<String[]> mainAd1 = reliefRows(result.main().content(), "AD1");
        assertEquals(1, mainAd1.size());
        assertEquals("A000", mainAd1.get(0)[2]);
        assertEquals(23, mainAd1.get(0).length);
        assertEquals("", mainAd1.get(0)[3]); // 宣告卡本體空白
        assertEquals(0, reliefRows(result.main().content(), "AD2").size());
        var file = separateFile(result, ".X01");
        List<String[]> rows = records(file.content());
        assertEquals(2, rows.size());
        assertEquals(24, rows.get(0).length);
        assertEquals("0000001", rows.get(0)[1]);
        assertEquals("1", rows.get(0)[2]); // 資料別
        assertEquals("3700", rows.get(0)[3]); // 本體序號與主檔對齊
        assertEquals("50000", rows.get(0)[20]); // Q 衍生
        assertEquals("114", rows.get(0)[23]); // 年度欄
        assertEquals(28, rows.get(1).length);
        assertEquals("0000001", rows.get(1)[1]);
        assertEquals("2", rows.get(1)[2]);
    }

    @Test
    @DisplayName("AA: A18-1另採 .G01（主檔AO3 A000、9/50/12欄流水號0/1/2起）＋Y模式AO3流水號0001修正")
    void separateSalaryG01AndAo3SerialFix() {
        Map<String, String> s = supplement();
        s.put("租減A181填寫", "S");
        fillSalaryDetail(s);
        var result = exporter.exportOfficialMulti(book(0, 0, 0), supp(s));
        List<String[]> mainAo3 = reliefRows(result.main().content(), "AO3");
        assertEquals(1, mainAo3.size());
        assertEquals("A000", mainAo3.get(0)[2]);
        assertEquals("", mainAo3.get(0)[3]);
        assertEquals(0, reliefRows(result.main().content(), "AO4").size());
        var file = separateFile(result, ".G01");
        List<String[]> rows = records(file.content());
        assertEquals(3, rows.size());
        assertEquals(9, rows.get(0).length);
        assertEquals("0000000", rows.get(0)[1]);
        assertEquals("114", rows.get(0)[8]); // 年度欄
        assertEquals(50, rows.get(1).length);
        assertEquals("0000001", rows.get(1)[1]);
        assertEquals(12, rows.get(2).length);
        assertEquals("0000002", rows.get(2)[1]);
        assertEquals("假員工甲", rows.get(2)[2]);
        // Y 模式主檔 AO3 01 卡正常流水號 0001（Z 批誤寫 A000 修正）
        Map<String, String> general = supplement();
        general.put("租減A181填寫", "Y");
        fillSalaryDetail(general);
        var generalResult = exporter.exportOfficial(book(0, 0, 0), supp(general));
        List<String[]> ao3 = reliefRows(generalResult.content(), "AO3");
        assertEquals(2, ao3.size());
        assertEquals("0001", ao3.get(0)[2]);
        assertEquals("0002", ao3.get(1)[2]);
    }

    @Test
    @DisplayName("AA: A19另採 .B01（主檔AU1 A000、20欄含年度欄）")
    void separateStockDeferredB01() {
        Map<String, String> s = supplement();
        s.put("租減A19填寫", "S");
        fillStockDeferredDetail(s);
        var result = exporter.exportOfficialMulti(book(0, 0, 0), supp(s));
        List<String[]> mainAu1 = reliefRows(result.main().content(), "AU1");
        assertEquals(1, mainAu1.size());
        assertEquals("A000", mainAu1.get(0)[2]);
        var file = separateFile(result, ".B01");
        List<String[]> rows = records(file.content());
        assertEquals(1, rows.size());
        assertEquals(20, rows.get(0).length);
        assertEquals("0000001", rows.get(0)[1]);
        assertEquals("假股東乙", rows.get(0)[4]); // 本體序號前移1
        assertEquals("114", rows.get(0)[19]);
    }

    @Test
    @DisplayName("AA: A20另採 .C01（主檔AQ1 A000、資料別1/2、9/18欄）")
    void separateTechC01() {
        Map<String, String> s = supplement();
        s.put("租減A20頁填寫", "S");
        fillTechDetail(s);
        var result = exporter.exportOfficialMulti(book(0, 0, 0), supp(s));
        List<String[]> mainAq1 = reliefRows(result.main().content(), "AQ1");
        assertEquals(1, mainAq1.size());
        assertEquals("A000", mainAq1.get(0)[2]);
        assertEquals(0, reliefRows(result.main().content(), "AQ2").size());
        var file = separateFile(result, ".C01");
        List<String[]> rows = records(file.content());
        assertEquals(2, rows.size());
        assertEquals(9, rows.get(0).length);
        assertEquals("1", rows.get(0)[2]); // 資料別
        assertEquals("114", rows.get(0)[8]); // 年度欄
        assertEquals(18, rows.get(1).length);
        assertEquals("2", rows.get(1)[2]);
        assertEquals("假股東丙", rows.get(1)[4]);
    }

    @Test
    @DisplayName("AA: A30另採 .E01（主檔AX1 A000、卡序對調金額計算8欄在前）")
    void separateSubstantiveE01() {
        Map<String, String> s = supplement();
        s.put("租減A30填寫", "S");
        fillSubstantiveDetail(s);
        var result = exporter.exportOfficialMulti(book(0, 0, 0), supp(s));
        List<String[]> mainAx1 = reliefRows(result.main().content(), "AX1");
        assertEquals(1, mainAx1.size());
        assertEquals("A000", mainAx1.get(0)[2]);
        assertEquals(0, reliefRows(result.main().content(), "AX2").size());
        var file = separateFile(result, ".E01");
        List<String[]> rows = records(file.content());
        assertEquals(2, rows.size());
        // 02 卡金額計算（AX2）在前、03 卡明細（AX1）在後
        assertEquals(8, rows.get(0).length);
        assertEquals("0000000", rows.get(0)[1]);
        assertEquals("114", rows.get(0)[7]); // 年度欄
        assertEquals(12, rows.get(1).length);
        assertEquals("0000001", rows.get(1)[1]);
        assertEquals("測試設備", rows.get(1)[3]);
    }

    @Test
    @DisplayName("AA: 七檔全另採＋遞送單（逐卡欄數合計359、主檔七張A000宣告卡）")
    void separateAllSeven359() {
        Map<String, String> s = supplement();
        s.put("投資人情形", "另採媒申");
        s.put("投資人另採方式", "1");
        s.put("是否需填C4", "Y");
        fillInvestorsDetail(s);
        s.put("股東轉讓情形", "另採媒申");
        s.put("股東另採方式", "2");
        fillShareTransferDetail(s);
        s.put("租減AD填寫", "S");
        fillEquipmentDetail(s);
        s.put("租減A181填寫", "S");
        fillSalaryDetail(s);
        s.put("租減A19填寫", "S");
        fillStockDeferredDetail(s);
        s.put("租減A20頁填寫", "S");
        fillTechDetail(s);
        s.put("租減A30填寫", "S");
        fillSubstantiveDetail(s);
        s.put("遞送機關代號", "01");
        var result = exporter.exportOfficialMulti(book(0, 0, 0), supp(s));
        assertEquals(7, result.separateFiles().size());
        // 逐卡欄數合計（含遞送單 13×7；投資人明細 2 筆多一筆 25 欄）
        int totalFields = result.separateFiles().stream()
                .flatMap(f -> records(f.content()).stream())
                .mapToInt(r -> r.length).sum();
        assertEquals(359 + 25, totalFields);
        for (var file : result.separateFiles()) {
            List<String[]> rows = records(file.content());
            assertEquals(13, rows.get(0).length); // 遞送單 01 卡
            assertEquals("A000000", rows.get(0)[1]);
            assertEquals("測試公司", rows.get(0)[2]);
            assertEquals("A", rows.get(0)[3]); // 縣市別共用
            assertEquals("01", rows.get(0)[4]); // 機關代號
            assertTrue(file.content().endsWith("\r\n"));
        }
        // 主檔七頁皆僅 A000 宣告卡
        for (String table : List.of("130", "120", "AD1", "AO3", "AU1",
                "AQ1", "AX1")) {
            List<String[]> rows = tableRecords(result.main().content(), table);
            assertEquals(1, rows.size(), table);
            assertEquals("A000", rows.get(0)[2], table);
        }
    }

    @Test
    @DisplayName("AA: 三態宣告拒絕（非另採頁填S、非法值、S缺明細）")
    void separateDeclarationRejections() {
        Map<String, String> badPage = supplement();
        badPage.put("租減A14填寫", "S");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficialMulti(book(0, 0, 0), supp(badPage)));
        Map<String, String> badValue = supplement();
        badValue.put("租減AD填寫", "X");
        assertThrows(BusinessException.class,
                () -> exporter.exportOfficialMulti(book(0, 0, 0), supp(badValue)));
        Map<String, String> missingDetail = supplement();
        missingDetail.put("租減A181填寫", "S");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficialMulti(book(0, 0, 0), supp(missingDetail)));
        Map<String, String> contradiction = supplement();
        contradiction.put("租減AU1卡1明細1.6", "假股東乙");
        BusinessException e = assertThrows(BusinessException.class, () ->
                exporter.exportOfficialMulti(book(0, 0, 0), supp(contradiction)));
        assertFalse(e.getMessage().contains("假股東乙"));
    }

    @Test
    @DisplayName("AA: 遞送單填鍵才產出（未填無01卡、缺機關代號/無另採檔矛盾拒絕）")
    void deliverySlipRules() {
        Map<String, String> s = supplement();
        s.put("租減A19填寫", "S");
        fillStockDeferredDetail(s);
        var noSlip = exporter.exportOfficialMulti(book(0, 0, 0), supp(s));
        assertEquals(1, records(separateFile(noSlip, ".B01").content()).size());
        Map<String, String> withSlip = new LinkedHashMap<>(s);
        withSlip.put("遞送機關代號", "02");
        withSlip.put("遞送姓名", "假遞送人");
        withSlip.put("遞送電話", "0212345678");
        var slip = exporter.exportOfficialMulti(book(0, 0, 0), supp(withSlip));
        List<String[]> rows = records(separateFile(slip, ".B01").content());
        assertEquals(2, rows.size());
        assertEquals("A000000", rows.get(0)[1]);
        assertEquals("假遞送人", rows.get(0)[8]);
        // 部分遞送鍵缺機關代號拒絕、不回顯個資
        Map<String, String> partial = new LinkedHashMap<>(s);
        partial.put("遞送姓名", "假遞送人");
        BusinessException e1 = assertThrows(BusinessException.class, () ->
                exporter.exportOfficialMulti(book(0, 0, 0), supp(partial)));
        assertFalse(e1.getMessage().contains("假遞送人"));
        // 無另採檔填遞送鍵拒絕
        Map<String, String> noSeparate = supplement();
        noSeparate.put("遞送機關代號", "02");
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficialMulti(book(0, 0, 0), supp(noSeparate)));
        // 機關代號超長拒絕、不回顯姓名
        Map<String, String> badCode = new LinkedHashMap<>(withSlip);
        badCode.put("遞送機關代號", "012");
        BusinessException e2 = assertThrows(BusinessException.class, () ->
                exporter.exportOfficialMulti(book(0, 0, 0), supp(badCode)));
        assertFalse(e2.getMessage().contains("假遞送人"));
        assertFalse(e2.getMessage().contains("0212345678"));
    }

    @Test
    @DisplayName("AA: 另採明細個資錯誤不回顯（假資料）")
    void separatePersonalDataNotEchoed() {
        Map<String, String> s = supplement();
        s.put("租減A19填寫", "S");
        fillStockDeferredDetail(s);
        s.remove("租減AU1卡1明細1.20"); // 缺必填觸發拒絕
        BusinessException e = assertThrows(BusinessException.class, () ->
                exporter.exportOfficialMulti(book(0, 0, 0), supp(s)));
        assertFalse(e.getMessage().contains("假股東乙"));
        assertFalse(e.getMessage().contains("B123456789"));
    }

    @Test
    @DisplayName("AA: 多檔選目錄一次寫入（官方檔名、CRLF、UTF-8無BOM）")
    void multiDirectoryWrite(@TempDir Path dir) throws Exception {
        Map<String, String> s = supplement();
        s.put("租減AD填寫", "S");
        fillEquipmentDetail(s);
        s.put("遞送機關代號", "01");
        var written = exporter.exportOfficialMultiToDirectory(
                book(0, 0, 0), supp(s), dir);
        assertEquals(2, written.size());
        assertEquals("22099131.001", written.get(0).getFileName().toString());
        assertEquals("22099131.X01", written.get(1).getFileName().toString());
        for (Path path : written) {
            byte[] bytes = Files.readAllBytes(path);
            assertFalse(bytes.length >= 3 && bytes[0] == (byte) 0xEF
                    && bytes[1] == (byte) 0xBB && bytes[2] == (byte) 0xBF);
            String content = new String(bytes, StandardCharsets.UTF_8);
            assertTrue(content.endsWith("\r\n"));
        }
        assertThrows(BusinessException.class, () ->
                exporter.exportOfficialMultiToDirectory(book(0, 0, 0), supp(s),
                        dir.resolve("missing-dir")));
    }

    @Test
    @DisplayName("AA: 補充新鍵解析（遞送鍵、三態宣告值）與引擎另採檔名")
    void supplementalAAKeysAndEngineFileName() {
        var parsed = exporter.parseSupplementalText(
                "租減AD填寫=S\n遞送機關代號=01\n遞送姓名=假遞送人\n");
        assertEquals("S", parsed.values().get("租減AD填寫"));
        assertEquals("01", parsed.values().get("遞送機關代號"));
        assertThrows(BusinessException.class,
                () -> exporter.parseSupplementalText("遞送x=1"));
        assertEquals("22099131.K01",
                CitMediaFormatEngine.fileName("22099131", ".K01"));
        assertThrows(BusinessException.class,
                () -> CitMediaFormatEngine.fileName("22099131", "K01"));
    }

    @Test
    @DisplayName("AA: 無另採時多檔結果僅主檔（與單檔匯出一致）")
    void multiWithoutSeparate() {
        var multi = exporter.exportOfficialMulti(book(0, 0, 0),
                supp(supplement()));
        assertTrue(multi.separateFiles().isEmpty());
        assertEquals(87, multi.main().recordCount());
        assertEquals(multi.main().content(),
                exporter.exportOfficial(book(0, 0, 0), supp(supplement()))
                        .content());
    }

}
