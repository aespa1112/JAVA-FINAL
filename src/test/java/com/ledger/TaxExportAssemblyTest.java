package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.TaxExportAssemblyService;
import com.ledger.service.TaxExportService;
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
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * C1 稅務匯出自動組裝測試（TaxExportAssemblyService）：401 依雙月期彙總
 * 已過帳傳票（銷售額 41/42、銷項 2126、進項 1142、上期留抵期初累計）、
 * 期間外／未過帳不計、營所稅帳面淨利組裝、匯出檔含
 * INTERNAL_ESTIMATE_ONLY 警語。
 *
 * <p>測試資料庫獨立（data/test_tax_export_assembly.db），每個測試重建。</p>
 */
public class TaxExportAssemblyTest {

    private static final String TEST_DB_PATH = "data/test_tax_export_assembly.db";

    private VoucherService voucherService;
    private AccountDao accountDao;
    private TaxExportAssemblyService assembly;
    private TaxExportService exportService;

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
        voucherService = new VoucherService();
        accountDao = new AccountDao();
        assembly = new TaxExportAssemblyService();
        exportService = new TaxExportService();
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    private VoucherEntry entry(String code, String debit, String credit) throws Exception {
        Account acc = accountDao.findByCode(code).orElseThrow();
        return new VoucherEntry(0, acc.id(), "C1 組裝測試", new BigDecimal(debit), new BigDecimal(credit));
    }

    /** 建草稿並過帳（日期為過去，附 P1-04 例外理由；製單 Amy、審核 Bob）。 */
    private Voucher post(String date, VoucherEntry... entries) {
        Voucher draft = voucherService.createDraft(date, "C1 組裝測試", "Amy", List.of(entries));
        voucherService.post(draft.id(), "Bob", "C1 組裝測試補登");
        return draft;
    }

    /** 含稅銷貨：借應收 1122、貸銷貨收入 4101、貸銷項稅額 2126。 */
    private void postSale(String date, String sales, String outputVat) throws Exception {
        String gross = new BigDecimal(sales).add(new BigDecimal(outputVat)).toPlainString();
        post(date, entry("1122", gross, "0"), entry("4101", "0", sales), entry("2126", "0", outputVat));
    }

    /** 含稅進貨：借存貨 1201、借進項稅額 1142、貸應付 2121。 */
    private void postPurchase(String date, String cost, String inputVat) throws Exception {
        String gross = new BigDecimal(cost).add(new BigDecimal(inputVat)).toPlainString();
        post(date, entry("1201", cost, "0"), entry("1142", inputVat, "0"), entry("2121", "0", gross));
    }

    @Test
    @DisplayName("C1: 401 組裝數字正確（民國115年第2期=2026年3-4月，應納）")
    void assembleVat401Payable() throws Exception {
        postSale("2026-03-10", "1000000", "50000");
        postPurchase("2026-04-15", "600000", "30000");
        var data = assembly.assembleVat401("22099131", "測試商行", 115, 2);
        assertEquals(MoneyUtil.toMinor("1000000"), data.salesMinor());
        assertEquals(MoneyUtil.toMinor("50000"), data.outputVatMinor());
        assertEquals(MoneyUtil.toMinor("30000"), data.deductibleInputVatMinor());
        assertEquals(0L, data.priorCreditMinor());
        assertEquals(MoneyUtil.toMinor("20000"), data.taxPayableMinor());
        assertEquals(0L, data.carryforwardMinor());
        assertTrue(data.warnings().isEmpty(), "正常期間不應有結轉拆分警告：" + data.warnings());
    }

    @Test
    @DisplayName("C1: 期間外與未過帳不計入 401 組裝")
    void assembleVat401ExcludesOutOfPeriodAndDraft() throws Exception {
        postSale("2026-03-10", "1000000", "50000");
        postSale("2026-05-10", "2000000", "100000");   // 第3期，期間外
        postSale("2026-02-10", "400000", "20000");     // 第1期，期間外（且影響上期留抵，見下）
        // 未過帳草稿（期間內）不計
        voucherService.createDraft("2026-03-20", "C1 草稿", "Amy", List.of(
                entry("1122", "525000", "0"), entry("4101", "0", "500000"), entry("2126", "0", "25000")));
        var data = assembly.assembleVat401("22099131", "測試商行", 115, 2);
        assertEquals(MoneyUtil.toMinor("1000000"), data.salesMinor());
        assertEquals(MoneyUtil.toMinor("50000"), data.outputVatMinor());
        assertEquals(0L, data.deductibleInputVatMinor());
        // 期初累計：進項 0 − 銷項 20,000 < 0，上期留抵為 0（前期應納未結轉不抵本期）
        assertEquals(0L, data.priorCreditMinor());
        assertEquals(MoneyUtil.toMinor("50000"), data.taxPayableMinor());
    }

