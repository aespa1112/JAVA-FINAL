package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AuditDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.OperatorRole;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.sql.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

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
 *       已過帳傳票附件一律不得以舊的二參數刪除直接刪除；須走
 *       {@link #deleteAttachment(long, String, String)} 核准銷毀路徑
 *       （CHECKER＋理由＋RetentionPolicyService 閘門：年限屆滿且未了結＝否）。
 *       草稿傳票附件不在第 38 條保留範圍（保存時鐘尚未起算），維持原有刪除規則。</li>
 * </ul>
 */
public class AttachmentService {

    /** 附件大小上限：10 MB。 */
    public static final long MAX_FILE_SIZE_BYTES = 10L * 1024L * 1024L;

    /** 允許的副檔名白名單（小寫，不含點）。 */
    public static final Set<String> ALLOWED_EXTENSIONS =
            Set.of("pdf", "jpg", "jpeg", "png", "txt", "csv", "xlsx");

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
            String sha256Hex
    ) {
        /** 相容舊版 9 欄位建構（雜湊為 null，視為未驗證舊檔）。 */
        public Attachment(long id, long voucherId, String fileName, String storedPath,
                          String contentType, long fileSize, String uploadedBy,
                          String uploadedAt, String remark) {
            this(id, voucherId, fileName, storedPath, contentType, fileSize,
                    uploadedBy, uploadedAt, remark, null);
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
        /** 驗證狀態：VERIFIED／UNVERIFIED_LEGACY／MISMATCH／FILE_MISSING。 */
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
                "sha256_hex TEXT" +
                ")"
            );
            st.execute("CREATE INDEX IF NOT EXISTS idx_attach_voucher ON voucher_attachments(voucher_id)");
            ensureHashColumn(conn);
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

    public Attachment addAttachment(long voucherId, Path sourceFile, String remark, String operator) {
        String normOp = OperatorRole.normalize(operator);
        // 職責分離白名單：附件上傳僅 MAKER / CHECKER（會計作業人員）可執行；
        // ADMIN（僅人員管理）與 AUDITOR（唯讀）一律拒絕。
        SessionContext.requireOperatorRole(normOp, OperatorRole.MAKER, OperatorRole.CHECKER);
        if (!Files.exists(sourceFile) || !Files.isRegularFile(sourceFile)) {
            throw new BusinessException("附件檔案不存在");
        }
        String originalName = sourceFile.getFileName().toString();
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

            String clientKey = Paths.get(DbManager.getCurrentDbPath()).getFileName().toString().replace(".db", "");
            Path dir = Paths.get("attachments", clientKey, String.valueOf(voucherId));
            Files.createDirectories(dir);

            String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
            String storedName = stamp + "_" + originalName;
            Path target = dir.resolve(storedName);
            Files.copy(sourceFile, target, StandardCopyOption.REPLACE_EXISTING);

            // 寫入前再驗一次落地檔案的雜湊，確保複製過程無損毀。
            String storedHash = sha256Hex(target);
            if (!storedHash.equals(sourceHash)) {
                try { Files.deleteIfExists(target); } catch (IOException ignored) {}
                throw new BusinessException("附件寫入後雜湊不符，上傳已中止");
            }
            long size = Files.size(target);
            String contentType = guessContentType(originalName);

            String sql = "INSERT INTO voucher_attachments " +
                    "(voucher_id, file_name, stored_path, content_type, file_size, uploaded_by, remark, sha256_hex) " +
                    "VALUES (?,?,?,?,?,?,?,?)";
            long id;
            try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                ps.setLong(1, voucherId);
                ps.setString(2, originalName);
                ps.setString(3, target.toString().replace('\\', '/'));
                ps.setString(4, contentType);
                ps.setLong(5, size);
                ps.setString(6, normOp);
                ps.setString(7, remark);
                ps.setString(8, sourceHash);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    id = keys.next() ? keys.getLong(1) : 0;
                }
            }
            auditDao.log(conn, "ATTACH_ADD", "voucher_attachments", id, normOp,
                    null, "voucherId=" + voucherId + "; file=" + originalName + "; sha256=" + sourceHash);
            return new Attachment(id, voucherId, originalName, target.toString(),
                    contentType, size, normOp, LocalDateTime.now().toString(), remark, sourceHash);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("上傳原始憑證失敗: " + e.getMessage(), e);
        }
    }

    public List<Attachment> listByVoucher(long voucherId) {
        List<Attachment> list = new ArrayList<>();
        try (Connection conn = DbManager.get()) {
            ensureTable(conn);
            String sql = "SELECT id, voucher_id, file_name, stored_path, content_type, file_size, " +
                    "uploaded_by, uploaded_at, remark, sha256_hex FROM voucher_attachments WHERE voucher_id = ? ORDER BY id";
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
                                rs.getString("sha256_hex")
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
     * 驗證附件雜湊（純檢查，不拋錯、不寫日誌）：
     * VERIFIED（雜湊相符）、UNVERIFIED_LEGACY（舊檔無雜湊，不宣稱已驗證）、
     * MISMATCH（雜湊不符，疑似竄改）、FILE_MISSING（檔案遺失）。
     */
    public AttachmentVerification verifyAttachment(long attachmentId) {
        try (Connection conn = DbManager.get()) {
            ensureTable(conn);
            String storedHash = null;
            String path = null;
            boolean found;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT stored_path, sha256_hex FROM voucher_attachments WHERE id = ?")) {
                ps.setLong(1, attachmentId);
                try (ResultSet rs = ps.executeQuery()) {
                    found = rs.next();
                    if (found) {
                        path = rs.getString(1);
                        storedHash = rs.getString(2);
                    }
                }
            }
            if (!found) {
                throw new BusinessException("找不到附件 ID: " + attachmentId);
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
        String normOp = OperatorRole.normalize(operator);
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
     * 刪除附件（原有行為，僅限草稿傳票）。
     * 已過帳傳票附件不可直接刪除：請改用核准銷毀
     * {@link #deleteAttachment(long, String, String)}（CHECKER＋理由＋保存年限閘門）。
     */
    public void deleteAttachment(long attachmentId, String operator) {
        String normOp = OperatorRole.normalize(operator);
        // 職責分離白名單：附件刪除僅 MAKER / CHECKER 可執行；ADMIN 與 AUDITOR 一律拒絕。
        SessionContext.requireOperatorRole(normOp, OperatorRole.MAKER, OperatorRole.CHECKER);

        try (Connection conn = DbManager.get()) {
            ensureTable(conn);
            long voucherId = 0;
            String path = null;
            String fileName = null;
            String status = null;
            String sql = "SELECT a.voucher_id, a.stored_path, a.file_name, v.status " +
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
                }
            }
            if ("POSTED".equalsIgnoreCase(status)) {
                throw new BusinessException("已過帳傳票之原始憑證不可直接刪除（內控保全）。"
                        + "如需銷毀，請由會計師（CHECKER）填寫理由並經保存年限核准後處理。");
            }
            deleteAttachmentRow(conn, attachmentId, voucherId, fileName, path, normOp);
        } catch (BusinessException e) {
            throw e;
        } catch (SQLException e) {
            throw new BusinessException("刪除附件失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 核准銷毀附件（已過帳傳票專用；草稿傳票亦可走此路徑，但須 CHECKER＋理由）。
     * 閘門：核准人須為 CHECKER、理由非空；若傳票已過帳，另須通過
     * RetentionPolicyService 閘門（保存年限屆滿且未了結＝否），否則拒絕。
     * 通過後寫入 destruction_log（經 RetentionPolicyService）與 ATTACH_DELETE 審計日誌，
     * 再刪除資料列與檔案。
     */
    public void deleteAttachment(long attachmentId, String operator, String reason) {
        String normOp = OperatorRole.normalize(operator);
        OperatorRole role = OperatorRole.resolve(normOp);
        if (role != OperatorRole.CHECKER) {
            throw new BusinessException("附件核准銷毀僅限會計師（審核人，CHECKER）");
        }
        if (reason == null || reason.isBlank()) {
            throw new BusinessException("銷毀附件必須填寫原因");
        }
        try (Connection conn = DbManager.get()) {
            ensureTable(conn);
            long voucherId;
            String path;
            String fileName;
            String status;
            String voucherDate;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT a.voucher_id, a.stored_path, a.file_name, v.status, v.voucher_date "
                    + "FROM voucher_attachments a JOIN vouchers v ON v.id = a.voucher_id WHERE a.id = ?")) {
                ps.setLong(1, attachmentId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new BusinessException("找不到附件 ID: " + attachmentId);
                    }
                    voucherId = rs.getLong(1);
                    path = rs.getString(2);
                    fileName = rs.getString(3);
                    status = rs.getString(4);
                    voucherDate = rs.getString(5);
                }
            }
            if ("POSTED".equalsIgnoreCase(status)) {
                // 保留連動：附件不得早於其傳票保存年限屆滿前銷毀。
                // recordDestructionApproval 內含完整閘門（CHECKER＋理由＋年限＋未了結），
                // 未通過時拋錯並寫 DESTROY_DENIED，不另行預檢以免重複。
                int fiscalYear = Integer.parseInt(voucherDate.substring(0, 4));
                boolean unsettled = retentionService.isUnsettled("VOUCHER", String.valueOf(voucherId));
                retentionService.recordDestructionApproval("VOUCHER",
                        "voucher:" + voucherId + "/attachment:" + attachmentId,
                        reason.trim(), normOp, fiscalYear, LocalDate.now(), unsettled);
            }
            deleteAttachmentRow(conn, attachmentId, voucherId, fileName, path, normOp);
        } catch (BusinessException e) {
            throw e;
        } catch (SQLException e) {
            throw new BusinessException("刪除附件失敗: " + e.getMessage(), e);
        }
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
            try { Files.deleteIfExists(Paths.get(path)); } catch (IOException ignored) {}
        }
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
