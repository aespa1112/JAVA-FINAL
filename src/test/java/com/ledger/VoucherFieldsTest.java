package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.Voucher;
import com.ledger.model.Voucher.VoucherKind;
import com.ledger.model.VoucherEntry;
import com.ledger.service.AttachmentService;
import com.ledger.service.VoucherExportService;
import com.ledger.service.VoucherService;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P0-01／P0-02 傳票欄位測試：傳票名稱種類、公司名稱、簽核歷程、
 * 傳票匯出、必要附件規則、已過帳附件作廢閘門。
 */
public class VoucherFieldsTest {

    private static final String TEST_DB_PATH = "data/test_voucher_fields.db";

    private VoucherService voucherService;
    private VoucherDao voucherDao;
    private AccountDao accountDao;
    private AttachmentService attachmentService;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws SQLException, IOException {
        DbManager.closeCurrent();
        deleteDbFiles(TEST_DB_PATH);
        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        voucherDao = new VoucherDao();
        accountDao = new AccountDao();
        voucherService = new VoucherService(voucherDao, new FiscalPeriodDao(), new AuditDao(), accountDao);
        attachmentService = new AttachmentService();
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    private static void deleteDbFiles(String path) throws IOException {
        Files.deleteIfExists(Paths.get(path));
        Files.deleteIfExists(Paths.get(path + "-wal"));
        Files.deleteIfExists(Paths.get(path + "-shm"));
    }

    private VoucherEntry entry(String accountCode, String debitStr, String creditStr) throws SQLException {
        Account acc = accountDao.findByCode(accountCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account: " + accountCode));
        return new VoucherEntry(0, acc.id(), "測試分錄",
                new BigDecimal(debitStr), new BigDecimal(creditStr));
    }

    private VoucherEntry memoEntry(String accountCode, String memo, String debitStr, String creditStr) throws SQLException {
        Account acc = accountDao.findByCode(accountCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account: " + accountCode));
        return new VoucherEntry(0, acc.id(), memo,
                new BigDecimal(debitStr), new BigDecimal(creditStr));
    }

    private Voucher postedVoucher(String date, String summary, VoucherKind kind) throws SQLException {
        Voucher draft = voucherService.createDraft(date, summary, kind, "Amy", List.of(
                entry("1101", "5000.00", "0"),
                entry("4101", "0", "5000.00")));
        voucherService.post(draft.id(), "Bob");
        return voucherDao.findById(draft.id()).orElseThrow();
    }

    private boolean auditHas(String action, long recordId) throws SQLException {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM audit_log WHERE action = ? AND record_id = ?")) {
            ps.setString(1, action);
            ps.setLong(2, recordId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getLong(1) > 0;
            }
        }
    }

    // ---- P0-01：傳票名稱種類 ----

    @Test
    @DisplayName("VF-01: 未指定種類時預設轉帳傳票，且 DAO 往返一致")
    void testVf01_DefaultKindIsTransfer() throws SQLException {
        Voucher draft = voucherService.createDraft(LocalDate.now().toString(), "預設種類",
                "Amy", List.of(entry("1101", "1000.00", "0"), entry("4101", "0", "1000.00")));
        assertEquals("轉帳傳票", draft.voucherName());
        assertEquals(VoucherKind.TRANSFER, draft.voucherKind());
        Voucher reloaded = voucherDao.findById(draft.id()).orElseThrow();
        assertEquals("轉帳傳票", reloaded.voucherName());
    }

    @Test
    @DisplayName("VF-02: 收款／付款傳票種類可建立並持久化，與內部 voucher_type 並存")
    void testVf02_ReceiptAndPaymentKindsPersist() throws SQLException {
        Voucher receipt = voucherService.createDraft(LocalDate.now().toString(), "收現",
                VoucherKind.RECEIPT, "Amy", List.of(
                        entry("1101", "2000.00", "0"), entry("4101", "0", "2000.00")));
        assertEquals("收款傳票", receipt.voucherName());
        assertEquals(VoucherKind.RECEIPT, voucherDao.findById(receipt.id()).orElseThrow().voucherKind());

        Voucher payment = voucherService.createDraft(LocalDate.now().toString(), "付現",
                VoucherKind.PAYMENT, "Amy", List.of(
                        entry("5101", "3000.00", "0"), entry("1101", "0", "3000.00")));
        assertEquals("付款傳票", payment.voucherName());

        // 內部 voucher_type 仍為 NORMAL（種類名稱與年結識別互不干擾）
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT voucher_type FROM vouchers WHERE id = ?")) {
            ps.setLong(1, receipt.id());
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("NORMAL", rs.getString(1));
            }
        }
    }

