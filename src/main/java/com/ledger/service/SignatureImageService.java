package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.config.TenantPathResolver;
import com.ledger.dao.AuditDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.OperatorRole;
import com.ledger.model.Voucher;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

/**
 * 簽名圖檔（K 批，schema v14）：每位使用者上傳一張簽名圖，傳票於
 * 制單（建立草稿）與審核（過帳）時點快照當時簽名版本識別＋圖檔
 * SHA-256，之後更換簽名不影響已快照傳票。
 *
 * <p><b>定位</b>：內部簽核圖檔，不是政府 CA 電子簽章、不具電子簽章法
 * 效力；正式電子簽章維持系統外。第三簽（APPROVER）維持
 * {@code voucher_signatures} 文字歷程，不做圖檔快照。</p>
 *
 * <p><b>權限</b>：只能上傳／更換自己的簽名——身分經
 * {@link SessionContext#resolveOperator(String)} 強制（正式環境以
 * Session 為準，不信任前端傳入名稱；代他人上傳一律拒絕，ADMIN 亦
 * 不得代上傳）。角色白名單僅 MAKER／CHECKER（實際簽核人員）；
 * ADMIN 僅做使用者／租戶管理、AUDITOR 唯讀，皆不可上傳（唯讀角色
 * 不產生簽核圖檔，避免查核身分與簽核身分混淆）。</p>
 *
 * <p><b>格式</b>：僅 PNG／JPEG，上限 512KB；以 magic bytes 判定實際
 * 格式（不只看副檔名，副檔名須與實際格式相符），並以 JDK ImageIO
 * 解碼驗證與尺寸 sanity 檢查（寬高 1～4096、總像素上限），拒絕
 * 非圖檔、損毀圖檔與解壓縮炸彈式尺寸。</p>
 *
 * <p><b>儲存與防竄改</b>：圖檔存於
 * {@code attachments/<帳套>/signatures/<使用者>/}（比照附件路徑
 * 慣例與符號連結檢查）；版本紀錄存 {@code user_signatures}（更換
 * 保留舊版、版本號遞增、列不可 UPDATE／DELETE）。完整性比照附件：
 * SHA-256 雜湊＋HMAC-SHA256 簽章，金鑰沿用附件外部 keystore 與
 * 輪替機制（{@link AttachmentService} 共用基礎設施，不另造金鑰
 * 儲存、不弱化附件既有保護），{@code key_version} 隨列記錄。</p>
 *
 * <p><b>無簽名不阻斷</b>：未上傳簽名仍可制單／過帳，快照欄位留空，
 * 檢視明示「未設定簽名圖檔」；本批不強制上傳，屬政策決定（文件
 * 明示）。</p>
 *
 * <p><b>保存／銷毀政策（L5，schema v15 區段 3）</b>：被任一傳票
 * 快照引用（制單／審核 snapshot id，含 DRAFT／POSTED／VOID）的
 * 簽名版本不得銷毀——保留至引用傳票依保存規則處理（AQ 帳冊
 * 銷毀刪除引用傳票後引用消失，始可申請）。未被引用的版本可經 J 批雙人銷毀批次（獨立 SIGNATURE
 * 批次，{@link DestructionExecutionService}）銷毀：圖檔覆寫刪除、
 * 版本列標記已銷毀保留追溯（不物理刪列）。現行版本可銷毀
 * （離職使用者清理），銷毀後該使用者視為未設定簽名、不回退舊版；
 * 之後重新上傳版本號續增不重用。使用者離職／停用不自動刪除
 * 簽名，無自動刪除路徑，僅能經雙人批次人工銷毀。</p>
 */
public class SignatureImageService {

    /** 簽名圖檔大小上限：512KB（含等於上限可接受；超過即拒絕）。 */
    public static final long MAX_FILE_SIZE_BYTES = 512L * 1024L;
    /** 尺寸 sanity 上限：寬／高各不得超過 4096 px。 */
    public static final int MAX_DIMENSION_PX = 4096;
    /** 尺寸 sanity 上限：總像素不得超過 8,388,608（4096×2048）。 */
    public static final long MAX_PIXELS = 8_388_608L;
    /** 未設定簽名圖檔的明示文字（傳票檢視／匯出共用）。 */
    public static final String NOT_SET_LABEL = "未設定簽名圖檔";
    /** 定位明示：內部簽核圖檔、非政府 CA 電子簽章。 */
    public static final String DISCLAIMER =
            "內部簽核圖檔，不是政府 CA 電子簽章、不具電子簽章法效力";