    @Test
    @DisplayName("C1: 上期留抵由期初累計推得（前期進項>銷項未結轉），本期抵減後留抵")
    void assembleVat401PriorCreditAndCarryforward() throws Exception {
        // 第1期（1-2月）：進項 30,000、銷項 10,000 → 期初累計留抵 20,000
        postPurchase("2026-01-15", "600000", "30000");
        postSale("2026-02-10", "200000", "10000");
        // 第2期：銷項 5,000、進項 0 → 應納 max(0, 5,000−0−20,000)=0，留抵 15,000
        postSale("2026-03-10", "100000", "5000");
        var data = assembly.assembleVat401("22099131", "測試商行", 115, 2);
        assertEquals(MoneyUtil.toMinor("100000"), data.salesMinor());
        assertEquals(MoneyUtil.toMinor("5000"), data.outputVatMinor());
        assertEquals(0L, data.deductibleInputVatMinor());
        assertEquals(MoneyUtil.toMinor("20000"), data.priorCreditMinor());
        assertEquals(0L, data.taxPayableMinor());
        assertEquals(MoneyUtil.toMinor("15000"), data.carryforwardMinor());
    }

    @Test
    @DisplayName("C1: 上期留抵已結轉至 1143 時公式仍成立")
    void assembleVat401PriorCreditAfterTransferTo1143() throws Exception {
        postPurchase("2026-01-15", "600000", "30000");
        postSale("2026-02-10", "200000", "10000");
        // 結轉分錄（2月底）：借2126 10,000、借1143 20,000、貸1142 30,000
        post("2026-02-28", entry("2126", "10000", "0"), entry("1143", "20000", "0"),
                entry("1142", "0", "30000"));
        postSale("2026-03-10", "100000", "5000");
        var data = assembly.assembleVat401("22099131", "測試商行", 115, 2);
        assertEquals(MoneyUtil.toMinor("20000"), data.priorCreditMinor());
        assertEquals(0L, data.taxPayableMinor());
        assertEquals(MoneyUtil.toMinor("15000"), data.carryforwardMinor());
    }

    @Test
    @DisplayName("C1: 401 組裝輸入驗證（統編、名稱、民國年、期別）")
    void assembleVat401Validation() {
        assertThrows(BusinessException.class,
                () -> assembly.assembleVat401("123", "測試商行", 115, 2));
        assertThrows(BusinessException.class,
                () -> assembly.assembleVat401("22099131", " ", 115, 2));
        assertThrows(BusinessException.class,
                () -> assembly.assembleVat401("22099131", "測試商行", 99, 2));
        assertThrows(BusinessException.class,
                () -> assembly.assembleVat401("22099131", "測試商行", 115, 7));
        // N1：8 碼格式正確但檢查碼不通過，逐項拒絕並指出是哪一個統編
        BusinessException guiEx = assertThrows(BusinessException.class,
                () -> assembly.assembleVat401("12345678", "測試商行", 115, 2));
        assertTrue(guiEx.getMessage().contains("營業人統一編號未通過檢查碼"), guiEx.getMessage());
        assertTrue(guiEx.getMessage().contains("12345678"), guiEx.getMessage());
        guiEx = assertThrows(BusinessException.class, () -> assembly.assembleCit(
                "12345678", "測試公司", 2026, 0L, 0L, 0L));
        assertTrue(guiEx.getMessage().contains("營利事業統一編號未通過檢查碼"), guiEx.getMessage());
        // 雙月期邊界：第1期=1/1 起、第6期迄（不含）次年1/1
        assertEquals(java.time.LocalDate.of(2026, 1, 1),
                TaxExportAssemblyService.biMonthlyPeriodStart(115, 1));
        assertEquals(java.time.LocalDate.of(2027, 1, 1),
                TaxExportAssemblyService.biMonthlyPeriodEndExclusive(115, 6));
    }