    @Test
    @DisplayName("VF-03: 未知種類名稱正規化為轉帳傳票")
    void testVf03_UnknownKindNormalizesToTransfer() {
        assertEquals(VoucherKind.TRANSFER, VoucherKind.fromName("其他傳票"));
        assertEquals(VoucherKind.TRANSFER, VoucherKind.fromName(null));
        assertEquals(VoucherKind.TRANSFER, VoucherKind.fromName("  "));
    }

    // ---- P0-01：公司名稱 ----

    @Test
    @DisplayName("VF-04: 公司名稱預設空字串，僅 CHECKER 可改")
    void testVf04_CompanyNameDefaultAndCheckerOnly() {
        assertEquals("", voucherService.getCompanyName());
        voucherService.setCompanyName("測試商號股份有限公司", "Bob");
        assertEquals("測試商號股份有限公司", voucherService.getCompanyName());

        assertThrows(BusinessException.class,
                () -> voucherService.setCompanyName("冒名商號", "Amy"));
        assertThrows(BusinessException.class,
                () -> voucherService.setCompanyName("冒名商號", "Charlie"));
        assertThrows(BusinessException.class,
                () -> voucherService.setCompanyName("冒名商號", "Admin"));
        assertEquals("測試商號股份有限公司", voucherService.getCompanyName());
    }

    // ---- P0-01：簽核歷程 ----

    @Test
    @DisplayName("VF-05: 過帳自動記錄制單人與審核人簽核")
    void testVf05_PostAutoRecordsPreparerAndReviewer() throws SQLException {
        Voucher posted = postedVoucher(LocalDate.now().toString(), "簽核測試", VoucherKind.TRANSFER);
        List<VoucherService.Signature> sigs = voucherService.listSignatures(posted.id());
        assertEquals(2, sigs.size());
        assertEquals("PREPARER", sigs.get(0).role());
        assertEquals("Amy", sigs.get(0).signerName());
        assertEquals("REVIEWER", sigs.get(1).role());
        assertEquals("Bob", sigs.get(1).signerName());
        assertNotNull(sigs.get(0).signedAt());
    }

    @Test
    @DisplayName("VF-06: CHECKER 可記錄第三簽核人；重複、草稿、非 CHECKER、制單人自核皆拒絕")
    void testVf06_RecordApprovalRules() throws SQLException {
        Voucher posted = postedVoucher(LocalDate.now().toString(), "核准測試", VoucherKind.TRANSFER);
        voucherService.recordApproval(posted.id(), "David", "Bob");
        List<VoucherService.Signature> sigs = voucherService.listSignatures(posted.id());
        assertEquals(3, sigs.size());
        assertEquals("APPROVER", sigs.get(2).role());
        assertEquals("David", sigs.get(2).signerName());

        assertThrows(BusinessException.class,
                () -> voucherService.recordApproval(posted.id(), "David", "Bob"),
                "同一傳票不可重複記錄核准人");
        assertThrows(BusinessException.class,
                () -> voucherService.recordApproval(posted.id(), "Amy", "Bob"),
                "核准人不得為制單人");
        assertThrows(BusinessException.class,
                () -> voucherService.recordApproval(posted.id(), "David", "Amy"),
                "僅 CHECKER 可記錄核准人");

        Voucher draft = voucherService.createDraft(LocalDate.now().toString(), "草稿",
                "Amy", List.of(entry("1101", "1000.00", "0"), entry("4101", "0", "1000.00")));
        assertThrows(BusinessException.class,
                () -> voucherService.recordApproval(draft.id(), "David", "Bob"),
                "草稿不可記錄核准人");
    }

    // ---- P0-01：傳票匯出 ----