    private static final Object UPLOAD_LOCK = new Object();
    private static final DateTimeFormatter UPLOADED_AT_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 使用者簽名圖檔版本一列（user_signatures；destroyed* 為 L5 銷毀標記，未銷毀皆 null）。 */
    public record UserSignature(
            long id,
            String username,
            int version,
            String fileName,
            String storedPath,
            String contentType,
            long fileSize,
            int width,
            int height,
            String sha256Hex,
            String hmacSignature,
            String keyVersion,
            String uploadedAt,
            String destroyedAt,
            String destroyedBy,
            String destructionBatchId
    ) {
        /** 是否已依 L5 雙人批次銷毀（圖檔已覆寫刪除、版本列保留追溯）。 */
        public boolean isDestroyed() {
            return destroyedAt != null;
        }
    }

    private static final String SIGNATURE_COLUMNS =
            "id, username, version, file_name, stored_path, content_type, "
                    + "file_size, width, height, sha256_hex, hmac_signature, "
                    + "key_version, uploaded_at, destroyed_at, destroyed_by, "
                    + "destruction_batch_id";

    /**
     * 簽名快照（寫入傳票欄位的版本識別＋圖檔 SHA-256）。
     * 未設定簽名時三欄皆 null（{@link #isSet()} 為 false）。
     */
    public record SignatureSnapshot(Long signatureId, Integer version, String sha256Hex) {
        public static final SignatureSnapshot NOT_SET = new SignatureSnapshot(null, null, null);

        public boolean isSet() {
            return signatureId != null && version != null
                    && sha256Hex != null && !sha256Hex.isBlank();
        }
    }

    /** 驗證狀態（結構化三態精神：未設定／已驗證／異常明示，不靜默）。 */
    public enum VerificationStatus {
        /** 未設定簽名圖檔（快照為空；不阻斷制單／過帳）。 */
        NOT_SET,
        /** 圖檔存在、SHA-256 與 HMAC 皆與快照相符。 */
        VERIFIED,
        /** 快照指向的簽名版本紀錄不存在。 */
        RECORD_MISSING,
        /** 圖檔遺失。 */
        FILE_MISSING,
        /** 圖檔 SHA-256 與快照不符（疑似竄改或損毀）。 */
        HASH_MISMATCH,
        /** HMAC 簽章不符（紀錄或圖檔疑似竄改）。 */
        HMAC_MISMATCH,
        /** 對應 key_version 金鑰不存在（keystore 遺失或未保留舊版）。 */
        KEY_MISSING,
        /** 簽名版本已依 L5 雙人批次銷毀（圖檔覆寫刪除，快照雜湊保留）。 */
        DESTROYED
    }

    /** 單一簽核角色的簽名驗證結果。 */
    public record SignatureVerification(
            String role,
            String signerName,
            VerificationStatus status,
            Long signatureId,
            Integer version,
            String snapshotSha256,
            String actualSha256,
            String message
    ) {
        public boolean verified() {
            return status == VerificationStatus.VERIFIED;
        }
    }

    /**
     * 傳票檢視用簽名呈現資料：狀態＋（驗證通過時）圖檔 bytes。
     * 未設定時 configured=false、message 明示「未設定簽名圖檔」；
     * 竄改／遺失時不回傳圖檔 bytes（不把疑似竄改圖檔當真簽名呈現），
     * status／message 明示異常。
     */
    public record VoucherSignatureView(
            String role,
            String signerName,
            boolean configured,
            Long signatureId,
            Integer version,
            String sha256Hex,
            String contentType,
            byte[] imageBytes,
            VerificationStatus status,
            String message
    ) {}

    private final AuditDao auditDao;
    private final VoucherDao voucherDao;

    public SignatureImageService() {
        this(new AuditDao(), new VoucherDao());
    }

    public SignatureImageService(AuditDao auditDao, VoucherDao voucherDao) {
        this.auditDao = auditDao;
        this.voucherDao = voucherDao;
    }