    @Test
    @DisplayName("C1: 營所稅組裝（帳面淨利彙總＋人工調整項，期間外/未過帳不計）")
    void assembleCit() throws Exception {
        // 2026 收入 1,000,000（4101）、費用 600,000（5201 薪資，借方）
        post("2026-03-10", entry("1122", "1000000", "0"), entry("4101", "0", "1000000"));
        post("2026-04-10", entry("5201", "600000", "0"), entry("1101", "0", "600000"));
        // 期間外（2025）與未過帳不計
        post("2025-12-10", entry("1122", "999000", "0"), entry("4101", "0", "999000"));
        voucherService.createDraft("2026-05-10", "C1 草稿", "Amy", List.of(
                entry("5201", "111000", "0"), entry("1101", "0", "111000")));
        // 帳面淨利 400,000；加不可扣抵 20,000、減免稅 50,000、減虧損 70,000
        // → 課稅所得 300,000；稅率 20% → 應納 60,000
        var data = assembly.assembleCit("22099131", "測試公司", 2026,
                MoneyUtil.toMinor("20000"), MoneyUtil.toMinor("50000"), MoneyUtil.toMinor("70000"));
        assertEquals(MoneyUtil.toMinor("400000"), data.bookNetIncomeMinor());
        assertEquals(MoneyUtil.toMinor("300000"), data.taxableIncomeMinor());
        assertEquals(0, new BigDecimal("0.20").compareTo(data.taxRate()));
        assertEquals(MoneyUtil.toMinor("60000"), data.taxPayableMinor());
    }

    @Test
    @DisplayName("C1: 營所稅組裝驗證（負調整項拒絕；帳面虧損拒絕並提示）")
    void assembleCitValidation() throws Exception {
        assertThrows(BusinessException.class, () -> assembly.assembleCit(
                "22099131", "測試公司", 2026, -1L, 0L, 0L));
        post("2026-04-10", entry("5201", "600000", "0"), entry("1101", "0", "600000"));
        BusinessException e = assertThrows(BusinessException.class, () -> assembly.assembleCit(
                "22099131", "測試公司", 2026, 0L, 0L, 0L));
        assertTrue(e.getMessage().contains("INTERNAL_ESTIMATE_ONLY"));
    }

    @Test
    @DisplayName("C1: 組裝後匯出檔含 INTERNAL_ESTIMATE_ONLY 與非申報本身警語")
    void exportedFileContainsPositioning(@TempDir Path tempDir) throws Exception {
        postSale("2026-03-10", "1000000", "50000");
        var data = assembly.assembleVat401("22099131", "測試商行", 115, 2);
        Path target = tempDir.resolve("vat401-11502.csv");
        exportService.exportVat401CsvToFile(data, target);
        String content = Files.readString(target, StandardCharsets.UTF_8);
        assertTrue(content.contains("INTERNAL_ESTIMATE_ONLY"));
        assertTrue(content.contains("非申報本身"));
        assertTrue(content.contains("未對照財政部現行格式"));
        assertFalse(content.contains("直接申報"));
        // 扣繳／營所稅匯出同樣帶警語（檔頭定位文字共用）
        assertTrue(exportService.exportCitCsv(assembly.assembleCit(
                "22099131", "測試公司", 2026, 0L, 0L, 0L)).contains("INTERNAL_ESTIMATE_ONLY"));
    }

    @Test
    @DisplayName("G2: 期間內已做營業稅結轉時拒絕組裝 401；沖銷結轉後可組裝")
    void assembleVat401RefusesAfterSettlementInPeriod() throws Exception {
        postSale("2026-03-10", "1000000", "50000");
        postPurchase("2026-04-15", "600000", "30000");
        // 結轉分錄（期間內）：借2126 50,000、貸1142 30,000、貸2127 20,000
        post("2026-04-30", entry("2126", "50000", "0"), entry("1142", "0", "30000"),
                entry("2127", "0", "20000"));
        BusinessException be = assertThrows(BusinessException.class,
                () -> assembly.assembleVat401("22099131", "測試商行", 115, 2));
        assertTrue(be.getMessage().contains("已偵測到營業稅結轉分錄"), be.getMessage());
        assertTrue(be.getMessage().contains("結轉前匯出"), be.getMessage());

        // 紅字沖銷結轉（反向分錄）後淨結轉額歸零，可正常組裝且數字正確
        post("2026-04-30", entry("1142", "30000", "0"), entry("2127", "20000", "0"),
                entry("2126", "0", "50000"));
        var data = assembly.assembleVat401("22099131", "測試商行", 115, 2);
        assertEquals(MoneyUtil.toMinor("50000"), data.outputVatMinor());
        assertEquals(MoneyUtil.toMinor("30000"), data.deductibleInputVatMinor());
        assertEquals(MoneyUtil.toMinor("20000"), data.taxPayableMinor());
        assertTrue(data.warnings().isEmpty(),
                "逐張偵測到結轉但已沖銷歸零者不附彙總警告：" + data.warnings());
    }