    @Test
    @DisplayName("VF-07: 傳票 CSV／xlsx 匯出含公司名稱、種類、簽核人，且公式注入受防護")
    void testVf07_VoucherExportCsvAndXlsx() throws Exception {
        voucherService.setCompanyName("測試商號股份有限公司", "Bob");
        Voucher draft = voucherService.createDraft(LocalDate.now().toString(), "匯出測試",
                VoucherKind.RECEIPT, "Amy", List.of(
                        memoEntry("1101", "=2+2", "5000.00", "0"),
                        memoEntry("4101", "銷貨收入", "0", "5000.00")));
        voucherService.post(draft.id(), "Bob");
        voucherService.recordApproval(draft.id(), "David", "Bob");

        VoucherExportService exportService = new VoucherExportService();
        Path csv = tempDir.resolve("voucher.csv");
        exportService.exportVoucherCsv(draft.id(), csv);
        String csvText = Files.readString(csv);
        assertTrue(csvText.contains("測試商號股份有限公司"), "CSV 應帶出商業名稱");
        assertTrue(csvText.contains("收款傳票"), "CSV 應帶出傳票名稱");
        assertTrue(csvText.contains("David"), "CSV 應帶出核准人");
        assertTrue(csvText.contains("Amy"), "CSV 應帶出制單人");
        assertTrue(csvText.contains("\t=2+2"), "CSV 公式注入應以 tab 前綴中和: " + csvText);
        assertFalse(csvText.contains("\"=2+2\""), "CSV 不得出現未中和的公式儲存格");

        Path xlsx = tempDir.resolve("voucher.xlsx");
        exportService.exportVoucherXlsx(draft.id(), xlsx);
        try (Workbook wb = WorkbookFactory.create(Files.newInputStream(xlsx))) {
            var sheet = wb.getSheetAt(0);
            boolean foundEscaped = false;
            boolean foundFormula = false;
            for (var row : sheet) {
                for (var cell : row) {
                    if (cell.getCellType() == CellType.FORMULA) {
                        foundFormula = true;
                    }
                    if (cell.getCellType() == CellType.STRING
                            && cell.getStringCellValue().startsWith("'=2+2")) {
                        foundEscaped = true;
                    }
                }
            }
            assertTrue(foundEscaped, "xlsx 危險文字應加單引號前綴");
            assertFalse(foundFormula, "xlsx 不得含有公式儲存格");
        }
    }

    // ---- P0-02：必要附件規則 ----

    @Test
    @DisplayName("VF-08: 附件規則預設未啟用（種類清單為空），無附件亦可正常過帳")
    void testVf08_AttachmentRuleDefaultInactive() throws SQLException {
        VoucherService.AttachmentRule rule = voucherService.getAttachmentRule();
        assertEquals("WARN", rule.mode());
        assertTrue(rule.types().isEmpty());
        assertEquals(0L, rule.thresholdMinor());
        Voucher posted = postedVoucher(LocalDate.now().toString(), "無附件亦可過帳", VoucherKind.RECEIPT);
        assertTrue(posted.isPosted());
    }

    @Test
    @DisplayName("VF-09: WARN 模式須附附件或例外理由；ENFORCE 模式有理由亦拒絕；門檻以下不適用")
    void testVf09_AttachmentRuleWarnAndEnforce() throws SQLException {
        voucherService.setAttachmentRule("WARN", List.of("收款傳票"), 0, "Bob");

        Voucher draft = voucherService.createDraft(LocalDate.now().toString(), "收款無附件",
                VoucherKind.RECEIPT, "Amy", List.of(
                        entry("1101", "5000.00", "0"), entry("4101", "0", "5000.00")));
        BusinessException noReason = assertThrows(BusinessException.class,
                () -> voucherService.post(draft.id(), "Bob"));
        assertTrue(noReason.getMessage().contains("例外理由"), noReason.getMessage());

        voucherService.post(draft.id(), "Bob", "客戶以現金支付，發票遺失已另案登記");
        assertTrue(auditHas("ATTACH_RULE_WARN_EXCEPTION", draft.id()));
        assertEquals("POSTED", voucherDao.findById(draft.id()).orElseThrow().status());

        // ENFORCE：即使有例外理由亦拒絕
        voucherService.setAttachmentRule("ENFORCE", List.of("收款傳票"), 0, "Bob");
        Voucher draft2 = voucherService.createDraft(LocalDate.now().toString(), "收款無附件2",
                VoucherKind.RECEIPT, "Amy", List.of(
                        entry("1101", "5000.00", "0"), entry("4101", "0", "5000.00")));
        BusinessException enforced = assertThrows(BusinessException.class,
                () -> voucherService.post(draft2.id(), "Bob", "有理由也應拒絕"));
        assertTrue(enforced.getMessage().contains("拒絕過帳"), enforced.getMessage());

        // 門檻：金額未達門檻不適用規則；種類不在清單亦不適用
        voucherService.setAttachmentRule("ENFORCE", List.of("收款傳票"), 1_000_000L, "Bob");
        Voucher small = voucherService.createDraft(LocalDate.now().toString(), "小額收款",
                VoucherKind.RECEIPT, "Amy", List.of(
                        entry("1101", "5000.00", "0"), entry("4101", "0", "5000.00")));
        voucherService.post(small.id(), "Bob");
        assertEquals("POSTED", voucherDao.findById(small.id()).orElseThrow().status());

        Voucher otherKind = voucherService.createDraft(LocalDate.now().toString(), "轉帳無附件",
                VoucherKind.TRANSFER, "Amy", List.of(
                        entry("1101", "5000.00", "0"), entry("4101", "0", "5000.00")));
        voucherService.post(otherKind.id(), "Bob");
        assertEquals("POSTED", voucherDao.findById(otherKind.id()).orElseThrow().status());
    }

