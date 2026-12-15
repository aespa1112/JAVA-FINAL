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
import com.ledger.model.VoucherEntry;
import com.ledger.service.AttachmentService;
import com.ledger.service.SignatureImageService;
import com.ledger.service.SignatureImageService.SignatureVerification;
import com.ledger.service.SignatureImageService.UserSignature;
import com.ledger.service.SignatureImageService.VerificationStatus;
import com.ledger.service.SignatureImageService.VoucherSignatureView;
import com.ledger.service.VoucherExportService;
import com.ledger.service.VoucherService;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/**
 * K 批簽名圖檔測試（schema v14）：上傳／更換版本、本人強制、格式
 * 驗證、制單／審核快照時點、無簽名不阻斷、竄改／遺失驗證、匯出欄位。
 * 測試圖檔以程式產生最小 PNG／JPEG bytes，不放二進位 fixture。
 * 簽名圖檔為內部簽核圖檔，不是政府 CA 電子簽章。
 */
public class SignatureImageTest {

    private static final String TEST_DB_PATH = "data/test_signature_image.db";
    private static final Path SIGNATURE_DIR =
            Paths.get("attachments", "test_signature_image");

    private VoucherService voucherService;
    private VoucherDao voucherDao;
    private AccountDao accountDao;
    private SignatureImageService signatureService;
    private VoucherExportService exportService;
    private String previousKeystoreProp;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws Exception {
        DbManager.closeCurrent();
        deleteDbFiles(TEST_DB_PATH);
        deleteTree(SIGNATURE_DIR);
        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        previousKeystoreProp = System.getProperty("ledger.hmac.keystore.path");
        System.setProperty("ledger.hmac.keystore.path",
                tempDir.resolve("keystore").resolve("keys.properties").toString());
        DbManager.switchDatabase(TEST_DB_PATH);

        voucherDao = new VoucherDao();
        accountDao = new AccountDao();
        voucherService = new VoucherService(voucherDao, new FiscalPeriodDao(),
                new AuditDao(), accountDao);
        signatureService = new SignatureImageService();
        exportService = new VoucherExportService();
    }

    @AfterEach
    void tearDown() throws IOException {
        SessionContext.clear();
        DbManager.closeCurrent();
        if (previousKeystoreProp == null) {
            System.clearProperty("ledger.hmac.keystore.path");
        } else {
            System.setProperty("ledger.hmac.keystore.path", previousKeystoreProp);
        }
        deleteTree(SIGNATURE_DIR);
    }

    // ---- helpers ----