    @Test
    @DisplayName("N4: 結轉拆多張登打逐張偵測不到時，期間彙總附警告不拒絕，匯出檔同步提示")
    void assembleVat401SplitSettlementWarning() throws Exception {
        postSale("2026-03-10", "1000000", "50000");
        postPurchase("2026-04-15", "600000", "30000");
        // 結轉拆三張經 2121 中轉，每張都不含完整結轉組合：
        // 借2126／貸2121、借2121／貸1142、借2121／貸2127
        post("2026-04-30", entry("2126", "50000", "0"), entry("2121", "0", "50000"));
        post("2026-04-30", entry("2121", "30000", "0"), entry("1142", "0", "30000"));
        post("2026-04-30", entry("2121", "20000", "0"), entry("2127", "0", "20000"));

        // 不拒絕組裝，但附警告；數字已反映結轉（銷項／進項淨額歸零）
        var data = assembly.assembleVat401("22099131", "測試商行", 115, 2);
        assertEquals(0L, data.outputVatMinor());
        assertEquals(0L, data.deductibleInputVatMinor());
        assertEquals(1, data.warnings().size(), data.warnings().toString());
        String warning = data.warnings().get(0);
        assertTrue(warning.contains("疑似營業稅結轉已拆分登打"), warning);
        assertTrue(warning.contains("人工核對"), warning);
        assertTrue(warning.contains("2126"), warning);
        assertTrue(warning.contains("1142"), warning);
        assertTrue(warning.contains("2127"), warning);
        // 匯出檔定位文字同步含警告
        String csv = exportService.exportVat401Csv(data);
        assertTrue(csv.contains("警告："), csv);
        assertTrue(csv.contains("疑似營業稅結轉已拆分登打"), csv);
        assertTrue(csv.contains("INTERNAL_ESTIMATE_ONLY"), csv);
    }

    @Test
    @DisplayName("N4: 同期間銷貨退回＋進貨退回屬彙總誤判面，附警告但不拒絕組裝")
    void assembleVat401ReturnsTriggerAggregateWarningOnly() throws Exception {
        postSale("2026-03-10", "1000000", "50000");
        postPurchase("2026-04-15", "600000", "30000");
        // 銷貨退回：借4101、借2126、貸1122；進貨退回：借2121、貸1201、貸1142
        post("2026-04-20", entry("4101", "100000", "0"), entry("2126", "5000", "0"),
                entry("1122", "0", "105000"));
        post("2026-04-21", entry("2121", "33000", "0"), entry("1201", "0", "30000"),
                entry("1142", "0", "3000"));

        var data = assembly.assembleVat401("22099131", "測試商行", 115, 2);
        assertEquals(MoneyUtil.toMinor("45000"), data.outputVatMinor());
        assertEquals(MoneyUtil.toMinor("27000"), data.deductibleInputVatMinor());
        assertEquals(1, data.warnings().size(),
                "退回並存為已知誤判面，應附警告供人工核對：" + data.warnings());
        assertTrue(data.warnings().get(0).contains("人工核對"), data.warnings().get(0));
    }

    @Test
    @DisplayName("L3: 扣繳多筆逐行組裝（空行／說明行略過、類別轉大寫、合計核對、匯出含 INTERNAL_ESTIMATE_ONLY）")
    void assembleWithholdingMultiLine() {
        String input = "# 2026 年 3 月扣繳\n"
                + "王小明|A123456789|rent|2026-03-01|30000|3000\n"
                + "\n"
                + "陳大華|B223456789|PROFESSIONAL|2026-03-15|50000|5000\n"
                + "林小美|C323456789|SALARY|2026-03-31|40000|2000\n";
        var rows = assembly.assembleWithholding("22099131", "測試商行", input);
        assertEquals(3, rows.size());
        assertEquals("RENT", rows.get(0).incomeCategory());
        assertEquals(MoneyUtil.toMinor("30000"), rows.get(0).grossMinor());
        assertEquals(MoneyUtil.toMinor("27000"), rows.get(0).netMinor());
        var totals = exportService.summarizeWithholding(rows);
        assertEquals(3, totals.rowCount());
        assertEquals(MoneyUtil.toMinor("120000"), totals.grossMinor());
        assertEquals(MoneyUtil.toMinor("10000"), totals.withheldMinor());
        String csv = exportService.exportWithholdingCsv(rows);
        assertTrue(csv.contains("合計（3 筆）"));
        assertTrue(csv.contains("INTERNAL_ESTIMATE_ONLY"));
        // 單行輸入即單筆（相容既有單筆人工輸入）
        assertEquals(1, assembly.assembleWithholding("22099131", "測試商行",
                "王小明|A123456789|RENT|2026-03-01|30000|3000").size());
    }

