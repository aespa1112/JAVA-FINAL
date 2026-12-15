package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.DestructionExecutionService;
import com.ledger.service.SignatureImageService;
import com.ledger.service.SignatureImageService.UserSignature;
import com.ledger.service.SignatureImageService.VerificationStatus;
import com.ledger.service.VoucherService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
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

import static org.junit.jupiter.api.Assertions.*;

/**
 * L5 簽名圖檔保存／銷毀政策測試（schema v15 區段 3）：被傳票引用
 * 版本不得銷毀（三時點重驗）、未引用版本經雙人 SIGNATURE 批次
 * 銷毀、現行版本銷毀後視為未設定且不回退舊版、執行人不得為
 * 申請人（L6 一併適用）、部分失敗重跑、DESTROYED 驗證狀態。
 * 簽名為內部簽核圖檔，不是政府 CA 電子簽章。
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class SignatureDestructionTest {

    private static final String TEST_DB_PATH = "data/test_signature_destruction.db";
    private static final Path SIGNATURE_DIR =
            Paths.get("attachments", "test_signature_destruction");
    private static final Path BACKUP_DIR = Paths.get("backup-test-signature-destruction");

    private VoucherService voucherService;
    private VoucherDao voucherDao;
    private AccountDao accountDao;
    private AuditDao auditDao;
    private SignatureImageService signatureService;
    private DestructionExecutionService destructionService;
    private String previousKeystoreProp;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws Exception {
        DbManager.closeCurrent();
        deleteDbFiles(TEST_DB_PATH);
        deleteTree(SIGNATURE_DIR);
        deleteTree(BACKUP_DIR);
        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        previousKeystoreProp = System.getProperty("ledger.hmac.keystore.path");
        System.setProperty("ledger.hmac.keystore.path",
                tempDir.resolve("keystore").resolve("keys.properties").toString());
        DbManager.switchDatabase(TEST_DB_PATH);

        voucherDao = new VoucherDao();
        accountDao = new AccountDao();
        auditDao = new AuditDao();
        voucherService = new VoucherService(voucherDao, new FiscalPeriodDao(),
                auditDao, accountDao);
        signatureService = new SignatureImageService();
        destructionService = new DestructionExecutionService();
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
        deleteTree(BACKUP_DIR);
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

    private static byte[] imageBytes(int seed) throws IOException {
        BufferedImage image = new BufferedImage(160, 60, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 160, 60);
        g.setColor(new Color(20 + seed * 40 % 200, 30, 120));
        g.drawLine(10, 45 - seed * 3, 60, 15 + seed * 2);
        g.drawLine(60, 15 + seed * 2, 110, 45);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, "png", out));
        return out.toByteArray();
    }

    private VoucherEntry entry(String accountCode, String debitStr, String creditStr)
            throws SQLException {
        var acc = accountDao.findByCode(accountCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account: " + accountCode));
        return new VoucherEntry(0, acc.id(), "簽名銷毀測試分錄",
                new BigDecimal(debitStr), new BigDecimal(creditStr));
    }

    private Voucher draftByAmy(String summary) throws SQLException {
        return voucherService.createDraft(LocalDate.now().toString(), summary, "Amy",
                List.of(entry("1101", "1000.00", "0"), entry("4101", "0", "1000.00")));
    }

    private Path dbFile() {
        return Paths.get(DbManager.getCurrentDbPath());
    }

    private int countAuditAction(String action) throws SQLException {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM audit_log WHERE action = ?")) {
            ps.setString(1, action);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    /** 完整雙人流程銷毀指定簽名版本（Bob 申請、David 核准並執行）。 */
    private DestructionExecutionService.ExecutionResult destroySignatures(
            List<Long> ids, String reason) {
        var batch = destructionService.requestSignatureDestruction(ids, reason, "Bob");
        destructionService.approveDestruction(batch.id(), "David");
        return destructionService.executeDestruction(batch.id(), "David", dbFile(), BACKUP_DIR);
    }

    // ---- 測試 ----

    @Test
    @DisplayName("L5-01: 未引用舊版本經雙人 SIGNATURE 批次銷毀——快照雜湊、備份、證明、審計、版本列標記保留、trigger 僅允許一次性標記")
    void testL501_UnreferencedVersionDestroyedViaDualBatch() throws Exception {
        UserSignature v1 = signatureService.uploadOwnSignature(
                imageBytes(1), "amy.png", "Amy");
        UserSignature v2 = signatureService.uploadOwnSignature(
                imageBytes(2), "amy.png", "Amy");

        var candidates = destructionService.previewSignatureDestructionScope("Bob");
        assertEquals(2, candidates.size());
        var c1 = candidates.stream().filter(c -> c.signatureId() == v1.id())
                .findFirst().orElseThrow();
        assertTrue(c1.eligible());
        assertFalse(c1.currentVersion());
        assertEquals(0, c1.postedReferenceCount());
        var c2 = candidates.stream().filter(c -> c.signatureId() == v2.id())
                .findFirst().orElseThrow();
        assertTrue(c2.eligible());
        assertTrue(c2.currentVersion(), "v2 為現行版本");
        assertThrows(BusinessException.class,
                () -> destructionService.previewSignatureDestructionScope("Amy"),
                "預覽僅 CHECKER");

        var batch = destructionService.requestSignatureDestruction(
                List.of(v1.id()), "舊版簽名清理", "Bob");
        assertEquals("SIGNATURE", batch.batchType());
        assertEquals(0, batch.fiscalYear(), "簽名批次無會計年度");
        assertEquals("REQUESTED", batch.status());
        var items = destructionService.listItems(batch.id());
        assertEquals(1, items.size());
        assertEquals("SIGNATURE", items.get(0).itemType());
        assertEquals(v1.id(), items.get(0).signatureId());
        assertEquals("Amy", items.get(0).signatureUsername());
        assertEquals(1, items.get(0).signatureVersion());
        assertEquals(v1.sha256Hex(), items.get(0).sha256Hex(), "申請快照含銷毀前 SHA-256");

        assertThrows(BusinessException.class,
                () -> destructionService.approveDestruction(batch.id(), "Bob"),
                "申請人不得核准");
        destructionService.approveDestruction(batch.id(), "David");

        // L6 一併適用簽名批次：申請人 Bob 不得執行。
        BusinessException byRequester = assertThrows(BusinessException.class, () ->
                destructionService.executeDestruction(batch.id(), "Bob", dbFile(), BACKUP_DIR));
        assertTrue(byRequester.getMessage().contains("執行人不得為申請人"),
                byRequester.getMessage());
        assertTrue(Files.exists(Paths.get(v1.storedPath())));

        var result = destructionService.executeDestruction(
                batch.id(), "David", dbFile(), BACKUP_DIR);
        assertEquals("EXECUTED", result.status());
        assertEquals(1, result.destroyedThisRun());
        assertNotNull(result.backupPath());
        assertTrue(Files.exists(result.backupPath()), "執行前加密備份存在");

        assertFalse(Files.exists(Paths.get(v1.storedPath())), "圖檔覆寫刪除");
        assertTrue(Files.exists(Paths.get(v2.storedPath())), "現行版本不受影響");
        assertEquals(2, signatureService.currentOwnSignature("Amy").orElseThrow().version());

        List<UserSignature> versions = signatureService.listOwnSignatureVersions("Amy");
        assertEquals(2, versions.size(), "版本列保留追溯，不物理刪列");
        assertTrue(versions.get(0).isDestroyed());
        assertEquals("David", versions.get(0).destroyedBy());
        assertEquals(batch.id(), versions.get(0).destructionBatchId());
        assertNotNull(versions.get(0).destroyedAt());
        assertFalse(versions.get(1).isDestroyed());

        var certs = destructionService.listCertificates(batch.id());
        assertEquals(1, certs.size());
        assertEquals(0, certs.get(0).fiscalYear());
        assertEquals("Bob", certs.get(0).requestedBy());
        assertEquals("David", certs.get(0).approvedBy());
        assertEquals("David", certs.get(0).executedBy());
        assertTrue(certs.get(0).details().contains("signatureId=" + v1.id()),
                certs.get(0).details());
        assertTrue(certs.get(0).details().contains(v1.sha256Hex()), certs.get(0).details());

        assertEquals(1, countAuditAction("DESTROY_REQUEST"));
        assertEquals(1, countAuditAction("DESTROY_BATCH_APPROVE"));
        assertEquals(1, countAuditAction("DESTROY_PRE_BACKUP"));
        assertEquals(1, countAuditAction("SIGNATURE_DESTROY"));
        assertEquals(1, countAuditAction("DESTROY_EXECUTE"));
        assertTrue(countAuditAction("DESTROY_DENIED") >= 1, "申請人執行拒絕寫 DESTROY_DENIED");
        assertTrue(auditDao.verifyAuditChain().valid());

        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT batch_id, status FROM destruction_log "
                             + "WHERE data_type = 'SIGNATURE' AND target_ref = ?")) {
            ps.setString(1, "signature:" + v1.id());
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(batch.id(), rs.getString("batch_id"));
                assertEquals("EXECUTED", rs.getString("status"));
            }
        }

        // trigger 只增不減：其餘欄位改寫、第二次標記、刪列一律拒絕。
        try (Connection conn = DbManager.get(); Statement st = conn.createStatement()) {
            assertThrows(SQLException.class, () -> st.execute(
                    "UPDATE user_signatures SET sha256_hex = 'x' WHERE id = " + v2.id()));
            assertThrows(SQLException.class, () -> st.execute(
                    "UPDATE user_signatures SET destroyed_by = 'Bob' WHERE id = " + v1.id()),
                    "已標記列不可再改");
            assertThrows(SQLException.class, () -> st.execute(
                    "UPDATE user_signatures SET destroyed_at = '2026-01-01 00:00:00', "
                            + "destroyed_by = 'Bob', destruction_batch_id = 'X', "
                            + "sha256_hex = 'x' WHERE id = " + v2.id()),
                    "標記時夾帶改其他欄位拒絕");
            assertThrows(SQLException.class, () -> st.execute(
                    "DELETE FROM user_signatures WHERE id = " + v1.id()));
        }
    }

    @Test
    @DisplayName("L5-02: 被已過帳傳票引用（制單／審核）與被草稿引用之版本申請即拒絕，明示引用傳票數")
    void testL502_ReferencedVersionsRejectedAtRequest() throws Exception {
        UserSignature amyV1 = signatureService.uploadOwnSignature(
                imageBytes(1), "amy.png", "Amy");
        UserSignature bobV1 = signatureService.uploadOwnSignature(
                imageBytes(2), "bob.png", "Bob");
        Voucher draft = draftByAmy("引用阻擋測試");
        voucherService.post(draft.id(), "Bob");

        BusinessException preparerRef = assertThrows(BusinessException.class, () ->
                destructionService.requestSignatureDestruction(
                        List.of(amyV1.id()), "清理", "Bob"));
        assertTrue(preparerRef.getMessage().contains("被 1 張傳票快照引用"),
                preparerRef.getMessage());
        assertTrue(preparerRef.getMessage().contains("已過帳／作廢 1 張"),
                preparerRef.getMessage());

        BusinessException reviewerRef = assertThrows(BusinessException.class, () ->
                destructionService.requestSignatureDestruction(
                        List.of(bobV1.id()), "清理", "David"));
        assertTrue(reviewerRef.getMessage().contains("被 1 張傳票快照引用"),
                reviewerRef.getMessage());

        // 草稿引用一併阻擋：草稿日後過帳即成已過帳引用。
        UserSignature amyV2 = signatureService.uploadOwnSignature(
                imageBytes(3), "amy.png", "Amy");
        draftByAmy("草稿引用測試");
        BusinessException draftRef = assertThrows(BusinessException.class, () ->
                destructionService.requestSignatureDestruction(
                        List.of(amyV2.id()), "清理", "Bob"));
        assertTrue(draftRef.getMessage().contains("草稿 1 張"), draftRef.getMessage());

        var candidates = destructionService.previewSignatureDestructionScope("Bob");
        assertTrue(candidates.stream().noneMatch(
                DestructionExecutionService.SignatureDestructionCandidate::eligible),
                "全部版本皆被引用，不可銷毀");
        assertTrue(destructionService.listBatches().isEmpty(), "拒絕不建立批次");
        assertTrue(countAuditAction("DESTROY_DENIED") >= 3);
        assertTrue(Files.exists(Paths.get(amyV1.storedPath())));
    }

    @Test
    @DisplayName("L5-03: 三時點重驗——申請後出現引用，核准與執行皆拒絕；引用消失後可完成")
    void testL503_ReferenceAppearingAfterRequestBlocksApproveAndExecute() throws Exception {
        UserSignature v1 = signatureService.uploadOwnSignature(
                imageBytes(1), "amy.png", "Amy");

        var batch = destructionService.requestSignatureDestruction(
                List.of(v1.id()), "離職清理", "Bob");
        Voucher draft = draftByAmy("申請後引用");
        BusinessException approveBlocked = assertThrows(BusinessException.class,
                () -> destructionService.approveDestruction(batch.id(), "David"));
        assertTrue(approveBlocked.getMessage().contains("被 1 張傳票快照引用"),
                approveBlocked.getMessage());
        assertEquals("REQUESTED", destructionService.getBatch(batch.id()).status());
        destructionService.cancelDestruction(batch.id(), "出現引用，取消重評估", "Bob");
        voucherService.deleteDraft(draft.id(), "Amy");

        var batch2 = destructionService.requestSignatureDestruction(
                List.of(v1.id()), "離職清理", "Bob");
        destructionService.approveDestruction(batch2.id(), "David");
        Voucher draft2 = draftByAmy("核准後引用");
        BusinessException executeBlocked = assertThrows(BusinessException.class, () ->
                destructionService.executeDestruction(batch2.id(), "David", dbFile(), BACKUP_DIR));
        assertTrue(executeBlocked.getMessage().contains("被 1 張傳票快照引用"),
                executeBlocked.getMessage());
        assertEquals("APPROVED", destructionService.getBatch(batch2.id()).status());
        assertTrue(Files.exists(Paths.get(v1.storedPath())), "拒絕未銷毀圖檔");
        assertTrue(destructionService.listCertificates(batch2.id()).isEmpty());

        voucherService.deleteDraft(draft2.id(), "Amy");
        var result = destructionService.executeDestruction(
                batch2.id(), "David", dbFile(), BACKUP_DIR);
        assertEquals("EXECUTED", result.status());
        assertFalse(Files.exists(Paths.get(v1.storedPath())));
        assertTrue(signatureService.currentOwnSignature("Amy").isEmpty(),
                "現行版本銷毀後視為未設定");
    }

    @Test
    @DisplayName("L5-04: 現行版本可銷毀且不回退舊版；之後制單快照未設定、重新上傳版本號續增")
    void testL504_CurrentVersionDestructionNoFallback() throws Exception {
        UserSignature v1 = signatureService.uploadOwnSignature(
                imageBytes(1), "amy.png", "Amy");
        UserSignature v2 = signatureService.uploadOwnSignature(
                imageBytes(2), "amy.png", "Amy");

        var result = destroySignatures(List.of(v2.id()), "現行版本清理（離職）");
        assertEquals("EXECUTED", result.status());
        assertTrue(signatureService.currentOwnSignature("Amy").isEmpty(),
                "現行版本銷毀後視為未設定，不回退 v1");
        assertTrue(Files.exists(Paths.get(v1.storedPath())), "舊版圖檔保留");

        Voucher draft = draftByAmy("銷毀後制單");
        assertNull(draft.preparerSignatureId(), "無現行簽名，快照留空不阻斷");
        voucherService.deleteDraft(draft.id(), "Amy");

        UserSignature v3 = signatureService.uploadOwnSignature(
                imageBytes(3), "amy.png", "Amy");
        assertEquals(3, v3.version(), "版本號續增不重用已銷毀版本");
        assertEquals(3, signatureService.currentOwnSignature("Amy").orElseThrow().version());

        UserSignature destroyedV2 = signatureService.listOwnSignatureVersions("Amy").get(1);
        BusinessException read = assertThrows(BusinessException.class,
                () -> signatureService.readSignatureImage(destroyedV2));
        assertTrue(read.getMessage().contains("DESTROYED"), read.getMessage());
    }

    @Test
    @DisplayName("L5-05: 重複申請／非 CHECKER／空清單／不存在版本拒絕；取消釋放後可重新申請")
    void testL505_DuplicateAndRoleRejections() throws Exception {
        UserSignature v1 = signatureService.uploadOwnSignature(
                imageBytes(1), "amy.png", "Amy");

        assertThrows(BusinessException.class, () ->
                destructionService.requestSignatureDestruction(List.of(), "清理", "Bob"));
        assertThrows(BusinessException.class, () ->
                destructionService.requestSignatureDestruction(List.of(v1.id()), "清理", "Amy"),
                "MAKER 不得申請銷毀");
        assertThrows(BusinessException.class, () ->
                destructionService.requestSignatureDestruction(List.of(v1.id()), "清理", "Charlie"),
                "AUDITOR 唯讀不得申請");
        assertThrows(BusinessException.class, () ->
                destructionService.requestSignatureDestruction(List.of(99999L), "清理", "Bob"),
                "不存在版本拒絕");
        assertThrows(BusinessException.class, () ->
                destructionService.requestSignatureDestruction(List.of(v1.id()), " ", "Bob"),
                "理由必填");

        var batch = destructionService.requestSignatureDestruction(
                List.of(v1.id()), "清理", "Bob");
        BusinessException dup = assertThrows(BusinessException.class, () ->
                destructionService.requestSignatureDestruction(
                        List.of(v1.id()), "重複", "David"));
        assertTrue(dup.getMessage().contains("已在未結銷毀批次"), dup.getMessage());

        destructionService.cancelDestruction(batch.id(), "取消重申請", "Bob");
        var again = destructionService.requestSignatureDestruction(
                List.of(v1.id()), "重新申請", "David");
        assertEquals("REQUESTED", again.status());
        assertEquals("David", again.requestedBy());
    }

    @Test
    @DisplayName("L5-06: 部分失敗如實呈現（雜湊不符失敗、其餘銷毀），修復後重跑僅處理未銷毀項")
    void testL506_PartialFailureAndRerun() throws Exception {
        byte[] v1Bytes = imageBytes(1);
        UserSignature v1 = signatureService.uploadOwnSignature(v1Bytes, "amy.png", "Amy");
        UserSignature v2 = signatureService.uploadOwnSignature(
                imageBytes(2), "amy.png", "Amy");

        var batch = destructionService.requestSignatureDestruction(
                List.of(v1.id(), v2.id()), "全版本清理", "Bob");
        destructionService.approveDestruction(batch.id(), "David");
        Files.write(Paths.get(v1.storedPath()), imageBytes(9));

        var result = destructionService.executeDestruction(
                batch.id(), "David", dbFile(), BACKUP_DIR);
        assertEquals("PARTIALLY_EXECUTED", result.status());
        assertEquals(1, result.destroyedThisRun());
        assertEquals(1, result.failedCount());
        assertTrue(Files.exists(Paths.get(v1.storedPath())), "失敗項圖檔保留");
        assertFalse(Files.exists(Paths.get(v2.storedPath())));
        var failedItem = destructionService.listItems(batch.id()).stream()
                .filter(i -> i.signatureId() == v1.id()).findFirst().orElseThrow();
        assertEquals("FAILED", failedItem.status());
        assertTrue(failedItem.errorMessage().contains("雜湊"), failedItem.errorMessage());

        Files.write(Paths.get(v1.storedPath()), v1Bytes);
        var rerun = destructionService.executeDestruction(
                batch.id(), "David", dbFile(), BACKUP_DIR);
        assertEquals("EXECUTED", rerun.status());
        assertEquals(1, rerun.destroyedThisRun());
        assertEquals(2, rerun.totalDestroyed());
        assertEquals(2, destructionService.listCertificates(batch.id()).size(),
                "每次執行一筆證明");
        assertTrue(auditDao.verifyAuditChain().valid());
    }

    @Test
    @DisplayName("L5-07: 已銷毀版本被傳票快照指向時驗證明示 DESTROYED、不給圖（防禦性呈現）")
    void testL507_DestroyedVerificationState() throws Exception {
        UserSignature v1 = signatureService.uploadOwnSignature(
                imageBytes(1), "amy.png", "Amy");
        destroySignatures(List.of(v1.id()), "清理");

        // 正常流程下被引用版本不可銷毀；此處以直接改草稿快照模擬
        // 還原舊備份等異常路徑，驗證呈現明示 DESTROYED 而非遺失異常。
        Voucher draft = draftByAmy("異常快照指向已銷毀版本");
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE vouchers SET preparer_signature_id = ?, "
                             + "preparer_signature_version = ?, preparer_signature_sha256 = ? "
                             + "WHERE id = ?")) {
            ps.setLong(1, v1.id());
            ps.setInt(2, v1.version());
            ps.setString(3, v1.sha256Hex());
            ps.setLong(4, draft.id());
            ps.executeUpdate();
        }
        voucherService.post(draft.id(), "Bob");

        var results = signatureService.verifyVoucherSignatures(draft.id());
        assertEquals(VerificationStatus.DESTROYED, results.get(0).status());
        assertTrue(results.get(0).message().contains("銷毀批次"), results.get(0).message());
        var views = signatureService.voucherSignatureViews(draft.id());
        assertEquals(VerificationStatus.DESTROYED, views.get(0).status());
        assertNull(views.get(0).imageBytes(), "已銷毀圖檔不呈現");
    }
}