    private static void deleteDbFiles(String path) throws IOException {
        Files.deleteIfExists(Paths.get(path));
        Files.deleteIfExists(Paths.get(path + "-wal"));
        Files.deleteIfExists(Paths.get(path + "-shm"));
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    /** 以程式產生簽名圖 bytes（不同 seed 畫不同筆跡，雜湊不同）。 */
    private static byte[] imageBytes(String format, int seed) throws IOException {
        BufferedImage image = new BufferedImage(160, 60, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 160, 60);
        g.setColor(new Color(20 + seed * 40 % 200, 30, 120));
        g.drawLine(10, 45 - seed * 3, 60, 15 + seed * 2);
        g.drawLine(60, 15 + seed * 2, 110, 45);
        g.drawLine(110, 45, 150, 20 + seed);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, format, out), "ImageIO 應支援 " + format);
        return out.toByteArray();
    }

    private VoucherEntry entry(String accountCode, String debitStr, String creditStr)
            throws SQLException {
        Account acc = accountDao.findByCode(accountCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account: " + accountCode));
        return new VoucherEntry(0, acc.id(), "簽名測試分錄",
                new BigDecimal(debitStr), new BigDecimal(creditStr));
    }

    private Voucher draftByAmy(String summary) throws SQLException {
        return voucherService.createDraft(LocalDate.now().toString(), summary, "Amy",
                List.of(entry("1101", "1000.00", "0"), entry("4101", "0", "1000.00")));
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

    // ---- 上傳／更換 ----

    @Test
    @DisplayName("K-01: 上傳與更換版本遞增、舊版保留、審計記錄")
    void uploadAndReplaceKeepsVersions() throws Exception {
        UserSignature v1 = signatureService.uploadOwnSignature(
                imageBytes("png", 1), "amy-signature.png", "Amy");
        assertEquals(1, v1.version());
        assertEquals("Amy", v1.username());
        assertEquals("image/png", v1.contentType());
        assertTrue(Files.exists(Paths.get(v1.storedPath())));
        assertEquals(AttachmentService.sha256Hex(Paths.get(v1.storedPath())), v1.sha256Hex());
        assertTrue(auditHas("SIGNATURE_IMAGE_UPLOAD", v1.id()));

        UserSignature v2 = signatureService.uploadOwnSignature(
                imageBytes("jpeg", 2), "amy-signature.jpg", "Amy");
        assertEquals(2, v2.version());
        assertEquals("image/jpeg", v2.contentType());
        assertTrue(auditHas("SIGNATURE_IMAGE_REPLACE", v2.id()));

        List<UserSignature> versions = signatureService.listOwnSignatureVersions("Amy");
        assertEquals(2, versions.size(), "更換保留舊版本");
        assertEquals(1, versions.get(0).version());
        assertTrue(Files.exists(Paths.get(versions.get(0).storedPath())), "舊版圖檔保留");
        assertEquals(2, signatureService.currentOwnSignature("Amy").orElseThrow().version());
        assertArrayEquals(Files.readAllBytes(Paths.get(v2.storedPath())),
                signatureService.readSignatureImage(v2));
    }

    @Test
    @DisplayName("K-02: 代他人上傳拒絕（ADMIN 亦然）、AUDITOR 不上傳、Session 身分強制")
    void uploadForOthersRejected() throws Exception {
        byte[] png = imageBytes("png", 1);
        // 代他人上傳
        assertThrows(BusinessException.class,
                () -> signatureService.uploadSignatureFor("Bob", png, "sig.png", "Amy"));
        // ADMIN 代他人與上傳自己皆拒絕（僅人員管理）
        assertThrows(BusinessException.class,
                () -> signatureService.uploadSignatureFor("Amy", png, "sig.png", "Admin"));
        assertThrows(BusinessException.class,
                () -> signatureService.uploadOwnSignature(png, "sig.png", "Admin"));
        // AUDITOR 唯讀不上傳
        assertThrows(BusinessException.class,
                () -> signatureService.uploadOwnSignature(png, "sig.png", "Charlie"));
        assertTrue(signatureService.currentOwnSignature("Amy").isEmpty());
        assertTrue(signatureService.currentOwnSignature("Bob").isEmpty());

        // 已登入 Session 身分強制：登入 Bob 不可用 Amy 名義上傳
        SessionContext.setUser("Bob", "Bob");
        try {
            assertThrows(BusinessException.class,
                    () -> signatureService.uploadOwnSignature(png, "sig.png", "Amy"));
            UserSignature own = signatureService.uploadOwnSignature(png, "sig.png", "Bob");
            assertEquals("Bob", own.username());
        } finally {
            SessionContext.clear();
            SessionContext.enableTestIdentityProvider("Amy");
        }
    }

    @Test
    @DisplayName("K-03: 非圖檔／副檔名不符／超大／尺寸不合理／損毀圖檔拒絕")
    void invalidImagesRejected() throws Exception {
        byte[] png = imageBytes("png", 1);
        // 非圖檔（文字冒充 .png，magic bytes 不符）
        assertThrows(BusinessException.class, () -> signatureService.uploadOwnSignature(
                "not an image".getBytes(StandardCharsets.UTF_8), "sig.png", "Amy"));
        // 副檔名與實際格式不符
        assertThrows(BusinessException.class,
                () -> signatureService.uploadOwnSignature(png, "sig.jpg", "Amy"));
        assertThrows(BusinessException.class,
                () -> signatureService.uploadOwnSignature(imageBytes("jpeg", 1), "sig.png", "Amy"));
        // 超過 512KB
        byte[] oversized = new byte[(int) SignatureImageService.MAX_FILE_SIZE_BYTES + 1];
        System.arraycopy(png, 0, oversized, 0, png.length);
        BusinessException tooBig = assertThrows(BusinessException.class,
                () -> signatureService.uploadOwnSignature(oversized, "sig.png", "Amy"));
        assertTrue(tooBig.getMessage().contains("512KB"), tooBig.getMessage());
        // 尺寸不合理（寬度超過上限）
        BufferedImage wide = new BufferedImage(
                SignatureImageService.MAX_DIMENSION_PX + 1, 10, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream wideOut = new ByteArrayOutputStream();
        ImageIO.write(wide, "png", wideOut);
        assertThrows(BusinessException.class, () -> signatureService.uploadOwnSignature(
                wideOut.toByteArray(), "sig.png", "Amy"));
        // magic bytes 正確但內容損毀
        byte[] corrupt = new byte[64];
        System.arraycopy(png, 0, corrupt, 0, 8);
        assertThrows(BusinessException.class,
                () -> signatureService.uploadOwnSignature(corrupt, "sig.png", "Amy"));
        assertTrue(signatureService.currentOwnSignature("Amy").isEmpty(),
                "拒絕的上傳不可留下版本紀錄");
    }

    // ---- 快照時點 ----

    @Test
    @DisplayName("K-04: 制單快照於建草稿、審核快照於過帳、更換後已過帳快照不變")
    void snapshotTimingAndImmutability() throws Exception {
        UserSignature amyV1 = signatureService.uploadOwnSignature(
                imageBytes("png", 1), "amy.png", "Amy");
        signatureService.uploadOwnSignature(imageBytes("png", 2), "bob.png", "Bob");

        Voucher draft = draftByAmy("快照時點測試");
        assertEquals(amyV1.id(), draft.preparerSignatureId());
        assertEquals(1, draft.preparerSignatureVersion());
        assertEquals(amyV1.sha256Hex(), draft.preparerSignatureSha256());
        assertNull(draft.reviewerSignatureId(), "草稿尚無審核快照");
        assertNull(draft.reviewerSignatureSha256());

        // 過帳前雙方更換簽名：制單快照維持建草稿當下 v1，
        // 審核快照採過帳當下 Bob v2。
        signatureService.uploadOwnSignature(imageBytes("png", 3), "amy.png", "Amy");
        UserSignature bobV2 = signatureService.uploadOwnSignature(
                imageBytes("png", 4), "bob.png", "Bob");
        voucherService.post(draft.id(), "Bob");

        Voucher posted = voucherDao.findById(draft.id()).orElseThrow();
        assertEquals(1, posted.preparerSignatureVersion(), "制單快照為建草稿當下版本");
        assertEquals(amyV1.sha256Hex(), posted.preparerSignatureSha256());
        assertEquals(bobV2.id(), posted.reviewerSignatureId());
        assertEquals(2, posted.reviewerSignatureVersion(), "審核快照為過帳當下版本");
        assertEquals(bobV2.sha256Hex(), posted.reviewerSignatureSha256());

        // 過帳後再更換簽名，已過帳傳票快照不變
        signatureService.uploadOwnSignature(imageBytes("png", 5), "amy.png", "Amy");
        signatureService.uploadOwnSignature(imageBytes("png", 6), "bob.png", "Bob");
        Voucher reloaded = voucherDao.findById(draft.id()).orElseThrow();
        assertEquals(posted.preparerSignatureId(), reloaded.preparerSignatureId());
        assertEquals(posted.preparerSignatureSha256(), reloaded.preparerSignatureSha256());
        assertEquals(posted.reviewerSignatureId(), reloaded.reviewerSignatureId());
        assertEquals(posted.reviewerSignatureSha256(), reloaded.reviewerSignatureSha256());

        List<SignatureVerification> results =
                signatureService.verifyVoucherSignatures(draft.id());
        assertEquals(VerificationStatus.VERIFIED, results.get(0).status());
        assertEquals(VerificationStatus.VERIFIED, results.get(1).status());
        List<VoucherSignatureView> views = signatureService.voucherSignatureViews(draft.id());
        assertTrue(views.get(0).configured());
        assertNotNull(views.get(0).imageBytes());
        assertNotNull(views.get(1).imageBytes());
    }

    @Test
    @DisplayName("K-05: 草稿修改保留建立時制單快照、不重新快照")
    void updateDraftKeepsPreparerSnapshot() throws Exception {
        signatureService.uploadOwnSignature(imageBytes("png", 1), "amy.png", "Amy");
        Voucher draft = draftByAmy("草稿修改快照");
        signatureService.uploadOwnSignature(imageBytes("png", 2), "amy.png", "Amy");
        voucherService.updateDraft(draft.id(), LocalDate.now().toString(), "草稿修改快照（改）",
                "Amy", List.of(entry("1101", "2000.00", "0"), entry("4101", "0", "2000.00")));
        Voucher reloaded = voucherDao.findById(draft.id()).orElseThrow();
        assertEquals(1, reloaded.preparerSignatureVersion());
        assertEquals(draft.preparerSignatureSha256(), reloaded.preparerSignatureSha256());
    }

    @Test
    @DisplayName("K-06: 無簽名可制單過帳、快照留空、檢視明示未設定")
    void noSignatureDoesNotBlock() throws Exception {
        Voucher draft = draftByAmy("無簽名測試");
        assertNull(draft.preparerSignatureId());
        assertFalse(draft.hasPreparerSignature());
        voucherService.post(draft.id(), "Bob");
        Voucher posted = voucherDao.findById(draft.id()).orElseThrow();
        assertTrue(posted.isPosted());
        assertNull(posted.reviewerSignatureId());
        assertFalse(posted.hasReviewerSignature());

        List<SignatureVerification> results =
                signatureService.verifyVoucherSignatures(draft.id());
        assertEquals(VerificationStatus.NOT_SET, results.get(0).status());
        assertEquals(VerificationStatus.NOT_SET, results.get(1).status());
        List<VoucherSignatureView> views = signatureService.voucherSignatureViews(draft.id());
        assertFalse(views.get(0).configured());
        assertEquals(SignatureImageService.NOT_SET_LABEL, views.get(0).message());
        assertNull(views.get(0).imageBytes());
    }

    @Test
    @DisplayName("K-07: 沖銷傳票制單／審核簽名比照一般傳票快照")
    void reversalVoucherSnapshots() throws Exception {
        signatureService.uploadOwnSignature(imageBytes("png", 1), "amy.png", "Amy");
        signatureService.uploadOwnSignature(imageBytes("png", 2), "bob.png", "Bob");
        UserSignature davidV1 = signatureService.uploadOwnSignature(
                imageBytes("png", 3), "david.png", "David");
        Voucher draft = draftByAmy("沖銷快照測試");
        voucherService.post(draft.id(), "Bob");

        Voucher reversal = voucherService.reverse(draft.id(), "金額誤植", "Bob");
        assertEquals("Amy", reversal.preparer());
        assertEquals(1, reversal.preparerSignatureVersion(),
                "沖銷草稿快照原制單人目前簽名");
        assertNotNull(reversal.preparerSignatureSha256());
        // 發起人 Bob 不可自行過帳，由第二位 CHECKER David 過帳
        voucherService.post(reversal.id(), "David");
        Voucher postedReversal = voucherDao.findById(reversal.id()).orElseThrow();
        assertEquals(davidV1.id(), postedReversal.reviewerSignatureId());
        assertEquals(davidV1.sha256Hex(), postedReversal.reviewerSignatureSha256());
    }

    // ---- 竄改／遺失驗證 ----

    @Test
    @DisplayName("K-08: 圖檔竄改與遺失驗證明示、檢視不給圖")
    void tamperAndMissingDetected() throws Exception {
        UserSignature amyV1 = signatureService.uploadOwnSignature(
                imageBytes("png", 1), "amy.png", "Amy");
        UserSignature bobV1 = signatureService.uploadOwnSignature(
                imageBytes("png", 2), "bob.png", "Bob");
        Voucher draft = draftByAmy("竄改驗證測試");
        voucherService.post(draft.id(), "Bob");
        assertEquals(VerificationStatus.VERIFIED,
                signatureService.verifyVoucherSignatures(draft.id()).get(0).status());

        // 竄改制單簽名圖檔內容
        Files.write(Paths.get(amyV1.storedPath()), imageBytes("png", 9));
        // 刪除審核簽名圖檔
        Files.delete(Paths.get(bobV1.storedPath()));

        List<SignatureVerification> results =
                signatureService.verifyVoucherSignatures(draft.id());
        assertEquals(VerificationStatus.HASH_MISMATCH, results.get(0).status());
        assertNotNull(results.get(0).actualSha256());
        assertEquals(VerificationStatus.FILE_MISSING, results.get(1).status());
        List<VoucherSignatureView> views = signatureService.voucherSignatureViews(draft.id());
        assertNull(views.get(0).imageBytes(), "疑似竄改圖檔不呈現");
        assertNull(views.get(1).imageBytes());
        assertThrows(BusinessException.class,
                () -> signatureService.readSignatureImage(amyV1));
    }

    @Test
    @DisplayName("K-09: HMAC 紀錄竄改驗證明示（繞 trigger 改紀錄仍被抓）")
    void hmacTamperDetected() throws Exception {
        signatureService.uploadOwnSignature(imageBytes("png", 1), "amy.png", "Amy");
        UserSignature davidV1 = signatureService.uploadOwnSignature(
                imageBytes("png", 2), "david.png", "David");
        Voucher draft = draftByAmy("HMAC 竄改測試");
        voucherService.post(draft.id(), "David");
        assertEquals(VerificationStatus.VERIFIED,
                signatureService.verifyVoucherSignatures(draft.id()).get(1).status());

        // 模擬攻擊者直接改 DB：先移除不可變 trigger 再改 HMAC 紀錄
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertThrows(SQLException.class, () -> st.execute(
                    "UPDATE user_signatures SET hmac_signature = 'x' WHERE id = "
                            + davidV1.id()), "版本列不可 UPDATE");
            assertThrows(SQLException.class, () -> st.execute(
                    "DELETE FROM user_signatures WHERE id = " + davidV1.id()),
                    "版本列不可 DELETE");
            st.execute("DROP TRIGGER trg_user_signatures_no_update");
            st.execute("UPDATE user_signatures SET hmac_signature = '"
                    + "0".repeat(64) + "' WHERE id = " + davidV1.id());
        }
        List<SignatureVerification> results =
                signatureService.verifyVoucherSignatures(draft.id());
        assertEquals(VerificationStatus.VERIFIED, results.get(0).status());
        assertEquals(VerificationStatus.HMAC_MISMATCH, results.get(1).status());
    }

    // ---- 匯出 ----

    @Test
    @DisplayName("K-10: 單張與批次匯出含簽名版本／雜湊欄位，xlsx 不嵌入圖片")
    void exportContainsSignatureFields() throws Exception {
        UserSignature amyV1 = signatureService.uploadOwnSignature(
                imageBytes("png", 1), "amy.png", "Amy");
        UserSignature bobV1 = signatureService.uploadOwnSignature(
                imageBytes("png", 2), "bob.png", "Bob");
        Voucher draft = draftByAmy("匯出簽名測試");
        voucherService.post(draft.id(), "Bob");

        Path csv = tempDir.resolve("voucher.csv");
        exportService.exportVoucherCsv(draft.id(), csv);
        String csvText = Files.readString(csv, StandardCharsets.UTF_8);
        assertTrue(csvText.contains("制單簽名版本"), csvText);
        assertTrue(csvText.contains("制單簽名SHA-256"), csvText);
        assertTrue(csvText.contains("審核簽名版本"), csvText);
        assertTrue(csvText.contains("審核簽名SHA-256"), csvText);
        assertTrue(csvText.contains("v1"), csvText);
        assertTrue(csvText.contains(amyV1.sha256Hex()), csvText);
        assertTrue(csvText.contains(bobV1.sha256Hex()), csvText);

        Path xlsx = tempDir.resolve("voucher.xlsx");
        exportService.exportVoucherXlsx(draft.id(), xlsx);
        try (Workbook wb = WorkbookFactory.create(xlsx.toFile())) {
            XSSFSheet sheet = (XSSFSheet) wb.getSheetAt(0);
            StringBuilder all = new StringBuilder();
            sheet.forEach(row -> row.forEach(cell -> all.append(cell.toString()).append('|')));
            assertTrue(all.toString().contains("制單簽名SHA-256"), all.toString());
            assertTrue(all.toString().contains(amyV1.sha256Hex()), all.toString());
            assertTrue(all.toString().contains(bobV1.sha256Hex()), all.toString());
            assertTrue(sheet.getDrawingPatriarch() == null
                            || sheet.getDrawingPatriarch().getShapes().isEmpty(),
                    "xlsx 不嵌入簽名圖片");
        }

        String today = LocalDate.now().toString();
        Path batchCsv = tempDir.resolve("batch.csv");
        assertEquals(1, exportService.exportVouchersCsv(today, today, batchCsv));
        String batchText = Files.readString(batchCsv, StandardCharsets.UTF_8);
        assertTrue(batchText.contains(amyV1.sha256Hex()), batchText);
        assertTrue(batchText.contains(bobV1.sha256Hex()), batchText);

        // 未設定簽名的傳票匯出明示未設定
        Voucher unsigned = draftByAmy("匯出未設定測試");
        // Amy 已有簽名，改以快照為空驗證標示：直接查匯出列含版本，
        // 未設定標示由無簽名情境（K-06）與標籤常數保證；此處驗證
        // 審核未過帳時明示未設定。
        Path unsignedCsv = tempDir.resolve("unsigned.csv");
        exportService.exportVoucherCsv(unsigned.id(), unsignedCsv);
        String unsignedText = Files.readString(unsignedCsv, StandardCharsets.UTF_8);
        assertTrue(unsignedText.contains(SignatureImageService.NOT_SET_LABEL), unsignedText);
    }
}
