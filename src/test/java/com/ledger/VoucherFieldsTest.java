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
    @DisplayName("VF-04: 公司名稱測試模式種子為測試公司（AJ 批），僅 CHECKER 可改")
    void testVf04_CompanyNameDefaultAndCheckerOnly() {
        // AJ 批斷言變更（揭露）：公司名稱過帳強制後，測試模式新帳套種入
        // company_name='測試公司（TEST）'（DbManager.seedNewDatabaseDefaults
        // 僅測試模式；正式新帳套不種、空白待填），原「預設空字串」改為
        // 種子值；CHECKER 可清除為空（清除後過帳將被拒，見 BatchAiAjTest）。
        assertEquals("測試公司（TEST）", voucherService.getCompanyName());
        voucherService.setCompanyName("", "Bob");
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
        // AG 批：全新帳套收款傳票預設須附件，WARN 模式以例外理由過帳
        voucherService.post(draft.id(), "Bob", "匯出測試，原始憑證另行保管");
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
    @DisplayName("VF-08: AG 批全新帳套附件規則預設啟用（WARN＋收款／付款），無附件須例外理由；轉帳不適用")
    void testVf08_AttachmentRuleDefaultActiveOnNewDatabase() throws SQLException {
        // 本測試每案以全新 DB 起始＝新帳套，初始化即寫入預設規則。
        // 既有帳套未設定維持未啟用，見 BatchAgTest。
        VoucherService.AttachmentRule rule = voucherService.getAttachmentRule();
        assertEquals("WARN", rule.mode());
        assertEquals(List.of("收款傳票", "付款傳票"), rule.types());
        assertEquals(0L, rule.thresholdMinor());

        Voucher receipt = voucherService.createDraft(LocalDate.now().toString(), "收款無附件",
                VoucherKind.RECEIPT, "Amy", List.of(
                        entry("1101", "5000.00", "0"), entry("4101", "0", "5000.00")));
        BusinessException noReason = assertThrows(BusinessException.class,
                () -> voucherService.post(receipt.id(), "Bob"));
        assertTrue(noReason.getMessage().contains("例外理由"), noReason.getMessage());
        voucherService.post(receipt.id(), "Bob", "原始憑證另行保管，索引編號另案登記");
        assertTrue(voucherDao.findById(receipt.id()).orElseThrow().isPosted());
        assertTrue(auditHas("ATTACH_RULE_WARN_EXCEPTION", receipt.id()));

        // 轉帳傳票不在預設種類內，無附件、無理由亦可過帳
        Voucher transfer = postedVoucher(LocalDate.now().toString(), "轉帳無附件", VoucherKind.TRANSFER);
        assertTrue(transfer.isPosted());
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

    // ------------------------------------------------------------------
    // VF-12：公司名稱逐張快照（E1／E2）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("VF-12: 建立傳票快照公司名稱，公司改名不影響舊傳票；未設定建立只警告、過帳拒絕（AJ 批）")
    void testVF12_CompanyNameSnapshot() throws Exception {
        String today = LocalDate.now().toString();

        // AJ 批斷言變更（揭露）：測試模式新帳套種入測試公司名稱，
        // 先由 CHECKER 清除以模擬未設定；警告文字改為強制敘述
        // （未設定前不得過帳），建立仍只警告不阻擋。
        voucherService.setCompanyName("", "Bob");
        // 未設定：警告存在、建立不被阻擋、快照為空、警告寫入審計
        assertTrue(voucherService.companyNameWarning().isPresent(), "未設定應有警告");
        assertTrue(voucherService.companyNameWarning().orElseThrow().contains("不得過帳"),
                "AJ 批警告應明示未設定前不得過帳");
        Voucher noName = voucherService.createDraft(today, "VF12 未設定公司名稱", VoucherKind.TRANSFER, "Amy",
                List.of(entry("1101", "1000.00", "0"), entry("4101", "0", "1000.00")));
        assertEquals("", noName.companyName(), "未設定時快照為空字串");
        assertTrue(auditHas("COMPANY_NAME_MISSING_WARNING", noName.id()), "警告應寫入審計");

        // 設定後建立：快照帶入、無警告
        voucherService.setCompanyName("甲公司股份有限公司", "Bob");
        assertTrue(voucherService.companyNameWarning().isEmpty(), "已設定不應警告");
        Voucher withName = voucherService.createDraft(today, "VF12 已設定公司名稱", VoucherKind.RECEIPT, "Amy",
                List.of(entry("1101", "2000.00", "0"), entry("4101", "0", "2000.00")));
        assertEquals("甲公司股份有限公司", withName.companyName());
        assertEquals("甲公司股份有限公司",
                voucherDao.findById(withName.id()).orElseThrow().companyName(), "DAO 讀回快照");

        // 公司改名後：舊傳票快照不變，新傳票用新名稱
        voucherService.setCompanyName("乙公司股份有限公司", "Bob");
        assertEquals("甲公司股份有限公司",
                voucherDao.findById(withName.id()).orElseThrow().companyName(), "改名不影響舊傳票");
        Voucher renamed = voucherService.createDraft(today, "VF12 改名後", VoucherKind.PAYMENT, "Amy",
                List.of(entry("1101", "3000.00", "0"), entry("4101", "0", "3000.00")));
        assertEquals("乙公司股份有限公司", renamed.companyName());
    }

    // ------------------------------------------------------------------
    // VF-13：voucher_type 貫穿 Model／DAO 查詢（E3）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("VF-13: voucher_type 進 Model／DAO 讀寫與查詢過濾，傳票種類並存")
    void testVF13_VoucherTypeThroughDao() throws Exception {
        String today = LocalDate.now().toString();
        voucherService.setCompanyName("丙公司", "Bob");
        Voucher normal = voucherService.createDraft(today, "VF13 一般傳票", VoucherKind.RECEIPT, "Amy",
                List.of(entry("1101", "1000.00", "0"), entry("4101", "0", "1000.00")));
        assertEquals("NORMAL", normal.voucherType());
        assertEquals("收款傳票", normal.voucherName());

        // 模擬年結傳票（內部類型由年結流程寫入；此處直接標記草稿驗證 DAO 貫穿）
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE vouchers SET voucher_type = 'YEAR_END_CLOSE' WHERE id = ?")) {
            ps.setLong(1, normal.id());
            ps.executeUpdate();
        }
        Voucher reloaded = voucherDao.findById(normal.id()).orElseThrow();
        assertEquals("YEAR_END_CLOSE", reloaded.voucherType(), "DAO 讀回 voucher_type");
        assertEquals("收款傳票", reloaded.voucherName(), "種類名稱與內部類型並存");
        assertEquals("丙公司", reloaded.companyName());

        try (Connection conn = DbManager.get()) {
            List<Voucher> closes = voucherDao.findAll(conn, null, null, null, null, "YEAR_END_CLOSE");
            assertEquals(1, closes.size(), "以 voucher_type 過濾應只回年結傳票");
            assertEquals(normal.id(), closes.get(0).id());
            List<Voucher> normals = voucherDao.findAll(conn, null, null, null, null, "NORMAL");
            assertTrue(normals.stream().noneMatch(v -> v.id().equals(normal.id())),
                    "NORMAL 過濾不應含年結傳票");
        }
        assertEquals("NORMAL", Voucher.normalizeVoucherType("bogus"), "未知類型正規化為 NORMAL");
        assertEquals("NORMAL", Voucher.normalizeVoucherType(null));
    }

    // ------------------------------------------------------------------
    // VF-14：批次匯出（E4）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("VF-14: 批次匯出 CSV／xlsx 含公司名稱快照、種類、voucher_type，公式注入防護")
    void testVF14_BatchExport() throws Exception {
        voucherService.setCompanyName("丁公司股份有限公司", "Bob");
        String today = LocalDate.now().toString();
        String yesterday = LocalDate.now().minusDays(1).toString();
        voucherService.createDraft(yesterday, "VF14 收款", VoucherKind.RECEIPT, "Amy",
                List.of(memoEntry("1101", "=2+2 公式注入測試", "1000.00", "0"),
                        entry("4101", "0", "1000.00")));
        voucherService.createDraft(today, "VF14 付款", VoucherKind.PAYMENT, "Amy",
                List.of(entry("5101", "500.00", "0"), entry("1101", "0", "500.00")));
        // 區間外傳票不應入檔
        voucherService.createDraft(LocalDate.now().minusDays(40).toString(), "VF14 區間外",
                VoucherKind.TRANSFER, "Amy",
                List.of(entry("1101", "100.00", "0"), entry("4101", "0", "100.00")));

        VoucherExportService exportService = new VoucherExportService(voucherDao, voucherService);
        Path csv = tempDir.resolve("batch.csv");
        int count = exportService.exportVouchersCsv(yesterday, today, csv);
        assertEquals(2, count, "區間內應匯出 2 張");
        String csvText = Files.readString(csv);
        assertTrue(csvText.contains("丁公司股份有限公司"), "CSV 應含公司名稱快照");
        assertTrue(csvText.contains("收款傳票") && csvText.contains("付款傳票"), "CSV 應含傳票種類");
        assertTrue(csvText.contains("NORMAL"), "CSV 應含 voucher_type");
        assertTrue(csvText.contains("公司名稱") && csvText.contains("傳票類型"), "CSV 應含表頭列");
        assertFalse(csvText.contains("VF14 區間外"), "區間外傳票不應入檔");
        assertTrue(csvText.contains("\t=2+2"), "公式注入應以 tab 前綴中和");

        Path xlsx = tempDir.resolve("batch.xlsx");
        assertEquals(2, exportService.exportVouchersXlsx(yesterday, today, xlsx));
        try (Workbook wb = WorkbookFactory.create(xlsx.toFile())) {
            var sheet = wb.getSheetAt(0);
            StringBuilder all = new StringBuilder();
            sheet.forEach(row -> row.forEach(cell -> all.append(cell.toString()).append("|")));
            assertTrue(all.toString().contains("丁公司股份有限公司"), "xlsx 應含公司名稱快照");
            assertTrue(all.toString().contains("NORMAL"), "xlsx 應含 voucher_type");
            assertTrue(all.toString().contains("'=2+2"), "xlsx 公式注入應以單引號中和");
        }

        // 空區間：回傳 0、檔案僅含表頭；不合法區間拒絕
        Path empty = tempDir.resolve("empty.csv");
        assertEquals(0, exportService.exportVouchersCsv("2020-01-01", "2020-01-31", empty));
        assertTrue(Files.readString(empty).contains("公司名稱"));
        assertThrows(BusinessException.class,
                () -> exportService.exportVouchersCsv(today, yesterday, tempDir.resolve("bad.csv")));
    }

    // ------------------------------------------------------------------
    // VF-15：統一編號設定（N1，system_meta company_tax_id）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("VF-15: 統一編號設定僅 CHECKER、檢查碼驗證、審計、未設定警告與清除")
    void testVF15_CompanyTaxIdSetting() throws Exception {
        // 未設定：空字串＋警告（不發明統編值，稅務匯出維持人工輸入）
        assertEquals("", voucherService.getCompanyTaxId());
        assertTrue(voucherService.companyTaxIdWarning().isPresent(), "未設定應有警告");

        // MAKER 不可設定（職責分離白名單，服務層強制）
        assertThrows(BusinessException.class,
                () -> voucherService.setCompanyTaxId("22099131", "Amy"));
        assertEquals("", voucherService.getCompanyTaxId(), "拒絕後設定不變");

        // CHECKER 設定檢查碼不通過的統編：拒絕並指出該統編，設定不變
        BusinessException bad = assertThrows(BusinessException.class,
                () -> voucherService.setCompanyTaxId("12345678", "Bob"));
        assertTrue(bad.getMessage().contains("檢查碼"), bad.getMessage());
        assertTrue(bad.getMessage().contains("12345678"), bad.getMessage());
        assertEquals("", voucherService.getCompanyTaxId());

        // CHECKER 設定檢查碼通過的統編：儲存、警告消失、寫審計
        voucherService.setCompanyTaxId(" 22099131 ", "Bob");
        assertEquals("22099131", voucherService.getCompanyTaxId());
        assertTrue(voucherService.companyTaxIdWarning().isEmpty(), "已設定不應警告");
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM audit_log WHERE action = 'COMPANY_TAX_ID_SET' "
                             + "AND new_data LIKE '%company_tax_id=22099131%'")) {
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next() && rs.getLong(1) >= 1, "應寫入 COMPANY_TAX_ID_SET 審計");
            }
        }

        // 清除設定（空字串）：回到未設定＋警告
        voucherService.setCompanyTaxId("", "Bob");
        assertEquals("", voucherService.getCompanyTaxId());
        assertTrue(voucherService.companyTaxIdWarning().isPresent());
    }
}