    @Test
    @DisplayName("VF-10: 附件規則設定僅 CHECKER 可改，模式與種類須合法")
    void testVf10_AttachmentRuleSettingValidation() {
        assertThrows(BusinessException.class,
                () -> voucherService.setAttachmentRule("WARN", List.of("收款傳票"), 0, "Amy"));
        assertThrows(BusinessException.class,
                () -> voucherService.setAttachmentRule("BLOCK", List.of("收款傳票"), 0, "Bob"));
        assertThrows(BusinessException.class,
                () -> voucherService.setAttachmentRule("WARN", List.of("其他傳票"), 0, "Bob"));
        assertThrows(BusinessException.class,
                () -> voucherService.setAttachmentRule("WARN", List.of("收款傳票"), -1, "Bob"));
    }

    // ---- P0-02：已過帳附件作廢閘門 ----

    @Test
    @DisplayName("VF-11: 草稿附件作廢維持原規則；已過帳附件作廢須 CHECKER＋理由（作廢非銷毀，不經保存年限閘門）")
    void testVf11_VoidAttachmentPostedVoucherGate() throws Exception {
        String today = LocalDate.now().toString();

        // 草稿附件：MAKER 作廢仍可（原規則）
        Voucher draft = voucherService.createDraft(today, "草稿附件",
                "Amy", List.of(entry("1101", "1000.00", "0"), entry("4101", "0", "1000.00")));
        Path src1 = tempDir.resolve("inv1.txt");
        Files.writeString(src1, "invoice-content-1");
        var att1 = attachmentService.addAttachment(draft.id(), src1, "INV-1", today, "草稿發票", "Amy");
        attachmentService.voidAttachment(att1.id(), "繕寫錯誤", "Amy");
        assertEquals("VOID", attachmentService.listByVoucher(draft.id()).get(0).status());

        // 已過帳附件：MAKER 作廢拒絕（須 CHECKER）；CHECKER＋理由可作廢
        // （作廢不是銷毀，檔案保留、狀態改 VOID，故不經保存年限屆滿閘門；
        // 保存年限閘門只約束真正刪除檔案的核准銷毀路徑）
        Voucher posted = postedVoucher(today, "已過帳附件", VoucherKind.TRANSFER);
        Path src2 = tempDir.resolve("inv2.txt");
        Files.writeString(src2, "invoice-content-2");
        var att2 = attachmentService.addAttachment(posted.id(), src2, "INV-2", today, "已過帳發票", "Amy");
        BusinessException makerDenied = assertThrows(BusinessException.class,
                () -> attachmentService.voidAttachment(att2.id(), "欲作廢", "Amy"));
        assertTrue(makerDenied.getMessage().contains("CHECKER"), makerDenied.getMessage());
        attachmentService.voidAttachment(att2.id(), "繕寫錯誤重開", "Bob");
        assertEquals("VOID", attachmentService.listByVoucher(posted.id()).get(0).status());
    }
}
