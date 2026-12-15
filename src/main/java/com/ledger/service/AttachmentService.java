package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.config.TenantPathResolver;
import com.ledger.dao.AuditDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.OperatorRole;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 原始憑證附件管理（教學用）。
 * 權限：AUDITOR 唯讀；已過帳傳票附件不可直接刪除。
 *
 * <p>完整性與保留控制（schema v4）：</p>
 * <ul>
 *   <li><b>SHA-256 雜湊</b>：上傳時對來源檔計算 SHA-256（小寫十六進位），存入
 *       {@code voucher_attachments.sha256_hex}；讀取／下載時重新計算並比對，
 *       不符即拒絕並視為疑似竄改。舊檔（sha256_hex 為 NULL）一律視為
 *       {@code UNVERIFIED_LEGACY}，絕不宣稱為已驗證。</li>
 *   <li><b>大小上限 10 MB</b>（10 × 1024 × 1024 bytes，含等於上限可接受；
 *       超過即拒絕）。</li>
 *   <li><b>副檔名白名單</b>：pdf、jpg、jpeg、png、txt、csv、xlsx（不分大小寫，
 *       以最後一個「.」後的副檔名判定；無副檔名、或副檔名不在清單內皆拒絕，
 *       例如 .exe、.gif、.pdf.exe 皆拒絕）。</li>
 *   <li><b>保留連動</b>：附件不得早於其傳票的保存年限屆滿前銷毀。
 *       已過帳傳票附件一律不得以二參數刪除直接刪除；實際銷毀須走
 *       DestructionExecutionService 雙人批次流程（J 批，schema v13：
 *       申請≠核准、執行前備份、檔案覆寫後刪除、紀錄列標記 DESTROYED
 *       保留追溯）。三參數 {@link #deleteAttachment(long, String, String)}
 *       自 J 批起封堵單人實際刪除，僅做保存閘門檢查後導向批次流程。
 *       草稿傳票附件不在第 38 條保留範圍（保存時鐘尚未起算），二參數
 *       草稿修正刪除維持原有規則。</li>
 * </ul>
 *
 * <p>HMAC 簽章（schema v7，port 自 r10–r13 鏈）：上傳時另以 HMAC-SHA256 對
 * （金鑰版本｜傳票｜憑證號｜憑證日｜SHA-256｜上傳者）簽章，存入
 * {@code digital_signature} 並記錄 {@code key_version}；金鑰存於外部 keystore
 * （預設 {@code ~/.ledger_security/attachment_hmac_keys.properties}，可由
 * {@code ledger.hmac.keystore.path} 指定，禁止與 {@code data/} 或附件目錄共置），
 * 以 AES-256-GCM 加密（KEK 經 Windows DPAPI 或 PBKDF2 降級模式保護）。
 * SHA-256 驗證完整保留，舊檔仍可驗證；簽章為附加防竄改層。</p>
 */
public class AttachmentService {

    /** 附件大小上限：10 MB。 */
    public static final long MAX_FILE_SIZE_BYTES = 10L * 1024L * 1024L;

    /** 允許的副檔名白名單（小寫，不含點）。 */
    public static final Set<String> ALLOWED_EXTENSIONS =
            Set.of("pdf", "jpg", "jpeg", "png", "txt", "csv", "xlsx");

    /** 簽章機制說明：對稱式 HMAC-SHA256（內部完整性用，非 PKI 數位簽章）。 */
    public static final String SIGNATURE_MECHANISM = "SYMMETRIC_HMAC_SHA256_INTERNAL_INTEGRITY_NOT_PKI";

    public enum KeystoreProtectionMode {
        WINDOWS_DPAPI_AES256_GCM,
        FALLBACK_PBKDF2_AES256_GCM_OS_ACL
    }

    private static final Logger LOG = Logger.getLogger(AttachmentService.class.getName());
    private static final String KEYSTORE_SYS_PROP = "ledger.hmac.keystore.path";
    private static final String FORCE_FALLBACK_PROP = "ledger.hmac.forceFallback";
    private static final String ENC_PREFIX = "ENCv1:";
    private static final Object KEYSTORE_LOCK = new Object();
    private static final Map<Path, byte[]> KEK_CACHE = new ConcurrentHashMap<>();
    private static volatile KeystoreProtectionMode lastProtectionMode;
    private static volatile boolean forcePermissionFailureForTest = false;

    public record Attachment(
            long id,
            long voucherId,
            String fileName,
            String storedPath,
            String contentType,
            long fileSize,
            String uploadedBy,
            String uploadedAt,
            String remark,
            String sha256Hex,
            String docNo,
            String docDate,
            String digitalSignature,
            String status,
            String voidReason,
            String voidedBy,
            String voidedAt,
            String keyVersion,
            String destroyedAt,
            String destroyedBy,
            String destructionBatchId
    ) {
        /** 相容 v12 建構（銷毀標記欄位為 null）。 */
        public Attachment(long id, long voucherId, String fileName, String storedPath,
                          String contentType, long fileSize, String uploadedBy,
                          String uploadedAt, String remark, String sha256Hex,
                          String docNo, String docDate, String digitalSignature,
                          String status, String voidReason, String voidedBy,
                          String voidedAt, String keyVersion) {
            this(id, voucherId, fileName, storedPath, contentType, fileSize,
                    uploadedBy, uploadedAt, remark, sha256Hex, docNo, docDate,
                    digitalSignature, status, voidReason, voidedBy, voidedAt,
                    keyVersion, null, null, null);
        }

        /** 是否已銷毀（J 批標記，紀錄列保留備查）。 */
        public boolean isDestroyed() {
            return "DESTROYED".equals(status);
        }

        /** 相容舊版 9 欄位建構（雜湊為 null，視為未驗證舊檔）。 */
        public Attachment(long id, long voucherId, String fileName, String storedPath,
                          String contentType, long fileSize, String uploadedBy,
                          String uploadedAt, String remark) {
            this(id, voucherId, fileName, storedPath, contentType, fileSize,
                    uploadedBy, uploadedAt, remark, null,
                    null, null, null, "ACTIVE", null, null, null, "v1");
        }

        /** 相容舊版 10 欄位建構（雜湊為 sha256Hex）。 */
        public Attachment(long id, long voucherId, String fileName, String storedPath,
                          String contentType, long fileSize, String uploadedBy,
                          String uploadedAt, String remark, String sha256Hex) {
            this(id, voucherId, fileName, storedPath, contentType, fileSize,
                    uploadedBy, uploadedAt, remark, sha256Hex,
                    null, null, null, "ACTIVE", null, null, null, "v1");
        }

        /** r13 相容：sha256Hash() 即 sha256Hex（main 以 sha256_hex 欄位為準）。 */
        public String sha256Hash() {
            return sha256Hex;
        }
    }

    /** 附件驗證結果。 */
    public record AttachmentVerification(
            long attachmentId,
            String status,
            String storedHash,
            String actualHash,
            String message
    ) {
        /** 驗證狀態：VERIFIED／UNVERIFIED_LEGACY／MISMATCH／FILE_MISSING／DESTROYED。 */
        public boolean verified() {
            return "VERIFIED".equals(status);
        }
    }

    private final AuditDao auditDao;
    private final RetentionPolicyService retentionService;

    public AttachmentService() {
        this(new AuditDao(), new RetentionPolicyService());
    }

    public AttachmentService(AuditDao auditDao, RetentionPolicyService retentionService) {
        this.auditDao = auditDao;
        this.retentionService = retentionService;
    }

    public void ensureTable(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS voucher_attachments (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "voucher_id INTEGER NOT NULL REFERENCES vouchers(id) ON DELETE CASCADE, " +
                "file_name TEXT NOT NULL, " +
                "stored_path TEXT NOT NULL, " +
                "content_type TEXT, " +
                "file_size INTEGER NOT NULL DEFAULT 0, " +
                "uploaded_by TEXT, " +
                "uploaded_at TEXT NOT NULL DEFAULT (datetime('now','localtime')), " +
                "remark TEXT, " +
                "sha256_hex TEXT, " +
                "doc_no TEXT, " +
                "doc_date TEXT, " +
                "digital_signature TEXT, " +
                "key_version TEXT NOT NULL DEFAULT 'v1', " +
                "status TEXT NOT NULL DEFAULT 'ACTIVE', " +
                "void_reason TEXT, " +
                "voided_by TEXT, " +
                "voided_at TEXT, " +
                "destroyed_at TEXT, " +
                "destroyed_by TEXT, " +
                "destruction_batch_id TEXT" +
                ")"
            );
            st.execute("CREATE INDEX IF NOT EXISTS idx_attach_voucher ON voucher_attachments(voucher_id)");
            ensureHashColumn(conn);
        }
        ensureAttachmentColumn(conn, "doc_no", "TEXT");
        ensureAttachmentColumn(conn, "doc_date", "TEXT");
        ensureAttachmentColumn(conn, "digital_signature", "TEXT");
        ensureAttachmentColumn(conn, "key_version", "TEXT NOT NULL DEFAULT 'v1'");
        ensureAttachmentColumn(conn, "status", "TEXT NOT NULL DEFAULT 'ACTIVE'");
        ensureAttachmentColumn(conn, "void_reason", "TEXT");
        ensureAttachmentColumn(conn, "voided_by", "TEXT");
        ensureAttachmentColumn(conn, "voided_at", "TEXT");
        ensureAttachmentColumn(conn, "destroyed_at", "TEXT");
        ensureAttachmentColumn(conn, "destroyed_by", "TEXT");
        ensureAttachmentColumn(conn, "destruction_batch_id", "TEXT");
        purgeLegacyDbHmacKey(conn);
    }

    private static void ensureAttachmentColumn(Connection conn, String colName, String colDef) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(voucher_attachments)")) {
            while (rs.next()) {
                if (colName.equalsIgnoreCase(rs.getString("name"))) {
                    return;
                }
            }
        }
        try (Statement st = conn.createStatement()) {
            st.execute("ALTER TABLE voucher_attachments ADD COLUMN " + colName + " " + colDef);
        }
    }

    /** 清除舊版存於 system_meta 的明文 HMAC 金鑰（r12 以前遺留），金鑰只可存於外部 keystore。 */
    private static void purgeLegacyDbHmacKey(Connection conn) {
        try {
            DbManager.ensureSystemTables(conn);
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM system_meta WHERE meta_key = 'attachment_hmac_key'")) {
                ps.executeUpdate();
            }
        } catch (SQLException ignored) {
        }
    }

    /** 冪等補欄：舊版 voucher_attachments 若缺少 sha256_hex 欄位，在此補上。 */
    private static void ensureHashColumn(Connection conn) throws SQLException {
        java.util.Set<String> cols = new java.util.HashSet<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(voucher_attachments)")) {
            while (rs.next()) {
                cols.add(rs.getString("name").toLowerCase());
            }
        }
        if (!cols.contains("sha256_hex")) {
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE voucher_attachments ADD COLUMN sha256_hex TEXT");
            }
        }
    }

    /** 對檔案內容計算 SHA-256（小寫十六進位）。 */
    public static String sha256Hex(Path file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bytes = Files.readAllBytes(file);
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("SHA-256 雜湊計算失敗: " + e.getMessage(), e);
        }
    }

    /** 對位元組計算 SHA-256（測試與呼叫端共用）。 */
    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 雜湊計算失敗", e);
        }
    }

    /** 檢查副檔名是否在白名單內；不符即拋 BusinessException。 */
    public static void requireAllowedExtension(String fileName) {
        String ext = extensionOf(fileName);
        if (ext == null || !ALLOWED_EXTENSIONS.contains(ext)) {
            throw new BusinessException("不支援的附件格式: "
                    + (fileName == null ? "" : fileName)
                    + "（僅允許 pdf、jpg、jpeg、png、txt、csv、xlsx）");
        }
    }

    /** 以最後一個「.」取副檔名（小寫）；無「.」或結尾為「.」時回傳 null。 */
    public static String extensionOf(String fileName) {
        if (fileName == null) {
            return null;
        }
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return null;
        }
        return fileName.substring(dot + 1).toLowerCase();
    }

    /** 四參數上傳（main 原有 API）：憑證號預設 DOC-&lt;voucherId&gt;、憑證日預設當日。 */
    public Attachment addAttachment(long voucherId, Path sourceFile, String remark, String operator) {
        return addAttachment(voucherId, sourceFile, "DOC-" + voucherId, LocalDate.now().toString(), remark, operator);
    }

    /**
     * 六參數上傳（port 自 r13）：除 main 原有的大小上限、副檔名白名單、SHA-256 雜湊
     * 驗證外，另計算 HMAC-SHA256 簽章並記錄 key_version；落地路徑做符號連結檢查。
     */
    public Attachment addAttachment(long voucherId, Path sourceFile, String docNo, String docDate,
                                    String remark, String operator) {
        String normOp = SessionContext.resolveOperator(operator);
        // 職責分離白名單：附件上傳僅 MAKER / CHECKER（會計作業人員）可執行；
        // ADMIN（僅人員管理）與 AUDITOR（唯讀）一律拒絕。
        SessionContext.requireOperatorRole(normOp, OperatorRole.MAKER, OperatorRole.CHECKER);
        if (sourceFile == null || Files.isSymbolicLink(sourceFile)
                || !Files.exists(sourceFile, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(sourceFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new BusinessException("附件檔案不存在或為不安全之符號連結");
        }
        String originalName = sanitizeFilename(sourceFile.getFileName().toString());
        requireAllowedExtension(originalName);
        long sourceSize;
        String sourceHash;
        try {
            sourceSize = Files.size(sourceFile);
            if (sourceSize > MAX_FILE_SIZE_BYTES) {
                throw new BusinessException("附件超過大小上限 10 MB（實際 " + sourceSize + " bytes）");
            }
            sourceHash = sha256Hex(sourceFile);
        } catch (BusinessException e) {
            throw e;
        } catch (IOException e) {
            throw new BusinessException("讀取附件失敗: " + e.getMessage(), e);
        }
        String normDocNo = (docNo == null || docNo.isBlank()) ? "DOC-" + voucherId : docNo.trim();
        String normDocDate = (docDate == null || docDate.isBlank()) ? LocalDate.now().toString() : docDate.trim();
        try {
            LocalDate.parse(normDocDate);
        } catch (Exception e) {
            throw new BusinessException("原始憑證日期格式無效（需為 YYYY-MM-DD）: " + docDate);
        }

        try (Connection conn = DbManager.get()) {
            ensureTable(conn);

            try (PreparedStatement ps = conn.prepareStatement("SELECT id, status FROM vouchers WHERE id = ?")) {
                ps.setLong(1, voucherId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new BusinessException("找不到傳票 ID: " + voucherId);
                    }
                }
            }

            String clientKey = sanitizePathSegment(
                    Paths.get(DbManager.getCurrentDbPath()).getFileName().toString().replace(".db", ""));
            Path attachmentsRoot = getAttachmentsRoot();
            Path dir = attachmentsRoot.resolve(clientKey).resolve(String.valueOf(voucherId)).normalize();
            TenantPathResolver.assertNoSymlinkOrJunction(dir, attachmentsRoot);
            Files.createDirectories(dir);
            TenantPathResolver.assertNoSymlinkOrJunction(dir, attachmentsRoot);

            String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"));
            String storedName = stamp + "_" + originalName;
            Path target = dir.resolve(storedName).normalize();
            TenantPathResolver.assertNoSymlinkOrJunction(target, attachmentsRoot);
            Files.copy(sourceFile, target, StandardCopyOption.REPLACE_EXISTING);

            // 寫入前再驗一次落地檔案的雜湊，確保複製過程無損毀。
            String storedHash = sha256Hex(target);
            if (!storedHash.equals(sourceHash)) {
                try { Files.deleteIfExists(target); } catch (IOException ignored) {}
                throw new BusinessException("附件寫入後雜湊不符，上傳已中止");
            }
            long size = Files.size(target);
            String contentType = guessContentType(originalName);
            String relativeStored = Paths.get("attachments", clientKey, String.valueOf(voucherId), storedName)
                    .toString().replace('\\', '/');

            VersionedKey activeKey = getActiveSigningKey();
            String keyVersion = activeKey.version();
            String signature;
            try {
                signature = signPayload(activeKey.hexKey(), keyVersion, voucherId, normDocNo, normDocDate, storedHash, normOp);
            } catch (Exception e) {
                throw new BusinessException("附件簽章計算失敗: " + e.getMessage(), e);
            }
            String uploadedAt = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));

            String sql = "INSERT INTO voucher_attachments " +
                    "(voucher_id, file_name, stored_path, content_type, file_size, uploaded_by, uploaded_at, remark, " +
                    "sha256_hex, doc_no, doc_date, digital_signature, key_version, status) " +
                    "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,'ACTIVE')";
            long id;
            try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, voucherId);
                ps.setString(2, originalName);
                ps.setString(3, relativeStored);
                ps.setString(4, contentType);
                ps.setLong(5, size);
                ps.setString(6, normOp);
                ps.setString(7, uploadedAt);
                ps.setString(8, remark);
                ps.setString(9, storedHash);
                ps.setString(10, normDocNo);
                ps.setString(11, normDocDate);
                ps.setString(12, signature);
                ps.setString(13, keyVersion);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    id = keys.next() ? keys.getLong(1) : 0;
                }
            }
            auditDao.log(conn, "ATTACH_ADD", "voucher_attachments", id, normOp,
                    null, "voucherId=" + voucherId + "; docNo=" + normDocNo + "; docDate=" + normDocDate
                            + "; keyVersion=" + keyVersion + "; file=" + originalName + "; sha256=" + storedHash);
            return new Attachment(id, voucherId, originalName, relativeStored,
                    contentType, size, normOp, uploadedAt, remark, storedHash,
                    normDocNo, normDocDate, signature, "ACTIVE", null, null, null, keyVersion);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("上傳原始憑證失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 驗證附件 HMAC 簽章（port 自 r13）：重新計算檔案 SHA-256 並比對，再以對應
     * key_version 的金鑰重算簽章比對；檔案遭竄改、雜湊不符、金鑰遺失皆回傳 false。
     */
    public boolean verifyAttachmentSignature(long attachmentId) {
        try (Connection conn = DbManager.get()) {
            ensureTable(conn);
            String sql = "SELECT voucher_id, stored_path, uploaded_by, doc_no, doc_date, sha256_hex, digital_signature, " +
                    "COALESCE(key_version, 'v1') AS key_version " +
                    "FROM voucher_attachments WHERE id = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, attachmentId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return false;
                    long voucherId = rs.getLong("voucher_id");
                    String storedPath = rs.getString("stored_path");
                    String uploadedBy = rs.getString("uploaded_by");
                    String docNo = rs.getString("doc_no");
                    String docDate = rs.getString("doc_date");
                    String expectedHash = rs.getString("sha256_hex");
                    String expectedSig = rs.getString("digital_signature");
                    String keyVersion = rs.getString("key_version");
                    if (storedPath == null || expectedHash == null || expectedSig == null) return false;

                    Path attachmentsRoot = getAttachmentsRoot();
                    Path p = Paths.get(storedPath).toAbsolutePath().normalize();
                    TenantPathResolver.assertNoSymlinkOrJunction(p, attachmentsRoot);
                    if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)
                            || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                        return false;
                    }

                    String actualHash = sha256Hex(Files.readAllBytes(p));
                    if (!expectedHash.equalsIgnoreCase(actualHash)) return false;

                    String hexKey = getHmacKeyForVersion(keyVersion);
                    if (hexKey == null) return false;

                    String actualSig = signPayload(hexKey, keyVersion, voucherId, docNo, docDate, actualHash, uploadedBy);
                    return MessageDigest.isEqual(
                            expectedSig.getBytes(StandardCharsets.UTF_8),
                            actualSig.getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 查詢一張傳票的附件（預設不含已銷毀 DESTROYED 列；含 VOID 列，
     * 與既有行為一致）。含銷毀歷史查詢用
     * {@link #listByVoucherIncludingDestroyed(long)}。
     */
    public List<Attachment> listByVoucher(long voucherId) {
        return listByVoucher(voucherId, false);
    }

    /** 查詢一張傳票的附件含銷毀歷史（ACTIVE、VOID、DESTROYED 皆回傳）。 */
    public List<Attachment> listByVoucherIncludingDestroyed(long voucherId) {
        return listByVoucher(voucherId, true);
    }

    private List<Attachment> listByVoucher(long voucherId, boolean includingDestroyed) {
        List<Attachment> list = new ArrayList<>();
        try (Connection conn = DbManager.get()) {
            ensureTable(conn);
            String sql = "SELECT id, voucher_id, file_name, stored_path, content_type, file_size, " +
                    "uploaded_by, uploaded_at, remark, sha256_hex, doc_no, doc_date, digital_signature, " +
                    "status, void_reason, voided_by, voided_at, COALESCE(key_version, 'v1') AS key_version, " +
                    "destroyed_at, destroyed_by, destruction_batch_id " +
                    "FROM voucher_attachments WHERE voucher_id = ?"
                    + (includingDestroyed ? "" : " AND status <> 'DESTROYED'")
                    + " ORDER BY id";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, voucherId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(new Attachment(
                                rs.getLong("id"),
                                rs.getLong("voucher_id"),
                                rs.getString("file_name"),
                                rs.getString("stored_path"),
                                rs.getString("content_type"),
                                rs.getLong("file_size"),
                                rs.getString("uploaded_by"),
                                rs.getString("uploaded_at"),
                                rs.getString("remark"),
                                rs.getString("sha256_hex"),
                                rs.getString("doc_no"),
                                rs.getString("doc_date"),
                                rs.getString("digital_signature"),
                                rs.getString("status"),
                                rs.getString("void_reason"),
                                rs.getString("voided_by"),
                                rs.getString("voided_at"),
                                rs.getString("key_version"),
                                rs.getString("destroyed_at"),
                                rs.getString("destroyed_by"),
                                rs.getString("destruction_batch_id")
                        ));
                    }
                }
            }
        } catch (SQLException e) {
            throw new BusinessException("查詢附件失敗: " + e.getMessage(), e);
        }
        return list;
    }

    /**
     * 作廢原始憑證（port 自 r13）：僅改狀態為 VOID 並記錄原因／作廢者／時間，
     * 保留檔案與歷程（與 deleteAttachment 的實體刪除不同）。
     *
     * <p>P0-02 補缺口：所屬傳票已過帳時，作廢僅限 CHECKER、理由必填，並寫
     * {@code ATTACH_VOID} 審計。作廢不是銷毀（檔案保留、狀態改 VOID），
     * 故不經保存年限屆滿閘門；保存年限閘門只約束真正刪除檔案的
     * 雙人批次銷毀流程（DestructionExecutionService）。
     * 草稿傳票附件維持原有規則（MAKER／CHECKER 可作廢、理由必填）。</p>
     */
    public void voidAttachment(long attachmentId, String reason, String operator) {
        String normOp = SessionContext.resolveOperator(operator);
        OperatorRole role = OperatorRole.resolve(normOp);
        if (role == OperatorRole.AUDITOR) {
            throw new BusinessException("權限不足：查帳員（AUDITOR）不可作廢原始憑證");
        }
        if (role == OperatorRole.ADMIN) {
            throw new BusinessException("管理員不可操作會計傳票附件");
        }
        if (reason == null || reason.isBlank()) {
            throw new BusinessException("作廢原始憑證必須填寫原因");
        }

        try (Connection conn = DbManager.get()) {
            ensureTable(conn);
            long voucherId;
            String voucherStatus;
            String voucherDate;
            String oldStatus;
            String docNo;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT a.voucher_id, v.status, v.voucher_date, a.status, a.doc_no "
                    + "FROM voucher_attachments a JOIN vouchers v ON v.id = a.voucher_id WHERE a.id = ?")) {
                ps.setLong(1, attachmentId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new BusinessException("找不到附件 ID: " + attachmentId);
                    }
                    voucherId = rs.getLong(1);
                    voucherStatus = rs.getString(2);
                    voucherDate = rs.getString(3);
                    oldStatus = rs.getString(4);
                    docNo = rs.getString(5);
                }
            }
            if ("VOID".equalsIgnoreCase(oldStatus)) {
                throw new BusinessException("此原始憑證已為作廢狀態，不可重複作廢");
            }
            if ("DESTROYED".equalsIgnoreCase(oldStatus)) {
                throw new BusinessException("此原始憑證已銷毀，不可作廢");
            }
            if ("POSTED".equalsIgnoreCase(voucherStatus)) {
                // 已過帳傳票附件：作廢僅限 CHECKER、理由必填（＋ ATTACH_VOID 審計）。
                // 作廢不是銷毀：檔案保留、狀態改為 VOID、歷程可查，故不經保存年限
                // 屆滿閘門；保存年限閘門只約束真正刪除檔案的核准銷毀路徑
                // （三參數 deleteAttachment）。否則已過帳傳票的錯寫憑證
                // （如發票字軌繕寫錯誤）在保存年限屆滿前將永遠無法作廢更正。
                if (role != OperatorRole.CHECKER) {
                    throw new BusinessException("已過帳傳票之原始憑證作廢僅限會計師（審核人，CHECKER）");
                }
            }
            String voidedAt = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE voucher_attachments SET status='VOID', void_reason=?, voided_by=?, voided_at=? WHERE id=?")) {
                ps.setString(1, reason.trim());
                ps.setString(2, normOp);
                ps.setString(3, voidedAt);
                ps.setLong(4, attachmentId);
                ps.executeUpdate();
            }
            auditDao.log(conn, "ATTACH_VOID", "voucher_attachments", attachmentId, normOp,
                    "status=" + oldStatus + "; docNo=" + docNo,
                    "status=VOID; reason=" + reason.trim());
        } catch (BusinessException e) {
            throw e;
        } catch (SQLException e) {
            throw new BusinessException("作廢原始憑證失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 輪替外部 HMAC 金鑰（產生新版本 v2/v3...），保留舊版金鑰供既有憑證驗章，
     * 新上傳憑證將使用新版本金鑰並保留輪替紀錄。僅 CHECKER／ADMIN 可執行。
     */
    public String rotateHmacKey(String operator) {
        String normOp = SessionContext.resolveOperator(operator);
        OperatorRole role = OperatorRole.resolve(normOp);
        if (role != OperatorRole.CHECKER && role != OperatorRole.ADMIN) {
            throw new BusinessException("權限不足：僅會計師（CHECKER）或系統管理員可輪替憑證 HMAC 金鑰");
        }
        String newVersion;
        synchronized (KEYSTORE_LOCK) {
            Path ksPath = getKeystorePath();
            Properties props = loadOrInitKeystore(ksPath);
            String currentVer = props.getProperty("active_version", "v1");
            int nextNum = parseVersionNumber(currentVer) + 1;
            newVersion = "v" + nextNum;
            props.setProperty("key." + newVersion, encryptHmacKeyHex(ksPath, generateRandomHexKey()));
            props.setProperty("active_version", newVersion);
            props.setProperty("history." + newVersion,
                    LocalDateTime.now() + "|operator=" + normOp + "|from=" + currentVer + "|mode=" + lastProtectionMode);
            saveKeystore(ksPath, props);
        }
        try (Connection conn = DbManager.get()) {
            ensureTable(conn);
            auditDao.log(conn, "HMAC_KEY_ROTATE", "attachment_hmac_keystore", null, normOp,
                    null, "newVersion=" + newVersion + "; mechanism=" + SIGNATURE_MECHANISM);
        } catch (SQLException ignored) {
            // Best-effort audit when called outside active tenant
        }
        return newVersion;
    }

    public List<String> getKeyRotationHistory() {
        synchronized (KEYSTORE_LOCK) {
            Path ksPath = getKeystorePath();
            if (!Files.exists(ksPath, LinkOption.NOFOLLOW_LINKS)) {
                return List.of();
            }
            Properties props = loadKeystoreOnly(ksPath);
            List<String> history = new ArrayList<>();
            List<String> keys = new ArrayList<>();
            for (String name : props.stringPropertyNames()) {
                if (name.startsWith("history.")) keys.add(name);
            }
            Collections.sort(keys);
            for (String k : keys) {
                history.add(k.substring("history.".length()) + ": " + props.getProperty(k));
            }
            return history;
        }
    }

    public static KeystoreProtectionMode getLastProtectionMode() {
        return lastProtectionMode;
    }

    public static void setForcePermissionFailureForTest(boolean force) {
        forcePermissionFailureForTest = force;
    }

    public static void clearInMemoryKeyCacheForTest() {
        KEK_CACHE.clear();
    }

    public static boolean verifyKeystoreOsPermissions(Path path) {
        if (path == null || !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return false;
        try {
            var posix = Files.getFileAttributeView(path, java.nio.file.attribute.PosixFileAttributeView.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (posix != null) {
                Set<PosixFilePermission> perms = posix.readAttributes().permissions();
                for (PosixFilePermission p : perms) {
                    if (p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_")) {
                        return false;
                    }
                }
                return perms.contains(PosixFilePermission.OWNER_READ);
            }
            AclFileAttributeView aclView = Files.getFileAttributeView(path, AclFileAttributeView.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (aclView != null) {
                UserPrincipal owner = aclView.getOwner();
                List<AclEntry> acl = aclView.getAcl();
                if (acl == null || acl.isEmpty()) return false;
                boolean ownerFound = false;
                for (AclEntry entry : acl) {
                    if (entry.type() == AclEntryType.ALLOW) {
                        if (entry.principal().equals(owner)) {
                            ownerFound = true;
                        } else {
                            return false;
                        }
                    }
                }
                return ownerFound;
            }
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 取得目前啟用中的金鑰版本。
     */
    public static String getCurrentKeyVersion() {
        synchronized (KEYSTORE_LOCK) {
            Properties props = loadOrInitKeystore(getKeystorePath());
            return props.getProperty("active_version", "v1");
        }
    }

    /**
     * 取得目前外部金鑰儲存檔路徑（可供稽核與測試確認未與 SQLite 資料檔存放於同處）。
     */
    public static Path getExternalKeystorePath() {
        return getKeystorePath();
    }

    /** HMAC 金鑰版本＋金鑰（K 批簽名圖檔共用同一外部 keystore／輪替機制）。 */
    record VersionedKey(String version, String hexKey) {}

    /** 目前啟用中的 HMAC 金鑰（附件與簽名圖檔共用；金鑰只存外部 keystore）。 */
    static VersionedKey getActiveSigningKey() {
        synchronized (KEYSTORE_LOCK) {
            Path ksPath = getKeystorePath();
            Properties props = loadOrInitKeystore(ksPath);
            String ver = props.getProperty("active_version", "v1");
            String storedVal = props.getProperty("key." + ver);
            if (storedVal == null || storedVal.isBlank()) {
                String hex = generateRandomHexKey();
                props.setProperty("key." + ver, encryptHmacKeyHex(ksPath, hex));
                saveKeystore(ksPath, props);
                return new VersionedKey(ver, hex);
            }
            return new VersionedKey(ver, decryptHmacKeyHex(ksPath, storedVal));
        }
    }

    /** 依 key_version 取舊版 HMAC 金鑰（輪替後舊簽章仍可驗證；不存在回傳 null）。 */
    static String getHmacKeyForVersion(String version) {
        String ver = (version == null || version.isBlank()) ? "v1" : version.trim();
        synchronized (KEYSTORE_LOCK) {
            Path ksPath = getKeystorePath();
            if (!Files.exists(ksPath, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            Properties props = loadKeystoreOnly(ksPath);
            String val = props.getProperty("key." + ver);
            if (val == null || val.isBlank()) return null;
            return decryptHmacKeyHex(ksPath, val.trim());
        }
    }

    private static Path getKeystorePath() {
        String configured = System.getProperty(KEYSTORE_SYS_PROP);
        Path candidate;
        if (configured != null && !configured.isBlank()) {
            candidate = Paths.get(configured.trim()).toAbsolutePath().normalize();
        } else {
            String home = System.getProperty("user.home", ".");
            candidate = Paths.get(home, ".ledger_security", "attachment_hmac_keys.properties")
                    .toAbsolutePath().normalize();
        }
        Path dataDir = Paths.get("data").toAbsolutePath().normalize();
        Path attachDir = getAttachmentsRoot();
        if (candidate.startsWith(dataDir) || candidate.startsWith(attachDir)) {
            throw new SecurityException("HMAC 金鑰儲存位置禁止與資料庫（data/）或附件目錄（attachments/）共置: " + candidate);
        }
        verifyKeystorePathSafety(candidate);
        return candidate;
    }

    public static void verifyKeystorePathSafety(Path ksPath) {
        try {
            Path abs = ksPath.toAbsolutePath().normalize();
            Path root = abs.getRoot();
            if (root != null) {
                Path curr = root;
                for (Path segment : root.relativize(abs)) {
                    curr = curr.resolve(segment);
                    verifyKeystoreSingleSegment(curr);
                }
            }
            Path parent = abs.getParent();
            if (parent != null) {
                verifyKeystoreSingleSegment(parent.resolve(".kek_store.bin"));
                verifyKeystoreSingleSegment(parent.resolve(".kek_salt.bin"));
            }
        } catch (SecurityException se) {
            throw se;
        } catch (IOException ioe) {
            throw new SecurityException("HMAC 金鑰路徑安全驗證失敗: " + ioe.getMessage(), ioe);
        }
    }

    private static void verifyKeystoreSingleSegment(Path p) throws IOException {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(p)) {
            throw new SecurityException("安全異常：HMAC 金鑰路徑或父目錄不得為符號連結: " + p);
        }
        BasicFileAttributes attrs = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink() || attrs.isOther()) {
            throw new SecurityException("安全異常：HMAC 金鑰路徑偵測到符號連結或 Windows Junction/Reparse Point: " + p);
        }
        Path rFollow = p.toRealPath();
        Path rNoFollow = p.toRealPath(LinkOption.NOFOLLOW_LINKS);
        if (!rFollow.equals(rNoFollow)) {
            throw new SecurityException("安全異常：HMAC 金鑰實體路徑不一致: " + p);
        }
    }

    private static Properties loadOrInitKeystore(Path ksPath) {
        verifyKeystorePathSafety(ksPath);
        Properties props = Files.exists(ksPath, LinkOption.NOFOLLOW_LINKS)
                ? loadKeystoreOnly(ksPath)
                : new Properties();
        boolean dirty = false;
        if (!props.containsKey("active_version") || !props.containsKey("key." + props.getProperty("active_version"))) {
            String ver = props.getProperty("active_version", "v1");
            props.setProperty("active_version", ver);
            props.setProperty("key." + ver, encryptHmacKeyHex(ksPath, generateRandomHexKey()));
            props.setProperty("history." + ver, LocalDateTime.now() + "|init|mode=" + lastProtectionMode);
            dirty = true;
        }
        // Upgrade any legacy plaintext hex entries from R12 to ENCv1 ciphertext
        for (String name : props.stringPropertyNames()) {
            if (name.startsWith("key.")) {
                String v = props.getProperty(name);
                if (v != null && !v.startsWith(ENC_PREFIX)) {
                    props.setProperty(name, encryptHmacKeyHex(ksPath, v.trim()));
                    dirty = true;
                }
            }
        }
        if (dirty) {
            saveKeystore(ksPath, props);
        }
        return props;
    }

    private static Properties loadKeystoreOnly(Path ksPath) {
        verifyKeystorePathSafety(ksPath);
        Properties props = new Properties();
        try {
            Path expectedReal = ksPath.toRealPath(LinkOption.NOFOLLOW_LINKS);
            try (InputStream in = Files.newInputStream(ksPath, LinkOption.NOFOLLOW_LINKS)) {
                props.load(in);
            }
            Path afterReal = ksPath.toRealPath(LinkOption.NOFOLLOW_LINKS);
            if (!expectedReal.equals(afterReal)) {
                throw new SecurityException("偵測到 HMAC 金鑰檔於讀取期間遭到替換（TOCTOU）: " + ksPath);
            }
        } catch (SecurityException se) {
            throw se;
        } catch (IOException e) {
            throw new BusinessException("讀取外部 HMAC 金鑰儲存失敗: " + e.getMessage(), e);
        }
        return props;
    }

    private static void saveKeystore(Path ksPath, Properties props) {
        verifyKeystorePathSafety(ksPath);
        try {
            Path parent = ksPath.getParent();
            if (parent != null && !Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(parent);
                hardenFilePermissions(parent, true);
            }
            verifyKeystorePathSafety(ksPath);
            Path tmp = ksPath.resolveSibling(ksPath.getFileName().toString() + ".tmp");
            if (Files.isSymbolicLink(tmp)) {
                throw new SecurityException("安全異常：HMAC 暫存檔不得為符號連結");
            }
            try {
                try (OutputStream out = Files.newOutputStream(tmp)) {
                    props.store(out, "JAVA-FINAL External Encrypted Attachment HMAC Keystore (DO NOT STORE IN SQLITE)");
                }
                hardenFilePermissions(tmp, false);
                verifyKeystorePathSafety(ksPath);
                Files.move(tmp, ksPath, StandardCopyOption.REPLACE_EXISTING);
                hardenFilePermissions(ksPath, false);
                verifyKeystorePathSafety(ksPath);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (SecurityException se) {
            throw se;
        } catch (IOException e) {
            throw new BusinessException("寫入外部 HMAC 金鑰儲存失敗: " + e.getMessage(), e);
        }
    }

    private static byte[] getOrCreateKek(Path ksPath) {
        try {
            Path parent = ksPath.getParent();
            if (parent == null) {
                throw new SecurityException("無效的 HMAC 金鑰父目錄");
            }
            if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(parent);
                hardenFilePermissions(parent, true);
            }
            verifyKeystorePathSafety(ksPath);
            Path realParent = parent.toRealPath(LinkOption.NOFOLLOW_LINKS);
            byte[] cached = KEK_CACHE.get(realParent);
            if (cached != null) {
                return cached;
            }
            Path kekFile = realParent.resolve(".kek_store.bin");
            verifyKeystoreSingleSegment(kekFile);

            boolean forceFallback = Boolean.getBoolean(FORCE_FALLBACK_PROP);
            boolean isWindows = System.getProperty("os.name", "").toLowerCase().contains("win");

            if (Files.exists(kekFile, LinkOption.NOFOLLOW_LINKS)) {
                String content = Files.readString(kekFile, StandardCharsets.UTF_8).trim();
                byte[] kek;
                if (content.startsWith("DPAPI:")) {
                    kek = unprotectWithWindowsDpapi(content.substring("DPAPI:".length()));
                    lastProtectionMode = KeystoreProtectionMode.WINDOWS_DPAPI_AES256_GCM;
                } else if (content.startsWith("PBKDF2")) {
                    kek = deriveFallbackKek(realParent, false);
                    lastProtectionMode = KeystoreProtectionMode.FALLBACK_PBKDF2_AES256_GCM_OS_ACL;
                } else {
                    throw new SecurityException("無法識別的 HMAC 主金鑰儲存格式");
                }
                KEK_CACHE.put(realParent, kek);
                return kek;
            }

            if (isWindows && !forceFallback) {
                try {
                    byte[] rawKek = new byte[32];
                    new SecureRandom().nextBytes(rawKek);
                    String dpapiBlob = protectWithWindowsDpapi(rawKek);
                    Files.writeString(kekFile, "DPAPI:" + dpapiBlob, StandardCharsets.UTF_8);
                    hardenFilePermissions(kekFile, false);
                    lastProtectionMode = KeystoreProtectionMode.WINDOWS_DPAPI_AES256_GCM;
                    KEK_CACHE.put(realParent, rawKek);
                    return rawKek;
                } catch (Exception dpapiErr) {
                    LOG.warning("Windows DPAPI 保護暫時無法使用，改採安全降級模式 PBKDF2+OS-ACL: " + dpapiErr.getMessage());
                }
            }

            byte[] fallbackKek = deriveFallbackKek(realParent, true);
            Files.writeString(kekFile, "PBKDF2", StandardCharsets.UTF_8);
            hardenFilePermissions(kekFile, false);
            lastProtectionMode = KeystoreProtectionMode.FALLBACK_PBKDF2_AES256_GCM_OS_ACL;
            KEK_CACHE.put(realParent, fallbackKek);
            return fallbackKek;
        } catch (SecurityException se) {
            throw se;
        } catch (Exception e) {
            throw new SecurityException("HMAC 主金鑰準備失敗: " + e.getMessage(), e);
        }
    }

    private static byte[] deriveFallbackKek(Path realParent, boolean createSaltIfMissing) throws Exception {
        Path saltFile = realParent.resolve(".kek_salt.bin");
        verifyKeystoreSingleSegment(saltFile);
        byte[] salt;
        if (Files.exists(saltFile, LinkOption.NOFOLLOW_LINKS)) {
            salt = Files.readAllBytes(saltFile);
        } else if (createSaltIfMissing) {
            salt = new byte[32];
            new SecureRandom().nextBytes(salt);
            Files.write(saltFile, salt);
            hardenFilePermissions(saltFile, false);
        } else {
            throw new SecurityException("缺少降級模式金鑰鹽值檔: " + saltFile);
        }
        String material = System.getProperty("user.name", "ledger") + "|" + realParent.toString();
        PBEKeySpec spec = new PBEKeySpec(material.toCharArray(), salt, 120_000, 256);
        SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        return skf.generateSecret(spec).getEncoded();
    }

    private static String protectWithWindowsDpapi(byte[] rawKek) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(
                "powershell", "-NoProfile", "-NonInteractive", "-Command",
                "Add-Type -AssemblyName System.Security; " +
                "$b=[Convert]::FromBase64String($env:LEDGER_KEK_PLAIN); " +
                "$p=[System.Security.Cryptography.ProtectedData]::Protect($b,$null,[System.Security.Cryptography.DataProtectionScope]::CurrentUser); " +
                "[Convert]::ToBase64String($p)");
        pb.environment().put("LEDGER_KEK_PLAIN", Base64.getEncoder().encodeToString(rawKek));
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        int code = p.waitFor();
        if (code != 0 || out.isEmpty()) {
            throw new IOException("PowerShell DPAPI Protect failed (exit=" + code + "): " + out);
        }
        String[] lines = out.split("\\R");
        return lines[lines.length - 1].trim();
    }

    private static byte[] unprotectWithWindowsDpapi(String dpapiBase64) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(
                "powershell", "-NoProfile", "-NonInteractive", "-Command",
                "Add-Type -AssemblyName System.Security; " +
                "$p=[Convert]::FromBase64String($env:LEDGER_KEK_BLOB); " +
                "$b=[System.Security.Cryptography.ProtectedData]::Unprotect($p,$null,[System.Security.Cryptography.DataProtectionScope]::CurrentUser); " +
                "[Convert]::ToBase64String($b)");
        pb.environment().put("LEDGER_KEK_BLOB", dpapiBase64.trim());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        int code = p.waitFor();
        if (code != 0 || out.isEmpty()) {
            throw new IOException("PowerShell DPAPI Unprotect failed (exit=" + code + "): " + out);
        }
        String[] lines = out.split("\\R");
        return Base64.getDecoder().decode(lines[lines.length - 1].trim());
    }

    private static String encryptHmacKeyHex(Path ksPath, String hexKey) {
        try {
            byte[] kek = getOrCreateKek(ksPath);
            byte[] iv = new byte[12];
            new SecureRandom().nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(kek, "AES"), new GCMParameterSpec(128, iv));
            byte[] ct = cipher.doFinal(HexFormat.of().parseHex(hexKey));
            return ENC_PREFIX + HexFormat.of().formatHex(iv) + ":" + HexFormat.of().formatHex(ct);
        } catch (Exception e) {
            throw new BusinessException("加密 HMAC 金鑰失敗: " + e.getMessage(), e);
        }
    }

    private static String decryptHmacKeyHex(Path ksPath, String storedValue) {
        if (!storedValue.startsWith(ENC_PREFIX)) {
            return storedValue; // Backward-compatible read before re-encryption upgrade
        }
        try {
            String rest = storedValue.substring(ENC_PREFIX.length());
            int sep = rest.indexOf(':');
            if (sep <= 0) {
                throw new SecurityException("已毀損的加密金鑰格式");
            }
            byte[] iv = HexFormat.of().parseHex(rest.substring(0, sep));
            byte[] ct = HexFormat.of().parseHex(rest.substring(sep + 1));
            byte[] kek = getOrCreateKek(ksPath);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(kek, "AES"), new GCMParameterSpec(128, iv));
            byte[] plain = cipher.doFinal(ct);
            return HexFormat.of().formatHex(plain);
        } catch (SecurityException se) {
            throw se;
        } catch (Exception e) {
            throw new SecurityException("解密外部 HMAC 金鑰失敗: " + e.getMessage(), e);
        }
    }

    private static void hardenFilePermissions(Path path, boolean isDir) {
        if (forcePermissionFailureForTest) {
            throw new SecurityException("模擬作業系統檔案權限設定失敗，拒絕略過安全保護: " + path);
        }
        try {
            var posix = Files.getFileAttributeView(path, java.nio.file.attribute.PosixFileAttributeView.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (posix != null) {
                Set<PosixFilePermission> perms = isDir
                        ? EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)
                        : EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
                Files.setPosixFilePermissions(path, perms);
                if (!verifyKeystoreOsPermissions(path)) {
                    throw new SecurityException("POSIX 權限驗證未通過: " + path);
                }
                return;
            }
            AclFileAttributeView aclView = Files.getFileAttributeView(path, AclFileAttributeView.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (aclView != null) {
                UserPrincipal owner = aclView.getOwner();
                AclEntry entry = AclEntry.newBuilder()
                        .setType(AclEntryType.ALLOW)
                        .setPrincipal(owner)
                        .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                        .build();
                aclView.setAcl(List.of(entry));
                if (!verifyKeystoreOsPermissions(path)) {
                    throw new SecurityException("Windows ACL 權限驗證未通過: " + path);
                }
                return;
            }
            throw new SecurityException("系統不支援 POSIX 或 Windows ACL 權限控管，無法確保金鑰安全: " + path);
        } catch (SecurityException se) {
            throw se;
        } catch (Exception e) {
            throw new SecurityException("設定 HMAC 金鑰安全權限失敗，禁止靜默略過: " + e.getMessage(), e);
        }
    }

    /** 附件／簽名圖檔儲存根目錄（attachments/，不得為符號連結）。 */
    static Path getAttachmentsRoot() {
        Path root = Paths.get("attachments").toAbsolutePath().normalize();
        if (Files.isSymbolicLink(root)) {
            throw new SecurityException("安全異常：attachments 根目錄不得為符號連結");
        }
        return root;
    }

    /** 儲存路徑片段消毒（拒絕路徑穿越）；附件與簽名圖檔共用。 */
    static String sanitizePathSegment(String value) {
        if (value == null || value.isBlank()) return "";
        String trimmed = value.trim();
        if (trimmed.contains("..") || trimmed.contains("/") || trimmed.contains("\\") || trimmed.indexOf('\0') >= 0) {
            throw new SecurityException("非法附件目錄名稱: " + value);
        }
        return trimmed;
    }

    private static String sanitizeFilename(String name) {
        if (name == null || name.isBlank()) {
            throw new BusinessException("附件檔名不可為空");
        }
        String trimmed = name.trim();
        if (trimmed.contains("..") || trimmed.contains("/") || trimmed.contains("\\") || trimmed.indexOf('\0') >= 0) {
            throw new SecurityException("非法附件檔名（疑似路徑穿越）: " + name);
        }
        return trimmed;
    }

    private static int parseVersionNumber(String version) {
        if (version != null && version.startsWith("v")) {
            try {
                return Integer.parseInt(version.substring(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return 1;
    }

    private static String generateRandomHexKey() {
        byte[] keyBytes = new byte[32];
        new SecureRandom().nextBytes(keyBytes);
        return HexFormat.of().formatHex(keyBytes);
    }

    private static String signPayload(String hexKey, String keyVersion, long voucherId, String docNo, String docDate,
                                      String sha256, String operator) throws Exception {
        String payload = (keyVersion != null ? keyVersion : "v1") + "|"
                + voucherId + "|" + (docNo != null ? docNo : "") + "|"
                + (docDate != null ? docDate : "") + "|" + sha256 + "|" + (operator != null ? operator : "");
        return hmacSha256Hex(hexKey, payload);
    }

    /**
     * HMAC-SHA256（小寫十六進位）：附件簽章與 K 批簽名圖檔防竄改共用，
     * 金鑰一律來自外部 keystore（{@link #getActiveSigningKey()}／
     * {@link #getHmacKeyForVersion(String)}，輪替相容），不另造金鑰儲存。
     */
    static String hmacSha256Hex(String hexKey, String payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(HexFormat.of().parseHex(hexKey), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * 驗證附件雜湊（純檢查，不拋錯、不寫日誌）：
     * VERIFIED（雜湊相符）、UNVERIFIED_LEGACY（舊檔無雜湊，不宣稱已驗證）、
     * MISMATCH（雜湊不符，疑似竄改）、FILE_MISSING（檔案遺失）、
     * DESTROYED（已依保存屆滿銷毀流程銷毀，紀錄列保留備查）。
     */
    public AttachmentVerification verifyAttachment(long attachmentId) {
        try (Connection conn = DbManager.get()) {
            ensureTable(conn);
            String storedHash = null;
            String path = null;
            String attachStatus = null;
            boolean found;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT stored_path, sha256_hex, status FROM voucher_attachments WHERE id = ?")) {
                ps.setLong(1, attachmentId);
                try (ResultSet rs = ps.executeQuery()) {
                    found = rs.next();
                    if (found) {
                        path = rs.getString(1);
                        storedHash = rs.getString(2);
                        attachStatus = rs.getString(3);
                    }
                }
            }
            if (!found) {
                throw new BusinessException("找不到附件 ID: " + attachmentId);
            }
            if ("DESTROYED".equalsIgnoreCase(attachStatus)) {
                return new AttachmentVerification(attachmentId, "DESTROYED", storedHash, null,
                        "附件已依保存屆滿銷毀流程銷毀（紀錄列保留備查）: " + path);
            }
            if (path == null || !Files.exists(Paths.get(path))) {
                return new AttachmentVerification(attachmentId, "FILE_MISSING", storedHash, null,
                        "附件檔案遺失: " + path);
            }
            String actualHash;
            try {
                actualHash = sha256Hex(Paths.get(path));
            } catch (IOException e) {
                throw new BusinessException("讀取附件失敗: " + e.getMessage(), e);
            }
            if (storedHash == null || storedHash.isBlank()) {
                return new AttachmentVerification(attachmentId, "UNVERIFIED_LEGACY", null, actualHash,
                        "舊版附件無雜湊紀錄，無法驗證完整性（UNVERIFIED）");
            }
            if (storedHash.equalsIgnoreCase(actualHash)) {
                return new AttachmentVerification(attachmentId, "VERIFIED", storedHash, actualHash,
                        "雜湊相符，完整性已驗證");
            }
            return new AttachmentVerification(attachmentId, "MISMATCH", storedHash, actualHash,
                    "雜湊不符，檔案可能遭竄改或損毀");
        } catch (BusinessException e) {
            throw e;
        } catch (SQLException e) {
            throw new BusinessException("驗證附件失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 讀取／下載附件：先驗證雜湊，MISMATCH 或 FILE_MISSING 即拒絕並拋錯；
     * 舊檔（UNVERIFIED_LEGACY）允許讀取，但回傳前不宣稱已驗證（呼叫端應提示使用者）。
     * 唯讀角色 AUDITOR 亦可讀取。
     */
    public Path readAttachment(long attachmentId, String operator) {
        String normOp = SessionContext.resolveOperator(operator);
        AttachmentVerification v = verifyAttachment(attachmentId);
        if ("MISMATCH".equals(v.status())) {
            try (Connection conn = DbManager.get()) {
                auditDao.log(conn, "ATTACH_HASH_MISMATCH", "voucher_attachments", attachmentId, normOp,
                        "stored=" + v.storedHash(), "actual=" + v.actualHash());
            } catch (Exception ignored) {
                // 告警日誌寫入失敗不得掩蓋雜湊不符的拒絕。
            }
            throw new BusinessException("附件雜湊不符，檔案可能遭竄改，拒絕讀取（附件 ID: " + attachmentId + "）");
        }
        if ("FILE_MISSING".equals(v.status())) {
            throw new BusinessException("附件檔案遺失，無法讀取（附件 ID: " + attachmentId + "）");
        }
        if ("DESTROYED".equals(v.status())) {
            throw new BusinessException("附件已銷毀，無法讀取（附件 ID: " + attachmentId + "）");
        }
        try (Connection conn = DbManager.get()) {
            auditDao.log(conn, "ATTACH_READ", "voucher_attachments", attachmentId, normOp,
                    null, "status=" + v.status());
        } catch (Exception ignored) {
            // 讀取日誌寫入失敗不阻擋讀取本身。
        }
        String path;
        try (Connection conn = DbManager.get()) {
            ensureTable(conn);
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT stored_path FROM voucher_attachments WHERE id = ?")) {
                ps.setLong(1, attachmentId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new BusinessException("找不到附件 ID: " + attachmentId);
                    }
                    path = rs.getString(1);
                }
            }
        } catch (BusinessException e) {
            throw e;
        } catch (SQLException e) {
            throw new BusinessException("讀取附件失敗: " + e.getMessage(), e);
        }
        return Paths.get(path);
    }

    /**
     * 刪除附件（草稿修正路徑，僅限草稿傳票）。
     * 已過帳傳票附件不可直接刪除：實際銷毀須走
     * DestructionExecutionService 雙人批次流程（J 批）。
     * 已銷毀（DESTROYED）附件紀錄列保留備查，不可再刪除。
     */
    public void deleteAttachment(long attachmentId, String operator) {
        String normOp = SessionContext.resolveOperator(operator);
        // 職責分離白名單：附件刪除僅 MAKER / CHECKER 可執行；ADMIN 與 AUDITOR 一律拒絕。
        SessionContext.requireOperatorRole(normOp, OperatorRole.MAKER, OperatorRole.CHECKER);

        try (Connection conn = DbManager.get()) {
            ensureTable(conn);
            long voucherId = 0;
            String path = null;
            String fileName = null;
            String status = null;
            String attachStatus = null;
            String sql = "SELECT a.voucher_id, a.stored_path, a.file_name, v.status, a.status " +
                    "FROM voucher_attachments a JOIN vouchers v ON v.id = a.voucher_id WHERE a.id = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, attachmentId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new BusinessException("找不到附件 ID: " + attachmentId);
                    }
                    voucherId = rs.getLong(1);
                    path = rs.getString(2);
                    fileName = rs.getString(3);
                    status = rs.getString(4);
                    attachStatus = rs.getString(5);
                }
            }
            if ("DESTROYED".equalsIgnoreCase(attachStatus)) {
                throw new BusinessException("附件已銷毀，紀錄列保留備查，不可再刪除（附件 ID: "
                        + attachmentId + "）");
            }
            if ("POSTED".equalsIgnoreCase(status)) {
                throw new BusinessException("已過帳傳票之原始憑證不可直接刪除（內控保全）。"
                        + "如需銷毀，請經保存屆滿雙人批次銷毀流程（申請與核准須為不同 CHECKER）處理。");
            }
            deleteAttachmentRow(conn, attachmentId, voucherId, fileName, path, normOp);
        } catch (BusinessException e) {
            throw e;
        } catch (SQLException e) {
            throw new BusinessException("刪除附件失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 三參數核准銷毀（J 批起封堵單人實際刪除）。
     *
     * <p>歷史：本路徑原為 CHECKER＋理由＋保存閘門通過後即寫入
     * destruction_log 並物理刪除資料列與檔案（單人核准即執行）。
     * J 批（schema v13）實際銷毀改為雙人批次流程
     * （DestructionExecutionService：申請≠核准、執行前自動備份、
     * 銷毀證明、紀錄列標記 DESTROYED 留痕），本路徑若保留將繞過
     * 雙人核准，故封堵：仍執行完整保存閘門檢查（CHECKER、理由、
     * 未了結、年限屆滿、已登記實際決算完成日——未登記者比照 P0-05
     * 拒絕制；拒絕寫 DESTROY_DENIED，與既有行為一致），閘門通過後
     * 亦拒絕單人執行並導向批次流程，不刪除檔案、不刪紀錄列、
     * 不寫 destruction_log 核准紀錄。</p>
     *
     * <p>取捨：二參數 {@link #deleteAttachment(long, String)} 草稿直接
     * 刪除維持不設閘門——草稿傳票本身可編輯／刪除、尚未成為會計憑證，
     * 保存時鐘未起算（見測試 C19）；若連草稿修正都擋，當年度貼錯附件
     * 將五年內無法更正。草稿附件的正式銷毀紀錄同樣走批次流程。</p>
     */
    public void deleteAttachment(long attachmentId, String operator, String reason) {
        String normOp = SessionContext.resolveOperator(operator);
        OperatorRole role = OperatorRole.resolve(normOp);
        if (role != OperatorRole.CHECKER) {
            throw new BusinessException("附件核准銷毀僅限會計師（審核人，CHECKER）");
        }
        if (reason == null || reason.isBlank()) {
            throw new BusinessException("銷毀附件必須填寫原因");
        }
        long voucherId;
        String status;
        String voucherDate;
        String attachStatus;
        try (Connection conn = DbManager.get()) {
            ensureTable(conn);
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT a.voucher_id, v.status, v.voucher_date, a.status "
                    + "FROM voucher_attachments a JOIN vouchers v ON v.id = a.voucher_id WHERE a.id = ?")) {
                ps.setLong(1, attachmentId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new BusinessException("找不到附件 ID: " + attachmentId);
                    }
                    voucherId = rs.getLong(1);
                    status = rs.getString(2);
                    voucherDate = rs.getString(3);
                    attachStatus = rs.getString(4);
                }
            }
        } catch (BusinessException e) {
            throw e;
        } catch (SQLException e) {
            throw new BusinessException("刪除附件失敗: " + e.getMessage(), e);
        }
        String targetRef = "voucher:" + voucherId + "/attachment:" + attachmentId;
        try {
            if ("DESTROYED".equalsIgnoreCase(attachStatus)) {
                throw new BusinessException("附件已銷毀，紀錄列保留備查，不可重複銷毀（附件 ID: "
                        + attachmentId + "）");
            }
            // 保存閘門檢查（與封堵前一致）：未了結旗標已過帳傳票以
            // isUnsettled 判定；草稿／作廢傳票本身未入帳，其「未過帳」
            // 狀態不是外部未了結事項，故未了結＝否，仍受年限屆滿＋
            // 實際完成日登記兩道檢查。
            int fiscalYear = Integer.parseInt(voucherDate.substring(0, 4));
            boolean unsettled = "POSTED".equalsIgnoreCase(status)
                    && retentionService.isUnsettled("VOUCHER", String.valueOf(voucherId));
            retentionService.requireEligibleForDestruction(
                    "VOUCHER", fiscalYear, LocalDate.now(), unsettled);
        } catch (BusinessException e) {
            retentionService.logDestructionDenied("VOUCHER", targetRef, normOp, e.getMessage());
            throw e;
        }
        String denied = "單人核准銷毀已停用：實際銷毀須經保存屆滿雙人批次流程"
                + "（一位 CHECKER 申請、另一位 CHECKER 核准後執行，"
                + "DestructionExecutionService），本路徑不執行刪除";
        retentionService.logDestructionDenied("VOUCHER", targetRef, normOp, denied);
        throw new BusinessException(denied);
    }

    private void deleteAttachmentRow(Connection conn, long attachmentId, long voucherId,
                                     String fileName, String path, String normOp) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM voucher_attachments WHERE id = ?")) {
            ps.setLong(1, attachmentId);
            ps.executeUpdate();
        }
        auditDao.log(conn, "ATTACH_DELETE", "voucher_attachments", attachmentId, normOp,
                "voucherId=" + voucherId + "; file=" + fileName, "DELETED");
        if (path != null) {
            try { secureOverwriteDelete(Paths.get(path)); } catch (IOException ignored) {}
        }
    }

    /**
     * 覆寫後刪除檔案（J 批銷毀與草稿修正刪除共用）：以零覆寫全檔並
     * 強制寫回（fsync）後刪除，比照 BackupService 明文暫存檔做法。
     * 符號連結與非一般檔案（目錄等）拒絕處理（不跟隨連結刪除目標）；
     * 檔案不存在視為已刪除（冪等，供部分失敗重跑）。
     *
     * <p>注意：SSD 磨損均衡與檔案系統日誌使覆寫不保證物理抹除，
     * 此為降低殘留可讀性的措施，非絕對保證（文件已披露）。</p>
     */
    public static void secureOverwriteDelete(Path path) throws IOException {
        if (path == null || !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(path)
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("拒絕刪除非一般檔案或符號連結: " + path);
        }
        long size = Files.size(path);
        if (size > 0) {
            byte[] zeros = new byte[8192];
            try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(
                    path, java.nio.file.StandardOpenOption.WRITE)) {
                long written = 0;
                while (written < size) {
                    int chunk = (int) Math.min(zeros.length, size - written);
                    ch.write(java.nio.ByteBuffer.wrap(zeros, 0, chunk), written);
                    written += chunk;
                }
                ch.force(true);
            }
        }
        Files.deleteIfExists(path);
    }

    private static String guessContentType(String name) {
        String lower = name.toLowerCase();
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".txt")) return "text/plain";
        if (lower.endsWith(".csv")) return "text/csv";
        if (lower.endsWith(".xlsx")) return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        return "application/octet-stream";
    }
}