    @Test
    @DisplayName("L3: 扣繳多筆組裝整批拒絕（解析錯誤指出第幾行、驗證錯誤指出第幾筆、表頭與空輸入）")
    void assembleWithholdingRejectsWholeBatch() {
        String okLine = "王小明|A123456789|RENT|2026-03-01|30000|3000";
        // 第 2 行日期格式錯誤
        BusinessException ex = assertThrows(BusinessException.class, () ->
                assembly.assembleWithholding("22099131", "測試商行",
                        okLine + "\n陳大華|B223456789|RENT|2026/03/15|50000|5000"));
        assertTrue(ex.getMessage().contains("第 2 行"), ex.getMessage());
        // 第 2 行欄位數不符
        ex = assertThrows(BusinessException.class, () ->
                assembly.assembleWithholding("22099131", "測試商行", okLine + "\n陳大華|B223456789|RENT"));
        assertTrue(ex.getMessage().contains("第 2 行"), ex.getMessage());
        // 金額空白不視為 0
        ex = assertThrows(BusinessException.class, () ->
                assembly.assembleWithholding("22099131", "測試商行",
                        "王小明|A123456789|RENT|2026-03-01||3000"));
        assertTrue(ex.getMessage().contains("第 1 行"), ex.getMessage());
        // 第 3 筆扣繳稅額大於給付總額（逐筆驗證）
        ex = assertThrows(BusinessException.class, () ->
                assembly.assembleWithholding("22099131", "測試商行",
                        okLine + "\n陳大華|B223456789|RENT|2026-03-15|50000|5000"
                                + "\n林小美|C323456789|RENT|2026-03-31|3000|3001"));
        assertTrue(ex.getMessage().contains("第 3 筆"), ex.getMessage());
        // 表頭統編格式錯誤、空輸入、僅說明行
        assertThrows(BusinessException.class, () ->
                assembly.assembleWithholding("123", "測試商行", okLine));
        // N1：扣繳單位統編檢查碼不通過，拒絕並指出該統編
        ex = assertThrows(BusinessException.class, () ->
                assembly.assembleWithholding("12345678", "測試商行", okLine));
        assertTrue(ex.getMessage().contains("扣繳單位統一編號未通過檢查碼"), ex.getMessage());
        assertTrue(ex.getMessage().contains("12345678"), ex.getMessage());
        // N1：所得人欄位為 8 碼統編且檢查碼不通過，逐筆拒絕指出第幾筆
        ex = assertThrows(BusinessException.class, () ->
                assembly.assembleWithholding("22099131", "測試商行",
                        okLine + "\n某公司|12345678|RENT|2026-03-15|50000|5000"));
        assertTrue(ex.getMessage().contains("第 2 筆"), ex.getMessage());
        assertTrue(ex.getMessage().contains("所得人統一編號未通過檢查碼"), ex.getMessage());
        // 所得人統編檢查碼通過者可組裝
        assertEquals(1, assembly.assembleWithholding("22099131", "測試商行",
                "某公司|04595257|RENT|2026-03-15|50000|5000").size());
        assertThrows(BusinessException.class, () ->
                assembly.assembleWithholding("22099131", "測試商行", "  "));
        assertThrows(BusinessException.class, () ->
                assembly.assembleWithholding("22099131", "測試商行", "# 僅說明\n"));
        // M2：未知所得類別（白名單外）整批拒絕並指出第幾筆
        ex = assertThrows(BusinessException.class, () ->
                assembly.assembleWithholding("22099131", "測試商行",
                        okLine + "\n陳大華|B223456789|LOTTERY|2026-03-15|50000|5000"));
        assertTrue(ex.getMessage().contains("第 2 筆"), ex.getMessage());
        assertTrue(ex.getMessage().contains("白名單"), ex.getMessage());
    }
}