    // ---- 上傳／更換（僅本人、僅 MAKER／CHECKER） ----

    /** 上傳／更換自己的簽名圖檔（自檔案路徑讀取）。 */
    public UserSignature uploadOwnSignature(Path sourceFile, String operator) {
        if (sourceFile == null || Files.isSymbolicLink(sourceFile)
                || !Files.exists(sourceFile, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(sourceFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new BusinessException("簽名圖檔不存在或為不安全之符號連結");
        }
        byte[] bytes;
        try {
            if (Files.size(sourceFile) > MAX_FILE_SIZE_BYTES) {
                throw new BusinessException("簽名圖檔超過大小上限 512KB（實際 "
                        + Files.size(sourceFile) + " bytes）");
            }
            bytes = Files.readAllBytes(sourceFile);
        } catch (BusinessException e) {
            throw e;
        } catch (IOException e) {
            throw new BusinessException("讀取簽名圖檔失敗: " + e.getMessage(), e);
        }
        String fileName = sourceFile.getFileName() == null
                ? "" : sourceFile.getFileName().toString();
        return uploadOwnSignature(bytes, fileName, operator);
    }

    /** 上傳／更換自己的簽名圖檔（位元組版；UI 預覽與測試共用）。 */
    public UserSignature uploadOwnSignature(byte[] bytes, String fileName, String operator) {
        String normOp = SessionContext.resolveOperator(operator);
        return uploadSignatureFor(normOp, bytes, fileName, normOp);
    }

    /**
     * 上傳簽名圖檔至指定使用者：目標必須就是操作者本人，否則拒絕
     * （含 ADMIN 代他人上傳）。正式環境操作者身分以 Session 為準
     * （{@link SessionContext#resolveOperator(String)}），前端傳入
     * 名稱與 Session 不符即拒絕，不信任前端名稱。
     */
    public UserSignature uploadSignatureFor(String targetUsername, byte[] bytes,
                                            String fileName, String operator) {
        String normOp = SessionContext.resolveOperator(operator);
        // 職責分離白名單：僅 MAKER／CHECKER 可上傳自己的簽名；
        // ADMIN（僅人員管理）與 AUDITOR（唯讀）一律拒絕。
        SessionContext.requireOperatorRole(normOp, OperatorRole.MAKER, OperatorRole.CHECKER);
        String canonicalOp = OperatorRole.normalize(normOp);
        if (targetUsername == null || targetUsername.isBlank()
                || !OperatorRole.normalize(targetUsername).equalsIgnoreCase(canonicalOp)) {
            throw new BusinessException("簽名圖檔只能上傳／更換自己的，"
                    + "不得代他人上傳（操作者：" + canonicalOp
                    + "，目標：" + targetUsername + "）");
        }
        ValidatedImage image = validateImage(bytes, fileName);
        String sha256 = AttachmentService.sha256Hex(bytes);

        synchronized (UPLOAD_LOCK) {
            Path target = null;
            try (Connection conn = DbManager.get()) {
                DbManager.ensureSignatureDestructionSchema(conn);
                boolean originAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    int nextVersion = nextVersion(conn, canonicalOp);
                    String clientKey = AttachmentService.sanitizePathSegment(
                            Paths.get(DbManager.getCurrentDbPath()).getFileName().toString()
                                    .replace(".db", ""));
                    Path attachmentsRoot = AttachmentService.getAttachmentsRoot();
                    Path dir = attachmentsRoot.resolve(clientKey).resolve("signatures")
                            .resolve(canonicalOp.toLowerCase(Locale.ROOT)).normalize();
                    TenantPathResolver.assertNoSymlinkOrJunction(dir, attachmentsRoot);
                    Files.createDirectories(dir);
                    TenantPathResolver.assertNoSymlinkOrJunction(dir, attachmentsRoot);
                    String storedName = "v" + nextVersion + "-" + sha256.substring(0, 16)
                            + "." + image.extension();
                    target = dir.resolve(storedName).normalize();
                    TenantPathResolver.assertNoSymlinkOrJunction(target, attachmentsRoot);
                    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                        throw new BusinessException("簽名圖檔儲存路徑已存在，拒絕覆寫舊版本: "
                                + storedName);
                    }
                    Files.write(target, bytes);
                    // 落地後再驗一次雜湊，確保寫入過程無損毀（比照附件）。
                    if (!AttachmentService.sha256Hex(target).equals(sha256)) {
                        throw new BusinessException("簽名圖檔寫入後雜湊不符，上傳已中止");
                    }
                    String relativeStored = Paths.get("attachments", clientKey, "signatures",
                                    canonicalOp.toLowerCase(Locale.ROOT), storedName)
                            .toString().replace('\\', '/');

                    AttachmentService.VersionedKey activeKey =
                            AttachmentService.getActiveSigningKey();
                    String hmac = hmacFor(activeKey.hexKey(), activeKey.version(),
                            canonicalOp, nextVersion, sha256, image.contentType());
                    String uploadedAt = LocalDateTime.now().format(UPLOADED_AT_FMT);
                    String safeFileName = sanitizeFileName(fileName, image.extension());

                    long id;
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO user_signatures (username, version, file_name, stored_path, "
                                    + "content_type, file_size, width, height, sha256_hex, "
                                    + "hmac_signature, key_version, uploaded_at) "
                                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            Statement.RETURN_GENERATED_KEYS)) {
                        ps.setString(1, canonicalOp);
                        ps.setInt(2, nextVersion);
                        ps.setString(3, safeFileName);
                        ps.setString(4, relativeStored);
                        ps.setString(5, image.contentType());
                        ps.setLong(6, bytes.length);
                        ps.setInt(7, image.width());
                        ps.setInt(8, image.height());
                        ps.setString(9, sha256);
                        ps.setString(10, hmac);
                        ps.setString(11, activeKey.version());
                        ps.setString(12, uploadedAt);
                        ps.executeUpdate();
                        try (ResultSet keys = ps.getGeneratedKeys()) {
                            id = keys.next() ? keys.getLong(1) : 0;
                        }
                    }
                    // 審計：首次上傳與更換分開記錄，含版本／雜湊／金鑰版本。
                    auditDao.log(conn,
                            nextVersion == 1 ? "SIGNATURE_IMAGE_UPLOAD" : "SIGNATURE_IMAGE_REPLACE",
                            "user_signatures", id, canonicalOp,
                            nextVersion == 1 ? null : "version=" + (nextVersion - 1),
                            "username=" + canonicalOp + "; version=" + nextVersion
                                    + "; sha256=" + sha256
                                    + "; keyVersion=" + activeKey.version()
                                    + "; file=" + safeFileName);
                    conn.commit();
                    return new UserSignature(id, canonicalOp, nextVersion, safeFileName,
                            relativeStored, image.contentType(), bytes.length,
                            image.width(), image.height(), sha256, hmac,
                            activeKey.version(), uploadedAt, null, null, null);
                } catch (Exception e) {
                    conn.rollback();
                    if (target != null) {
                        try {
                            Files.deleteIfExists(target);
                        } catch (IOException ignored) {
                            // 回滾清理失敗不掩蓋原例外；孤兒檔不被任何紀錄參照。
                        }
                    }
                    if (e instanceof BusinessException be) {
                        throw be;
                    }
                    throw new BusinessException("上傳簽名圖檔失敗: " + e.getMessage(), e);
                } finally {
                    conn.setAutoCommit(originAutoCommit);
                }
            } catch (SQLException e) {
                throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
            }
        }
    }

    private static int nextVersion(Connection conn, String username) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COALESCE(MAX(version), 0) FROM user_signatures "
                        + "WHERE username = ? COLLATE NOCASE")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                return (rs.next() ? rs.getInt(1) : 0) + 1;
            }
        }
    }

    private static String sanitizeFileName(String fileName, String extension) {
        String name = fileName == null ? "" : Paths.get(fileName).getFileName().toString().trim();
        if (name.isBlank() || name.contains("..") || name.contains("/") || name.contains("\\")) {
            return "signature." + extension;
        }
        return name;
    }

    // ---- 查詢（本人現行簽名／版本歷史） ----

    /** 目前操作者自己的現行簽名（最新版本）；未上傳回傳空。 */
    public Optional<UserSignature> currentOwnSignature(String operator) {
        String canonical = OperatorRole.normalize(SessionContext.resolveOperator(operator));
        try (Connection conn = DbManager.get()) {
            return currentSignature(conn, canonical);
        } catch (SQLException e) {
            throw new BusinessException("查詢簽名圖檔失敗: " + e.getMessage(), e);
        }
    }

    /** 目前操作者自己的全部簽名版本（舊版保留、含已銷毀標記，依版本升冪）。 */
    public List<UserSignature> listOwnSignatureVersions(String operator) {
        String canonical = OperatorRole.normalize(SessionContext.resolveOperator(operator));
        try (Connection conn = DbManager.get()) {
            DbManager.ensureSignatureDestructionSchema(conn);
            try (PreparedStatement ps = conn.prepareStatement(
                     "SELECT " + SIGNATURE_COLUMNS + " FROM user_signatures "
                             + "WHERE username = ? COLLATE NOCASE ORDER BY version")) {
            ps.setString(1, canonical);
                List<UserSignature> list = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(mapSignature(rs));
                    }
                }
                return list;
            }
        } catch (SQLException e) {
            throw new BusinessException("查詢簽名圖檔版本失敗: " + e.getMessage(), e);
        }
    }

    static Optional<UserSignature> currentSignature(Connection conn, String username)
            throws SQLException {
        DbManager.ensureSignatureDestructionSchema(conn);
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + SIGNATURE_COLUMNS + " FROM user_signatures "
                        + "WHERE username = ? COLLATE NOCASE ORDER BY version DESC LIMIT 1")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                UserSignature latest = mapSignature(rs);
                // L5：現行版本已銷毀 → 視為未設定簽名，不回退舊版本
                //（避免已銷毀的現行簽名被舊版默默取代）。
                return latest.isDestroyed() ? Optional.empty() : Optional.of(latest);
            }
        }
    }

    private static UserSignature mapSignature(ResultSet rs) throws SQLException {
        return new UserSignature(
                rs.getLong("id"),
                rs.getString("username"),
                rs.getInt("version"),
                rs.getString("file_name"),
                rs.getString("stored_path"),
                rs.getString("content_type"),
                rs.getLong("file_size"),
                rs.getInt("width"),
                rs.getInt("height"),
                rs.getString("sha256_hex"),
                rs.getString("hmac_signature"),
                rs.getString("key_version"),
                rs.getString("uploaded_at"),
                rs.getString("destroyed_at"),
                rs.getString("destroyed_by"),
                rs.getString("destruction_batch_id"));
    }

    /**
     * 快照查詢（VoucherService 建立／過帳交易內使用）：回傳該使用者
     * 目前簽名版本識別＋SHA-256；未上傳、或使用者名稱無法解析為
     * 已知身分（歷史資料）時回傳 {@link SignatureSnapshot#NOT_SET}，
     * 不阻斷制單／過帳（無簽名不阻斷政策）。
     */
    static SignatureSnapshot currentSnapshot(Connection conn, String username) throws SQLException {
        if (username == null || username.isBlank()) {
            return SignatureSnapshot.NOT_SET;
        }
        String canonical;
        try {
            canonical = OperatorRole.normalize(username);
        } catch (BusinessException e) {
            return SignatureSnapshot.NOT_SET;
        }
        return currentSignature(conn, canonical)
                .map(sig -> new SignatureSnapshot(sig.id(), sig.version(), sig.sha256Hex()))
                .orElse(SignatureSnapshot.NOT_SET);
    }

    // ---- 圖檔讀取與驗證 ----

    /**
     * 讀取簽名圖檔 bytes（UI 預覽用）：先驗證 SHA-256 與 HMAC，
     * 竄改／遺失／金鑰遺失即明示拒絕，不回傳疑似竄改圖檔。
     */
    public byte[] readSignatureImage(UserSignature signature) {
        SignatureVerification verification = verifySnapshot("SELF", signature.username(),
                new SignatureSnapshot(signature.id(), signature.version(), signature.sha256Hex()));
        if (!verification.verified()) {
            throw new BusinessException("簽名圖檔驗證失敗（" + verification.status()
                    + "）：" + verification.message());
        }
        try {
            return Files.readAllBytes(Paths.get(signature.storedPath()));
        } catch (IOException e) {
            throw new BusinessException("讀取簽名圖檔失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 驗證一張傳票的制單／審核簽名快照與圖檔現況是否一致：
     * 存在性、SHA-256、HMAC 逐項檢查，竄改或遺失明示回報
     * （結構化結果），不靜默。未設定回報 NOT_SET（不視為異常）。
     */
    public List<SignatureVerification> verifyVoucherSignatures(long voucherId) {
        Voucher voucher = loadVoucher(voucherId);
        return List.of(
                verifySnapshot("PREPARER", voucher.preparer(),
                        new SignatureSnapshot(voucher.preparerSignatureId(),
                                voucher.preparerSignatureVersion(),
                                voucher.preparerSignatureSha256())),
                verifySnapshot("REVIEWER", voucher.reviewer(),
                        new SignatureSnapshot(voucher.reviewerSignatureId(),
                                voucher.reviewerSignatureVersion(),
                                voucher.reviewerSignatureSha256())));
    }

    /**
     * 傳票檢視資料：制單／審核簽名圖（驗證通過才給 bytes）或
     * 「未設定簽名圖檔」明示；竄改／遺失明示異常且不給圖。
     */
    public List<VoucherSignatureView> voucherSignatureViews(long voucherId) {
        Voucher voucher = loadVoucher(voucherId);
        return List.of(
                viewOf("PREPARER", voucher.preparer(),
                        new SignatureSnapshot(voucher.preparerSignatureId(),
                                voucher.preparerSignatureVersion(),
                                voucher.preparerSignatureSha256())),
                viewOf("REVIEWER", voucher.reviewer(),
                        new SignatureSnapshot(voucher.reviewerSignatureId(),
                                voucher.reviewerSignatureVersion(),
                                voucher.reviewerSignatureSha256())));
    }

    private Voucher loadVoucher(long voucherId) {
        try (Connection conn = DbManager.get()) {
            return voucherDao.findById(conn, voucherId)
                    .orElseThrow(() -> new BusinessException("傳票不存在: ID " + voucherId));
        } catch (SQLException e) {
            throw new BusinessException("查詢傳票失敗: " + e.getMessage(), e);
        }
    }

    private VoucherSignatureView viewOf(String role, String signerName, SignatureSnapshot snapshot) {
        SignatureVerification verification = verifySnapshot(role, signerName, snapshot);
        if (!snapshot.isSet()) {
            return new VoucherSignatureView(role, signerName, false, null, null, null, null,
                    null, VerificationStatus.NOT_SET, NOT_SET_LABEL);
        }
        byte[] bytes = null;
        String contentType = null;
        if (verification.verified()) {
            try (Connection conn = DbManager.get()) {
                Optional<UserSignature> record = findById(conn, snapshot.signatureId());
                if (record.isPresent()) {
                    contentType = record.get().contentType();
                    bytes = Files.readAllBytes(Paths.get(record.get().storedPath()));
                }
            } catch (IOException | SQLException e) {
                return new VoucherSignatureView(role, signerName, true, snapshot.signatureId(),
                        snapshot.version(), snapshot.sha256Hex(), contentType, null,
                        VerificationStatus.FILE_MISSING,
                        "簽名圖檔讀取失敗：" + e.getMessage());
            }
        }
        return new VoucherSignatureView(role, signerName, true, snapshot.signatureId(),
                snapshot.version(), snapshot.sha256Hex(), contentType, bytes,
                verification.status(), verification.message());
    }

    private SignatureVerification verifySnapshot(String role, String signerName,
                                                 SignatureSnapshot snapshot) {
        if (snapshot == null || !snapshot.isSet()) {
            return new SignatureVerification(role, signerName, VerificationStatus.NOT_SET,
                    null, null, null, null, NOT_SET_LABEL);
        }
        UserSignature record;
        try (Connection conn = DbManager.get()) {
            Optional<UserSignature> found = findById(conn, snapshot.signatureId());
            if (found.isEmpty()) {
                return new SignatureVerification(role, signerName,
                        VerificationStatus.RECORD_MISSING, snapshot.signatureId(),
                        snapshot.version(), snapshot.sha256Hex(), null,
                        "簽名版本紀錄不存在（signatureId=" + snapshot.signatureId() + "）");
            }
            record = found.get();
        } catch (SQLException e) {
            throw new BusinessException("查詢簽名圖檔紀錄失敗: " + e.getMessage(), e);
        }
        if (record.isDestroyed()) {
            return new SignatureVerification(role, signerName,
                    VerificationStatus.DESTROYED, snapshot.signatureId(),
                    snapshot.version(), snapshot.sha256Hex(), null,
                    "簽名版本已依銷毀批次 [" + record.destructionBatchId() + "] 銷毀（"
                            + record.destroyedAt() + "，執行人 " + record.destroyedBy()
                            + "），圖檔已覆寫刪除；傳票快照雜湊保留備查");
        }
        if (record.version() != snapshot.version()
                || !record.sha256Hex().equalsIgnoreCase(snapshot.sha256Hex())) {
            return new SignatureVerification(role, signerName,
                    VerificationStatus.HASH_MISMATCH, snapshot.signatureId(),
                    snapshot.version(), snapshot.sha256Hex(), record.sha256Hex(),
                    "簽名版本紀錄與傳票快照不符（紀錄可能遭竄改）");
        }
        Path path = Paths.get(record.storedPath()).toAbsolutePath().normalize();
        try {
            TenantPathResolver.assertNoSymlinkOrJunction(
                    path, AttachmentService.getAttachmentsRoot());
        } catch (RuntimeException e) {
            return new SignatureVerification(role, signerName,
                    VerificationStatus.FILE_MISSING, snapshot.signatureId(),
                    snapshot.version(), snapshot.sha256Hex(), null,
                    "簽名圖檔路徑不安全或不存在：" + record.storedPath());
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return new SignatureVerification(role, signerName,
                    VerificationStatus.FILE_MISSING, snapshot.signatureId(),
                    snapshot.version(), snapshot.sha256Hex(), null,
                    "簽名圖檔遺失：" + record.storedPath());
        }
        String actualSha;
        try {
            actualSha = AttachmentService.sha256Hex(path);
        } catch (IOException e) {
            return new SignatureVerification(role, signerName,
                    VerificationStatus.FILE_MISSING, snapshot.signatureId(),
                    snapshot.version(), snapshot.sha256Hex(), null,
                    "簽名圖檔讀取失敗：" + e.getMessage());
        }
        if (!actualSha.equalsIgnoreCase(snapshot.sha256Hex())) {
            return new SignatureVerification(role, signerName,
                    VerificationStatus.HASH_MISMATCH, snapshot.signatureId(),
                    snapshot.version(), snapshot.sha256Hex(), actualSha,
                    "簽名圖檔 SHA-256 與傳票快照不符，檔案可能遭竄改或損毀");
        }
        String hexKey = AttachmentService.getHmacKeyForVersion(record.keyVersion());
        if (hexKey == null) {
            return new SignatureVerification(role, signerName,
                    VerificationStatus.KEY_MISSING, snapshot.signatureId(),
                    snapshot.version(), snapshot.sha256Hex(), actualSha,
                    "HMAC 金鑰版本 " + record.keyVersion()
                            + " 不存在於外部 keystore，無法驗證簽章");
        }
        String actualHmac;
        try {
            actualHmac = hmacFor(hexKey, record.keyVersion(), record.username(),
                    record.version(), actualSha, record.contentType());
        } catch (BusinessException e) {
            throw e;
        }
        if (!MessageDigest.isEqual(
                record.hmacSignature().getBytes(StandardCharsets.UTF_8),
                actualHmac.getBytes(StandardCharsets.UTF_8))) {
            return new SignatureVerification(role, signerName,
                    VerificationStatus.HMAC_MISMATCH, snapshot.signatureId(),
                    snapshot.version(), snapshot.sha256Hex(), actualSha,
                    "簽名圖檔 HMAC 簽章不符，紀錄或圖檔可能遭竄改");
        }
        return new SignatureVerification(role, signerName, VerificationStatus.VERIFIED,
                snapshot.signatureId(), snapshot.version(), snapshot.sha256Hex(), actualSha,
                "簽名圖檔完整性已驗證（SHA-256＋HMAC 相符）");
    }

    private static Optional<UserSignature> findById(Connection conn, long id) throws SQLException {
        DbManager.ensureSignatureDestructionSchema(conn);
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT " + SIGNATURE_COLUMNS + " FROM user_signatures WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapSignature(rs)) : Optional.empty();
            }
        }
    }

    /** HMAC payload：與附件簽章同機制、不同前綴，避免跨用途重放。 */
    static String hmacFor(String hexKey, String keyVersion, String username,
                                  int version, String sha256, String contentType) {
        String payload = "USER_SIGNATURE|"
                + (keyVersion != null ? keyVersion : "v1") + "|"
                + username + "|" + version + "|" + sha256 + "|" + contentType;
        try {
            return AttachmentService.hmacSha256Hex(hexKey, payload);
        } catch (Exception e) {
            throw new BusinessException("簽名圖檔 HMAC 簽章計算失敗: " + e.getMessage(), e);
        }
    }

    // ---- 圖檔格式驗證（magic bytes＋ImageIO 解碼＋尺寸 sanity） ----

    private record ValidatedImage(String contentType, String extension, int width, int height) {}

    private static ValidatedImage validateImage(byte[] bytes, String fileName) {
        if (bytes == null || bytes.length == 0) {
            throw new BusinessException("簽名圖檔不可為空");
        }
        if (bytes.length > MAX_FILE_SIZE_BYTES) {
            throw new BusinessException("簽名圖檔超過大小上限 512KB（實際 "
                    + bytes.length + " bytes）");
        }
        String detected = detectFormatByMagicBytes(bytes);
        if (detected == null) {
            throw new BusinessException("簽名圖檔格式不符：僅允許 PNG／JPEG 圖檔"
                    + "（以 magic bytes 判定，非圖檔或格式不符一律拒絕）");
        }
        String ext = AttachmentService.extensionOf(fileName);
        boolean extMatches = "png".equals(detected)
                ? "png".equals(ext)
                : ("jpg".equals(ext) || "jpeg".equals(ext));
        if (!extMatches) {
            throw new BusinessException("簽名圖檔副檔名與實際格式不符：檔案內容為 "
                    + detected.toUpperCase(Locale.ROOT) + "，檔名為 " + fileName);
        }
        int width;
        int height;
        try (ImageInputStream input = ImageIO.createImageInputStream(
                new ByteArrayInputStream(bytes))) {
            if (input == null) {
                throw new BusinessException("簽名圖檔無法解碼，拒絕上傳");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new BusinessException("簽名圖檔無法解碼，拒絕上傳");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input);
                width = reader.getWidth(0);
                height = reader.getHeight(0);
                if (width <= 0 || height <= 0
                        || width > MAX_DIMENSION_PX || height > MAX_DIMENSION_PX
                        || (long) width * (long) height > MAX_PIXELS) {
                    throw new BusinessException("簽名圖檔尺寸不合理：" + width + "×" + height
                            + "（寬高上限 " + MAX_DIMENSION_PX + "px、總像素上限 "
                            + MAX_PIXELS + "）");
                }
                BufferedImage decoded = reader.read(0);
                if (decoded == null) {
                    throw new BusinessException("簽名圖檔無法解碼，拒絕上傳");
                }
            } finally {
                reader.dispose();
            }
        } catch (BusinessException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            throw new BusinessException("簽名圖檔無法解碼或已損毀，拒絕上傳: "
                    + e.getMessage(), e);
        }
        return new ValidatedImage(
                "png".equals(detected) ? "image/png" : "image/jpeg",
                "png".equals(detected) ? "png" : "jpg",
                width, height);
    }

    /** magic bytes 判定：PNG 簽章 8 bytes；JPEG SOI＋marker 前綴 FF D8 FF。 */
    private static String detectFormatByMagicBytes(byte[] bytes) {
        if (bytes.length >= 8
                && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E
                && bytes[3] == 0x47 && bytes[4] == 0x0D && bytes[5] == 0x0A
                && bytes[6] == 0x1A && bytes[7] == 0x0A) {
            return "png";
        }
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8
                && (bytes[2] & 0xFF) == 0xFF) {
            return "jpeg";
        }
        return null;
    }
}
