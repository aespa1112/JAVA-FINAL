package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AuditDao;
import com.ledger.dao.CustodyDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.OperatorRole;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 保存期限屆滿後實際銷毀（J 批，schema v13）。
 *
 * <p>法源（僅引用已驗證條文）：商業會計法第 38 條 — 會計憑證保存
 * 5 年、會計帳簿及財務報表保存 10 年，自年度決算程序辦理終了之日
 * 起算，未了結事項除外。本服務銷毀範圍僅原始憑證附件檔案與另行
 * 保管索引對應關係（憑證類，5 年）；傳票列與分錄列（帳冊本體）
 * 保留不動，試算表與報表歷史不受影響。</p>
 *
 * <p>流程（雙人核准狀態機）：</p>
 * <ol>
 *   <li><b>申請</b>（CHECKER）：指定會計年度與理由，系統先驗證保存
 *       閘門（屆滿、已登記實際決算完成日、無未了結事項），再將該
 *       年度未銷毀附件（ACTIVE／VOID）與有效保管索引（ACTIVE）快照
 *       為批次項目（附件識別、銷毀前雜湊、保管編號），狀態 REQUESTED。
 *       同一附件／保管列同時只能存在於一個未結批次（partial unique
 *       index＋程式預檢）。</li>
 *   <li><b>核准</b>（另一位 CHECKER，申請≠核准）：重新驗證閘門與
 *       清單未變動（申請後新增附件／保管更正使清單不一致即拒絕，
 *       須取消批次後重新申請），狀態 APPROVED。系統僅一位 CHECKER
 *       時無法完成核准，須另建第二位 CHECKER 帳號，不開後門。</li>
 *   <li><b>執行</b>（CHECKER，可為申請人或核准人）：再次驗證閘門與
 *       清單，先走既有加密備份路徑自動備份（備份失敗中止、不銷毀
 *       任何項目），備份後再驗證一次閘門，才逐項執行：附件檔案
 *       覆寫（fsync）後刪除、紀錄列標記 DESTROYED 保留追溯（不物理
 *       刪列）；保管列標記 DESTROYED。逐項結果如實標記，單項失敗
 *       （檔案為目錄／符號連結、雜湊與申請快照不符等）不假裝成功，
 *       批次狀態 PARTIALLY_EXECUTED，重跑僅處理未銷毀項（每次重跑
 *       重新備份）。全部完成狀態 EXECUTED，重跑冪等回傳既有結果。</li>
 *   <li><b>銷毀證明</b>：每次執行寫入一筆不可變證明（批次、年度、
 *       申請／核准／執行人、時間、執行前備份路徑與雜湊、逐項識別與
 *       銷毀前雜湊／保管編號／結果明細、雜湊鏈），trigger 禁止
 *       UPDATE／DELETE；審計日誌同步記錄申請／核准／執行／拒絕。</li>
 * </ol>
 *
 * <p>檔案覆寫刪除降低殘留可讀性，但 SSD 磨損均衡與檔案系統日誌使
 * 覆寫不保證物理抹除（文件已披露）。外部未了結事項（訴訟、稅務
 * 查核等）無系統內狀態可查，須由申請／核准 CHECKER 人工確認。
 * 本系統為教學／內部記帳定位，總判定不變。</p>
 */
public class DestructionExecutionService {

    public static final String STATUS_REQUESTED = "REQUESTED";
    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_EXECUTED = "EXECUTED";
    public static final String STATUS_PARTIALLY_EXECUTED = "PARTIALLY_EXECUTED";
    public static final String STATUS_CANCELLED = "CANCELLED";

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Object DESTRUCTION_LOCK = new Object();
    private static final SecureRandom RANDOM = new SecureRandom();

    /** 銷毀批次一列。 */
    public record DestructionBatch(String id, int fiscalYear, String reason,
                                   String requestedBy, String requestedAt, String status,
                                   String approvedBy, String approvedAt,
                                   String executedBy, String executedAt,
                                   String backupPath, String backupSha256) {}

    /** 銷毀批次項目一列（申請當下快照；status PENDING／DESTROYED／FAILED／CANCELLED）。 */
    public record DestructionItem(long id, String batchId, String itemKey, String itemType,
                                  Long attachmentId, Long custodyId, Long voucherId,
                                  String voucherDate, String custodyNo, String fileName,
                                  String storedPath, String sha256Hex, String status,
                                  String errorMessage, String destroyedAt) {}

    /** 銷毀證明一列（每次執行一筆，不可變）。 */
    public record DestructionCertificate(long id, String batchId, int fiscalYear,
                                         String requestedBy, String approvedBy,
                                         String executedBy, String executedAt,
                                         String backupPath, String backupSha256,
                                         String resultStatus, int destroyedCount,
                                         int failedCount, String details,
                                         String prevHash, String hash) {}

    /** 執行結果（本次執行銷毀／失敗數與批次最終狀態；冪等重跑 destroyedThisRun=0）。 */
    public record ExecutionResult(String batchId, String status, int destroyedThisRun,
                                  int failedCount, int totalDestroyed, Path backupPath,
                                  Long certificateId, List<DestructionItem> items) {}

    private final AuditDao auditDao;
    private final RetentionPolicyService retentionService;
    private final BackupService backupService;
    private final CustodyDao custodyDao;

    public DestructionExecutionService() {
        this(new AuditDao(), new RetentionPolicyService(), new BackupService(), new CustodyDao());
    }

    public DestructionExecutionService(AuditDao auditDao, RetentionPolicyService retentionService,
                                       BackupService backupService, CustodyDao custodyDao) {
        this.auditDao = auditDao;
        this.retentionService = retentionService;
        this.backupService = backupService;
        this.custodyDao = custodyDao;
    }

    private void ensureTables(Connection conn) throws SQLException {
        DbManager.migrateToV13(conn);
        retentionService.ensureTables(conn);
    }

    private static String requireChecker(String operator, String action) {
        String norm = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(norm, OperatorRole.CHECKER);
        return norm;
    }

    private static String now() {
        return LocalDateTime.now().format(TS_FMT);
    }

    // ---------- 範圍清單 ----------

    /**
     * 預覽某年度銷毀範圍清單（申請前呈現）：先驗證保存閘門，再列出
     * 該年度未銷毀附件與有效保管索引。僅 CHECKER。
     */
    public List<DestructionItem> previewDestructionScope(int fiscalYear, String operator) {
        String norm = requireChecker(operator, "預覽銷毀清單");
        synchronized (DESTRUCTION_LOCK) {
            try (Connection conn = DbManager.get()) {
                ensureTables(conn);
                try {
                    retentionService.requireDestructionGateForYear(conn, fiscalYear, LocalDate.now());
                } catch (BusinessException e) {
                    retentionService.logDestructionDenied("VOUCHER",
                            "fiscalYear:" + fiscalYear, norm, e.getMessage());
                    throw e;
                }
                return loadScope(conn, fiscalYear);
            } catch (BusinessException e) {
                throw e;
            } catch (SQLException e) {
                throw new BusinessException("預覽銷毀清單失敗: " + e.getMessage(), e);
            }
        }
    }

    /**
     * 載入年度銷毀範圍：附件（傳票日期屬該年度、附件未銷毀、傳票
     * POSTED／VOID）＋有效保管索引（對應傳票或附件屬該年度）。
     * 保管列同時連結跨年度傳票／附件時拒絕（須先更正對應關係），
     * 避免未屆滿年度的對應關係被一併銷毀。
     */
    private List<DestructionItem> loadScope(Connection conn, int fiscalYear) throws SQLException {
        List<DestructionItem> items = new ArrayList<>();
        String attachSql = "SELECT a.id, a.voucher_id, a.file_name, a.stored_path, a.sha256_hex, "
                + "v.voucher_date FROM voucher_attachments a "
                + "JOIN vouchers v ON v.id = a.voucher_id "
                + "WHERE substr(v.voucher_date, 1, 4) = ? AND a.status <> 'DESTROYED' "
                + "AND v.status IN ('POSTED', 'VOID') ORDER BY a.id";
        try (PreparedStatement ps = conn.prepareStatement(attachSql)) {
            ps.setString(1, String.valueOf(fiscalYear));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long attachmentId = rs.getLong("id");
                    String storedPath = rs.getString("stored_path");
                    String sha = rs.getString("sha256_hex");
                    if (sha == null || sha.isBlank()) {
                        sha = computeFileHashIfRegular(storedPath);
                    }
                    items.add(new DestructionItem(0, null, "A:" + attachmentId, "ATTACHMENT",
                            attachmentId, null, rs.getLong("voucher_id"),
                            rs.getString("voucher_date"), null, rs.getString("file_name"),
                            storedPath, sha, "PENDING", null, null));
                }
            }
        }
        String custodySql = "SELECT c.id, c.voucher_id, c.attachment_id, c.custody_no, "
                + "v.voucher_date AS voucher_date, av.voucher_date AS attach_voucher_date "
                + "FROM custody_records c "
                + "LEFT JOIN vouchers v ON v.id = c.voucher_id "
                + "LEFT JOIN voucher_attachments a ON a.id = c.attachment_id "
                + "LEFT JOIN vouchers av ON av.id = a.voucher_id "
                + "WHERE c.status = 'ACTIVE' AND ("
                + "substr(v.voucher_date, 1, 4) = ? OR substr(av.voucher_date, 1, 4) = ?) "
                + "ORDER BY c.id";
        try (PreparedStatement ps = conn.prepareStatement(custodySql)) {
            ps.setString(1, String.valueOf(fiscalYear));
            ps.setString(2, String.valueOf(fiscalYear));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String voucherDate = rs.getString("voucher_date");
                    String attachVoucherDate = rs.getString("attach_voucher_date");
                    if ((voucherDate != null && !voucherDate.startsWith(String.valueOf(fiscalYear)))
                            || (attachVoucherDate != null
                                    && !attachVoucherDate.startsWith(String.valueOf(fiscalYear)))) {
                        throw new BusinessException("保管紀錄 ID " + rs.getLong("id")
                                + "（編號 " + rs.getString("custody_no")
                                + "）同時連結跨年度傳票／附件，拒絕納入 " + fiscalYear
                                + " 年度銷毀批次，請先更正對應關係");
                    }
                    long custodyId = rs.getLong("id");
                    long attachVal = rs.getLong("attachment_id");
                    Long attachmentId = rs.wasNull() ? null : attachVal;
                    long voucherVal = rs.getLong("voucher_id");
                    Long voucherId = rs.wasNull() ? null : voucherVal;
                    items.add(new DestructionItem(0, null, "C:" + custodyId, "CUSTODY",
                            attachmentId, custodyId, voucherId,
                            voucherDate != null ? voucherDate : attachVoucherDate,
                            rs.getString("custody_no"), null, null, null,
                            "PENDING", null, null));
                }
            }
        }
        return items;
    }

    private static String computeFileHashIfRegular(String storedPath) {
        if (storedPath == null) {
            return null;
        }
        Path path = Paths.get(storedPath);
        if (Files.isSymbolicLink(path)
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            return AttachmentService.sha256Hex(path);
        } catch (IOException e) {
            return null;
        }
    }

    // ---------- 申請 ----------

    /**
     * 提出銷毀申請（CHECKER）：驗證閘門、快照清單、建立 REQUESTED
     * 批次。清單為空或項目已在其他未結批次中即拒絕並寫 DESTROY_DENIED。
     */
    public DestructionBatch requestDestruction(int fiscalYear, String reason, String operator) {
        String norm = requireChecker(operator, "申請銷毀");
        if (reason == null || reason.isBlank()) {
            throw new BusinessException("銷毀申請必須填寫原因");
        }
        synchronized (DESTRUCTION_LOCK) {
            try (Connection conn = DbManager.get()) {
                ensureTables(conn);
                boolean originAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    retentionService.requireDestructionGateForYear(conn, fiscalYear, LocalDate.now());
                    List<DestructionItem> scope = loadScope(conn, fiscalYear);
                    if (scope.isEmpty()) {
                        throw new BusinessException("會計年度 " + fiscalYear
                                + " 無可銷毀之附件或保管索引（清單為空），不建立銷毀批次");
                    }
                    assertNoOpenOverlap(conn, scope);
                    String batchId = newBatchId(conn, fiscalYear);
                    String requestedAt = now();
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO destruction_batches (id, fiscal_year, reason, "
                            + "requested_by, requested_at, status) VALUES (?,?,?,?,?,?)")) {
                        ps.setString(1, batchId);
                        ps.setInt(2, fiscalYear);
                        ps.setString(3, reason.trim());
                        ps.setString(4, norm);
                        ps.setString(5, requestedAt);
                        ps.setString(6, STATUS_REQUESTED);
                        ps.executeUpdate();
                    }
                    for (DestructionItem item : scope) {
                        insertItem(conn, batchId, item);
                    }
                    auditDao.log(conn, "DESTROY_REQUEST", "destruction_batches", null, norm,
                            null, "batchId=" + batchId + "; fiscalYear=" + fiscalYear
                                    + "; items=" + scope.size() + "; reason=" + reason.trim());
                    conn.commit();
                    return getBatch(conn, batchId);
                } catch (Exception e) {
                    conn.rollback();
                    if (e instanceof BusinessException be) {
                        retentionService.logDestructionDenied("VOUCHER",
                                "fiscalYear:" + fiscalYear, norm, be.getMessage());
                        throw be;
                    }
                    throw new BusinessException("提出銷毀申請失敗: " + e.getMessage(), e);
                } finally {
                    conn.setAutoCommit(originAutoCommit);
                }
            } catch (BusinessException e) {
                throw e;
            } catch (SQLException e) {
                throw new BusinessException("提出銷毀申請失敗: " + e.getMessage(), e);
            }
        }
    }

    private String newBatchId(Connection conn, int fiscalYear) throws SQLException {
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        for (int attempt = 0; attempt < 20; attempt++) {
            String candidate = "DST-" + fiscalYear + "-" + stamp + "-"
                    + String.format("%04x", RANDOM.nextInt(0x10000));
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT 1 FROM destruction_batches WHERE id = ?")) {
                ps.setString(1, candidate);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return candidate;
                    }
                }
            }
        }
        throw new BusinessException("無法產生不重複的銷毀批次編號，請稍後再試");
    }

    private void insertItem(Connection conn, String batchId, DestructionItem item) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO destruction_batch_items (batch_id, item_key, item_type, "
                + "attachment_id, custody_id, voucher_id, voucher_date, custody_no, "
                + "file_name, stored_path, sha256_hex, status) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, batchId);
            ps.setString(2, item.itemKey());
            ps.setString(3, item.itemType());
            setNullableLong(ps, 4, item.attachmentId());
            setNullableLong(ps, 5, item.custodyId());
            setNullableLong(ps, 6, item.voucherId());
            ps.setString(7, item.voucherDate());
            ps.setString(8, item.custodyNo());
            ps.setString(9, item.fileName());
            ps.setString(10, item.storedPath());
            ps.setString(11, item.sha256Hex());
            ps.setString(12, "PENDING");
            ps.executeUpdate();
        }
    }

    private void assertNoOpenOverlap(Connection conn, List<DestructionItem> scope) throws SQLException {
        for (DestructionItem item : scope) {
            String sql = "ATTACHMENT".equals(item.itemType())
                    ? "SELECT batch_id FROM destruction_batch_items WHERE attachment_id = ? "
                            + "AND status IN ('PENDING', 'FAILED')"
                    : "SELECT batch_id FROM destruction_batch_items WHERE custody_id = ? "
                            + "AND status IN ('PENDING', 'FAILED')";
            long targetId = "ATTACHMENT".equals(item.itemType())
                    ? item.attachmentId() : item.custodyId();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, targetId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        throw new BusinessException("銷毀項目 " + item.itemKey()
                                + " 已在未結銷毀批次 [" + rs.getString(1)
                                + "] 中，禁止重複申請；請先完成或取消該批次");
                    }
                }
            }
        }
    }

    // ---------- 核准／取消 ----------

    /**
     * 核准銷毀批次（另一位 CHECKER，申請≠核准）：重新驗證閘門與
     * 清單未變動後狀態轉 APPROVED。
     */
    public DestructionBatch approveDestruction(String batchId, String operator) {
        String norm = requireChecker(operator, "核准銷毀");
        synchronized (DESTRUCTION_LOCK) {
            try (Connection conn = DbManager.get()) {
                ensureTables(conn);
                boolean originAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    DestructionBatch batch = getBatch(conn, batchId);
                    if (!STATUS_REQUESTED.equals(batch.status())) {
                        throw new BusinessException("銷毀批次 [" + batchId + "] 狀態為 "
                                + batch.status() + "，僅 REQUESTED 批次可核准");
                    }
                    if (norm.equals(batch.requestedBy())) {
                        throw new BusinessException("雙人核准：銷毀申請人（" + batch.requestedBy()
                                + "）不得核准自己的申請，須由另一位 CHECKER 核准");
                    }
                    retentionService.requireDestructionGateForYear(
                            conn, batch.fiscalYear(), LocalDate.now());
                    assertScopeUnchanged(conn, batch);
                    String approvedAt = now();
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE destruction_batches SET status = ?, approved_by = ?, "
                            + "approved_at = ? WHERE id = ? AND status = ?")) {
                        ps.setString(1, STATUS_APPROVED);
                        ps.setString(2, norm);
                        ps.setString(3, approvedAt);
                        ps.setString(4, batchId);
                        ps.setString(5, STATUS_REQUESTED);
                        if (ps.executeUpdate() != 1) {
                            throw new BusinessException("銷毀批次 [" + batchId + "] 狀態已變更，核准中止");
                        }
                    }
                    auditDao.log(conn, "DESTROY_BATCH_APPROVE", "destruction_batches", null, norm,
                            "batchId=" + batchId + "; requestedBy=" + batch.requestedBy(),
                            "batchId=" + batchId + "; fiscalYear=" + batch.fiscalYear()
                                    + "; approvedBy=" + norm + "; closingBasis=REGISTERED");
                    conn.commit();
                    return getBatch(conn, batchId);
                } catch (Exception e) {
                    conn.rollback();
                    if (e instanceof BusinessException be) {
                        retentionService.logDestructionDenied("VOUCHER",
                                "batchId=" + batchId, norm, be.getMessage());
                        throw be;
                    }
                    throw new BusinessException("核准銷毀批次失敗: " + e.getMessage(), e);
                } finally {
                    conn.setAutoCommit(originAutoCommit);
                }
            } catch (BusinessException e) {
                throw e;
            } catch (SQLException e) {
                throw new BusinessException("核准銷毀批次失敗: " + e.getMessage(), e);
            }
        }
    }

    /**
     * 取消未完成銷毀批次（申請人或核准人，CHECKER，理由必填）：
     * 未銷毀項目標記 CANCELLED 釋放重複申請限制；已銷毀項目與證明
     * 紀錄保留。EXECUTED／CANCELLED 批次不可取消。
     */
    public DestructionBatch cancelDestruction(String batchId, String reason, String operator) {
        String norm = requireChecker(operator, "取消銷毀批次");
        if (reason == null || reason.isBlank()) {
            throw new BusinessException("取消銷毀批次必須填寫原因");
        }
        synchronized (DESTRUCTION_LOCK) {
            try (Connection conn = DbManager.get()) {
                ensureTables(conn);
                boolean originAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    DestructionBatch batch = getBatch(conn, batchId);
                    if (STATUS_EXECUTED.equals(batch.status())
                            || STATUS_CANCELLED.equals(batch.status())) {
                        throw new BusinessException("銷毀批次 [" + batchId + "] 狀態為 "
                                + batch.status() + "，不可取消");
                    }
                    if (!norm.equals(batch.requestedBy()) && !norm.equals(batch.approvedBy())) {
                        throw new BusinessException("僅銷毀申請人或核准人可取消批次 [" + batchId + "]");
                    }
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE destruction_batch_items SET status = 'CANCELLED', "
                            + "error_message = ? WHERE batch_id = ? "
                            + "AND status IN ('PENDING', 'FAILED')")) {
                        ps.setString(1, "批次取消：" + reason.trim());
                        ps.setString(2, batchId);
                        ps.executeUpdate();
                    }
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE destruction_batches SET status = ? WHERE id = ?")) {
                        ps.setString(1, STATUS_CANCELLED);
                        ps.setString(2, batchId);
                        ps.executeUpdate();
                    }
                    auditDao.log(conn, "DESTROY_BATCH_CANCEL", "destruction_batches", null, norm,
                            "batchId=" + batchId + "; status=" + batch.status(),
                            "batchId=" + batchId + "; reason=" + reason.trim());
                    conn.commit();
                    return getBatch(conn, batchId);
                } catch (Exception e) {
                    conn.rollback();
                    if (e instanceof BusinessException be) {
                        throw be;
                    }
                    throw new BusinessException("取消銷毀批次失敗: " + e.getMessage(), e);
                } finally {
                    conn.setAutoCommit(originAutoCommit);
                }
            } catch (BusinessException e) {
                throw e;
            } catch (SQLException e) {
                throw new BusinessException("取消銷毀批次失敗: " + e.getMessage(), e);
            }
        }
    }

    /**
     * 清單未變動檢查：目前年度範圍（未銷毀附件＋有效保管）須與批次
     * 未銷毀項目集合一致。申請後新增附件、保管作廢更正（新列取代）
     * 等使集合不一致時拒絕，須取消批次後重新申請，避免核准清單外
     * 的資料被銷毀或核准項目被默默略過。
     */
    private void assertScopeUnchanged(Connection conn, DestructionBatch batch) throws SQLException {
        Set<String> current = new TreeSet<>();
        for (DestructionItem item : loadScope(conn, batch.fiscalYear())) {
            current.add(item.itemKey());
        }
        Set<String> open = new TreeSet<>();
        for (DestructionItem item : listItems(conn, batch.id())) {
            if ("PENDING".equals(item.status()) || "FAILED".equals(item.status())) {
                open.add(item.itemKey());
            }
        }
        if (!current.equals(open)) {
            Set<String> added = new TreeSet<>(current);
            added.removeAll(open);
            Set<String> removed = new TreeSet<>(open);
            removed.removeAll(current);
            throw new BusinessException("銷毀清單已變動，拒絕繼續：批次 [" + batch.id()
                    + "] 申請後新增項目 " + added + "、消失項目 " + removed
                    + "；請取消本批次後重新申請，確保核准清單與實際銷毀一致");
        }
    }

    // ---------- 執行 ----------

    /**
     * 執行已核准銷毀批次（CHECKER）：閘門與清單驗證 → 執行前自動
     * 加密備份（失敗中止）→ 再次驗證 → 逐項銷毀 → 銷毀證明。
     * PARTIALLY_EXECUTED 批次重跑僅處理未銷毀項並重新備份；
     * EXECUTED 批次重跑冪等回傳既有結果（不備份、不新增證明）。
     *
     * @param dbFile    目前帳套檔（須與 DbManager 目前帳套一致，
     *                  避免備份內容與檔名不一致）
     * @param backupDir 執行前備份目錄（走 BackupService 加密備份路徑）
     */
    public ExecutionResult executeDestruction(String batchId, String operator,
                                              Path dbFile, Path backupDir) {
        String norm = requireChecker(operator, "執行銷毀");
        if (dbFile == null || backupDir == null) {
            throw new BusinessException("執行銷毀須指定目前帳套檔與執行前備份目錄");
        }
        synchronized (DESTRUCTION_LOCK) {
            DestructionBatch batch;
            try (Connection conn = DbManager.get()) {
                ensureTables(conn);
                batch = getBatch(conn, batchId);
                if (STATUS_EXECUTED.equals(batch.status())) {
                    List<DestructionItem> items = listItems(conn, batchId);
                    int totalDestroyed = (int) items.stream()
                            .filter(i -> "DESTROYED".equals(i.status())).count();
                    Long certId = latestCertificateId(conn, batchId);
                    return new ExecutionResult(batchId, STATUS_EXECUTED, 0, 0,
                            totalDestroyed,
                            batch.backupPath() == null ? null : Paths.get(batch.backupPath()),
                            certId, items);
                }
                if (!STATUS_APPROVED.equals(batch.status())
                        && !STATUS_PARTIALLY_EXECUTED.equals(batch.status())) {
                    throw new BusinessException("銷毀批次 [" + batchId + "] 狀態為 "
                            + batch.status() + "，僅 APPROVED／PARTIALLY_EXECUTED 批次可執行");
                }
                try {
                    retentionService.requireDestructionGateForYear(
                            conn, batch.fiscalYear(), LocalDate.now());
                    assertScopeUnchanged(conn, batch);
                } catch (BusinessException e) {
                    retentionService.logDestructionDenied("VOUCHER",
                            "batchId=" + batchId, norm, e.getMessage());
                    throw e;
                }
            } catch (BusinessException e) {
                throw e;
            } catch (SQLException e) {
                throw new BusinessException("執行銷毀前檢查失敗: " + e.getMessage(), e);
            }

            Path currentDb = Paths.get(DbManager.getCurrentDbPath())
                    .toAbsolutePath().normalize();
            if (!dbFile.toAbsolutePath().normalize().equals(currentDb)) {
                String msg = "執行前備份來源須為目前帳套（" + currentDb
                        + "），實際指定：" + dbFile.toAbsolutePath().normalize();
                retentionService.logDestructionDenied("VOUCHER", "batchId=" + batchId, norm, msg);
                throw new BusinessException(msg);
            }

            Path backupPath;
            String backupSha;
            try {
                backupPath = backupService.backup(dbFile, backupDir, norm);
                backupSha = AttachmentService.sha256Hex(backupPath);
            } catch (IOException | RuntimeException e) {
                String msg = "執行前自動備份失敗，中止銷毀（未銷毀任何項目）: " + e.getMessage();
                retentionService.logDestructionDenied("VOUCHER", "batchId=" + batchId, norm, msg);
                throw new BusinessException(msg, e);
            }

            try (Connection conn = DbManager.get()) {
                ensureTables(conn);
                boolean originAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE destruction_batches SET backup_path = ?, backup_sha256 = ? "
                            + "WHERE id = ?")) {
                        ps.setString(1, backupPath.toString());
                        ps.setString(2, backupSha);
                        ps.setString(3, batchId);
                        ps.executeUpdate();
                    }
                    auditDao.log(conn, "DESTROY_PRE_BACKUP", "destruction_batches", null, norm,
                            null, "batchId=" + batchId + "; backup=" + backupPath
                                    + "; sha256=" + backupSha);
                    conn.commit();
                } catch (Exception e) {
                    conn.rollback();
                    throw e;
                } finally {
                    conn.setAutoCommit(originAutoCommit);
                }
                // 備份後再次驗證閘門與清單（備份期間條件變化仍須擋下）
                DestructionBatch refreshed = getBatch(conn, batchId);
                try {
                    retentionService.requireDestructionGateForYear(
                            conn, refreshed.fiscalYear(), LocalDate.now());
                    assertScopeUnchanged(conn, refreshed);
                } catch (BusinessException e) {
                    retentionService.logDestructionDenied("VOUCHER",
                            "batchId=" + batchId, norm, e.getMessage());
                    throw e;
                }
                batch = refreshed;
            } catch (BusinessException e) {
                throw e;
            } catch (SQLException e) {
                throw new BusinessException("記錄執行前備份失敗: " + e.getMessage(), e);
            }

            return executeItems(batch, norm, backupPath, backupSha);
        }
    }

    private ExecutionResult executeItems(DestructionBatch batch, String norm,
                                         Path backupPath, String backupSha) {
        List<DestructionItem> openItems;
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            openItems = listItems(conn, batch.id()).stream()
                    .filter(i -> "PENDING".equals(i.status()) || "FAILED".equals(i.status()))
                    .toList();
        } catch (SQLException e) {
            throw new BusinessException("讀取銷毀項目失敗: " + e.getMessage(), e);
        }

        int destroyedThisRun = 0;
        Map<Long, Boolean> attachmentDestroyed = new LinkedHashMap<>();
        // 先附件、後保管：保管對應在附件檔案銷毀成功後才標記
        List<DestructionItem> ordered = new ArrayList<>(openItems);
        ordered.sort((a, b) -> {
            int byType = a.itemType().compareTo(b.itemType());
            return byType != 0 ? byType : Long.compare(a.id(), b.id());
        });
        for (DestructionItem item : ordered) {
            String error = null;
            try {
                if ("ATTACHMENT".equals(item.itemType())) {
                    destroyAttachmentItem(batch, item, norm);
                    attachmentDestroyed.put(item.attachmentId(), Boolean.TRUE);
                } else {
                    if (item.attachmentId() != null
                            && attachmentDestroyed.containsKey(item.attachmentId())
                            && !attachmentDestroyed.get(item.attachmentId())) {
                        throw new BusinessException("對應附件銷毀未成功，保管索引暫不標記銷毀");
                    }
                    destroyCustodyItem(batch, item, norm);
                }
                destroyedThisRun++;
            } catch (Exception e) {
                error = e.getMessage() == null ? e.toString() : e.getMessage();
                if ("ATTACHMENT".equals(item.itemType())) {
                    attachmentDestroyed.put(item.attachmentId(), Boolean.FALSE);
                }
                markItemFailed(item.id(), error);
            }
        }

        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                List<DestructionItem> allItems = listItems(conn, batch.id());
                int failed = (int) allItems.stream()
                        .filter(i -> "FAILED".equals(i.status())
                                || "PENDING".equals(i.status())).count();
                int totalDestroyed = (int) allItems.stream()
                        .filter(i -> "DESTROYED".equals(i.status())).count();
                String resultStatus = failed == 0 ? STATUS_EXECUTED : STATUS_PARTIALLY_EXECUTED;
                String executedAt = now();
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE destruction_batches SET status = ?, executed_by = ?, "
                        + "executed_at = ?, backup_path = ?, backup_sha256 = ? WHERE id = ?")) {
                    ps.setString(1, resultStatus);
                    ps.setString(2, norm);
                    ps.setString(3, executedAt);
                    ps.setString(4, backupPath.toString());
                    ps.setString(5, backupSha);
                    ps.setString(6, batch.id());
                    ps.executeUpdate();
                }
                long certificateId = insertCertificate(conn, batch, norm, executedAt,
                        backupPath, backupSha, resultStatus,
                        destroyedThisRun, failed, allItems);
                auditDao.log(conn,
                        STATUS_EXECUTED.equals(resultStatus) ? "DESTROY_EXECUTE" : "DESTROY_PARTIAL",
                        "destruction_batches", certificateId, norm,
                        "batchId=" + batch.id() + "; status=" + batch.status(),
                        "batchId=" + batch.id() + "; fiscalYear=" + batch.fiscalYear()
                                + "; requestedBy=" + batch.requestedBy()
                                + "; approvedBy=" + batch.approvedBy()
                                + "; executedBy=" + norm
                                + "; destroyedThisRun=" + destroyedThisRun
                                + "; failed=" + failed
                                + "; backup=" + backupPath
                                + "; certificateId=" + certificateId);
                conn.commit();
                return new ExecutionResult(batch.id(), resultStatus, destroyedThisRun,
                        failed, totalDestroyed, backupPath, certificateId, allItems);
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof BusinessException be) {
                    throw be;
                }
                throw new BusinessException("寫入銷毀結果／證明失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (BusinessException e) {
            throw e;
        } catch (SQLException e) {
            throw new BusinessException("寫入銷毀結果／證明失敗: " + e.getMessage(), e);
        }
    }

    private void destroyAttachmentItem(DestructionBatch batch, DestructionItem item,
                                       String norm) throws Exception {
        String currentStatus;
        String currentPath;
        String currentSha;
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT status, stored_path, sha256_hex FROM voucher_attachments WHERE id = ?")) {
                ps.setLong(1, item.attachmentId());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new BusinessException("附件紀錄不存在（ID: " + item.attachmentId() + "）");
                    }
                    currentStatus = rs.getString(1);
                    currentPath = rs.getString(2);
                    currentSha = rs.getString(3);
                }
            }
        }
        if ("DESTROYED".equalsIgnoreCase(currentStatus)) {
            markItemDestroyed(item.id());
            return;
        }
        if (currentPath == null || !currentPath.equals(item.storedPath())) {
            throw new BusinessException("附件儲存路徑與申請快照不一致（快照：" + item.storedPath()
                    + "，現行：" + currentPath + "），拒絕銷毀");
        }
        if (item.sha256Hex() != null && currentSha != null
                && !item.sha256Hex().equalsIgnoreCase(currentSha)) {
            throw new BusinessException("附件雜湊紀錄與申請快照不一致，拒絕銷毀");
        }
        Path path = Paths.get(currentPath);
        boolean alreadyMissing = !Files.exists(path, LinkOption.NOFOLLOW_LINKS);
        if (!alreadyMissing) {
            if (Files.isSymbolicLink(path)
                    || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new BusinessException("附件檔案非一般檔案或為符號連結，拒絕銷毀: " + path);
            }
            if (item.sha256Hex() != null) {
                String actual = AttachmentService.sha256Hex(path);
                if (!item.sha256Hex().equalsIgnoreCase(actual)) {
                    throw new BusinessException("附件檔案雜湊與申請快照不符（疑似竄改或更換），拒絕銷毀");
                }
            }
            AttachmentService.secureOverwriteDelete(path);
        }
        String destroyedAt = now();
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                int updated;
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE voucher_attachments SET status = 'DESTROYED', destroyed_at = ?, "
                        + "destroyed_by = ?, destruction_batch_id = ? "
                        + "WHERE id = ? AND status <> 'DESTROYED'")) {
                    ps.setString(1, destroyedAt);
                    ps.setString(2, norm);
                    ps.setString(3, batch.id());
                    ps.setLong(4, item.attachmentId());
                    updated = ps.executeUpdate();
                }
                if (updated != 1) {
                    throw new BusinessException("附件狀態已變更，標記銷毀中止（ID: "
                            + item.attachmentId() + "）");
                }
                updateItemDestroyed(conn, item.id(), destroyedAt,
                        alreadyMissing ? "檔案於執行前已不存在，僅標記銷毀" : null);
                upsertDestructionLog(conn, batch, item, norm);
                auditDao.log(conn, "ATTACH_DESTROY", "voucher_attachments",
                        item.attachmentId(), norm,
                        "voucherId=" + item.voucherId() + "; file=" + item.fileName()
                                + "; sha256=" + item.sha256Hex(),
                        "status=DESTROYED; batchId=" + batch.id()
                                + (alreadyMissing ? "; fileAlreadyMissing=true" : ""));
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    private void destroyCustodyItem(DestructionBatch batch, DestructionItem item,
                                    String norm) throws Exception {
        String destroyedAt = now();
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                var current = custodyDao.findById(conn, item.custodyId())
                        .orElseThrow(() -> new BusinessException(
                                "保管紀錄不存在（ID: " + item.custodyId() + "）"));
                if (current.isDestroyed()) {
                    updateItemDestroyed(conn, item.id(), destroyedAt, null);
                    conn.commit();
                    return;
                }
                if (!current.isActive()) {
                    throw new BusinessException("保管紀錄狀態已變更為 " + current.status()
                            + "（編號 " + current.custodyNo() + "），拒絕標記銷毀");
                }
                int updated = custodyDao.markDestroyed(conn, item.custodyId(),
                        destroyedAt, norm, batch.id());
                if (updated != 1) {
                    throw new BusinessException("保管紀錄狀態已變更，標記銷毀中止（ID: "
                            + item.custodyId() + "）");
                }
                updateItemDestroyed(conn, item.id(), destroyedAt, null);
                auditDao.log(conn, "CUSTODY_DESTROY", "custody_records",
                        item.custodyId(), norm,
                        "custodyNo=" + item.custodyNo() + "; status=ACTIVE",
                        "status=DESTROYED; batchId=" + batch.id());
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    private void updateItemDestroyed(Connection conn, long itemId,
                                     String destroyedAt, String note) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE destruction_batch_items SET status = 'DESTROYED', "
                + "destroyed_at = ?, error_message = ? WHERE id = ?")) {
            ps.setString(1, destroyedAt);
            ps.setString(2, note);
            ps.setLong(3, itemId);
            ps.executeUpdate();
        }
    }

    private void markItemDestroyed(long itemId) {
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            updateItemDestroyed(conn, itemId, now(), null);
        } catch (SQLException e) {
            throw new BusinessException("標記銷毀項目失敗: " + e.getMessage(), e);
        }
    }

    private void markItemFailed(long itemId, String error) {
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE destruction_batch_items SET status = 'FAILED', "
                    + "error_message = ? WHERE id = ?")) {
                ps.setString(1, error);
                ps.setLong(2, itemId);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            throw new BusinessException("標記銷毀項目失敗狀態失敗: " + e.getMessage(), e);
        }
    }

    /** 附件銷毀同步 destruction_log（既有核准紀錄更新為 EXECUTED，無則新增）。 */
    private void upsertDestructionLog(Connection conn, DestructionBatch batch,
                                      DestructionItem item, String norm) throws SQLException {
        retentionService.ensureTables(conn);
        String targetRef = "voucher:" + item.voucherId() + "/attachment:" + item.attachmentId();
        String closing = null;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT closing_completed_date FROM retention_closing WHERE fiscal_year = ?")) {
            ps.setInt(1, batch.fiscalYear());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    closing = rs.getString(1);
                }
            }
        }
        Long existingId = null;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM destruction_log WHERE data_type = 'VOUCHER' AND target_ref = ?")) {
            ps.setString(1, targetRef);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    existingId = rs.getLong(1);
                }
            }
        }
        if (existingId != null) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE destruction_log SET batch_id = ?, status = 'EXECUTED', "
                    + "fiscal_year = ?, retention_years = 5, record_date = ?, "
                    + "closing_completion_date = ? WHERE id = ?")) {
                ps.setString(1, batch.id());
                ps.setInt(2, batch.fiscalYear());
                ps.setString(3, item.voucherDate());
                ps.setString(4, closing);
                ps.setLong(5, existingId);
                ps.executeUpdate();
            }
        } else {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO destruction_log (batch_id, data_type, target_ref, "
                    + "fiscal_year, record_date, closing_completion_date, reason, "
                    + "approved_by, status, retention_years) VALUES (?,?,?,?,?,?,?,?,?,5)")) {
                ps.setString(1, batch.id());
                ps.setString(2, "VOUCHER");
                ps.setString(3, targetRef);
                ps.setInt(4, batch.fiscalYear());
                ps.setString(5, item.voucherDate());
                ps.setString(6, closing);
                ps.setString(7, batch.reason());
                ps.setString(8, batch.approvedBy());
                ps.setString(9, "EXECUTED");
                ps.executeUpdate();
            }
        }
    }

    private long insertCertificate(Connection conn, DestructionBatch batch, String norm,
                                   String executedAt, Path backupPath, String backupSha,
                                   String resultStatus, int destroyedThisRun, int failed,
                                   List<DestructionItem> allItems) throws SQLException {
        StringBuilder details = new StringBuilder();
        for (DestructionItem item : allItems) {
            if (details.length() > 0) {
                details.append('\n');
            }
            details.append("itemKey=").append(item.itemKey())
                    .append("; type=").append(item.itemType())
                    .append("; attachmentId=").append(item.attachmentId())
                    .append("; custodyId=").append(item.custodyId())
                    .append("; custodyNo=").append(item.custodyNo())
                    .append("; voucherId=").append(item.voucherId())
                    .append("; file=").append(item.fileName())
                    .append("; sha256=").append(item.sha256Hex())
                    .append("; status=").append(item.status());
            if (item.errorMessage() != null) {
                details.append("; note=").append(item.errorMessage());
            }
        }
        String prevHash = "GENESIS";
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT hash FROM destruction_certificates ORDER BY id DESC LIMIT 1")) {
            if (rs.next() && rs.getString(1) != null && !rs.getString(1).isBlank()) {
                prevHash = rs.getString(1);
            }
        }
        String canonical = prevHash + "|" + batch.id() + "|" + batch.fiscalYear()
                + "|" + batch.requestedBy() + "|" + batch.approvedBy() + "|" + norm
                + "|" + executedAt + "|" + backupPath + "|" + backupSha
                + "|" + resultStatus + "|" + destroyedThisRun + "|" + failed
                + "|" + details;
        String hash;
        try {
            hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new SQLException("銷毀證明雜湊計算失敗: " + e.getMessage(), e);
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO destruction_certificates (batch_id, fiscal_year, requested_by, "
                + "approved_by, executed_by, executed_at, backup_path, backup_sha256, "
                + "result_status, destroyed_count, failed_count, details, prev_hash, hash) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, batch.id());
            ps.setInt(2, batch.fiscalYear());
            ps.setString(3, batch.requestedBy());
            ps.setString(4, batch.approvedBy());
            ps.setString(5, norm);
            ps.setString(6, executedAt);
            ps.setString(7, backupPath.toString());
            ps.setString(8, backupSha);
            ps.setString(9, resultStatus);
            ps.setInt(10, destroyedThisRun);
            ps.setInt(11, failed);
            ps.setString(12, details.toString());
            ps.setString(13, prevHash);
            ps.setString(14, hash);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                return keys.next() ? keys.getLong(1) : 0;
            }
        }
    }

    private Long latestCertificateId(Connection conn, String batchId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM destruction_certificates WHERE batch_id = ? ORDER BY id DESC LIMIT 1")) {
            ps.setString(1, batchId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    // ---------- 查詢 ----------

    public DestructionBatch getBatch(String batchId) {
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            return getBatch(conn, batchId);
        } catch (BusinessException e) {
            throw e;
        } catch (SQLException e) {
            throw new BusinessException("查詢銷毀批次失敗: " + e.getMessage(), e);
        }
    }

    private DestructionBatch getBatch(Connection conn, String batchId) throws SQLException {
        if (batchId == null || batchId.isBlank()) {
            throw new BusinessException("銷毀批次編號不可為空");
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, fiscal_year, reason, requested_by, requested_at, status, "
                + "approved_by, approved_at, executed_by, executed_at, backup_path, "
                + "backup_sha256 FROM destruction_batches WHERE id = ?")) {
            ps.setString(1, batchId.trim());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new BusinessException("找不到銷毀批次: " + batchId);
                }
                return mapBatch(rs);
            }
        }
    }

    public List<DestructionBatch> listBatches() {
        List<DestructionBatch> list = new ArrayList<>();
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT id, fiscal_year, reason, requested_by, requested_at, status, "
                         + "approved_by, approved_at, executed_by, executed_at, backup_path, "
                         + "backup_sha256 FROM destruction_batches ORDER BY requested_at DESC, id DESC")) {
                while (rs.next()) {
                    list.add(mapBatch(rs));
                }
            }
        } catch (SQLException e) {
            throw new BusinessException("查詢銷毀批次失敗: " + e.getMessage(), e);
        }
        return list;
    }

    public List<DestructionItem> listItems(String batchId) {
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            return listItems(conn, batchId);
        } catch (SQLException e) {
            throw new BusinessException("查詢銷毀項目失敗: " + e.getMessage(), e);
        }
    }

    private List<DestructionItem> listItems(Connection conn, String batchId) throws SQLException {
        List<DestructionItem> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, batch_id, item_key, item_type, attachment_id, custody_id, "
                + "voucher_id, voucher_date, custody_no, file_name, stored_path, "
                + "sha256_hex, status, error_message, destroyed_at "
                + "FROM destruction_batch_items WHERE batch_id = ? ORDER BY item_type, id")) {
            ps.setString(1, batchId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapItem(rs));
                }
            }
        }
        return list;
    }

    public List<DestructionCertificate> listCertificates(String batchId) {
        List<DestructionCertificate> list = new ArrayList<>();
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            String sql = "SELECT id, batch_id, fiscal_year, requested_by, approved_by, "
                    + "executed_by, executed_at, backup_path, backup_sha256, result_status, "
                    + "destroyed_count, failed_count, details, prev_hash, hash "
                    + "FROM destruction_certificates"
                    + (batchId == null ? "" : " WHERE batch_id = ?")
                    + " ORDER BY id";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                if (batchId != null) {
                    ps.setString(1, batchId);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(new DestructionCertificate(
                                rs.getLong("id"), rs.getString("batch_id"),
                                rs.getInt("fiscal_year"), rs.getString("requested_by"),
                                rs.getString("approved_by"), rs.getString("executed_by"),
                                rs.getString("executed_at"), rs.getString("backup_path"),
                                rs.getString("backup_sha256"), rs.getString("result_status"),
                                rs.getInt("destroyed_count"), rs.getInt("failed_count"),
                                rs.getString("details"), rs.getString("prev_hash"),
                                rs.getString("hash")));
                    }
                }
            }
        } catch (SQLException e) {
            throw new BusinessException("查詢銷毀證明失敗: " + e.getMessage(), e);
        }
        return list;
    }

    private static DestructionBatch mapBatch(ResultSet rs) throws SQLException {
        return new DestructionBatch(rs.getString("id"), rs.getInt("fiscal_year"),
                rs.getString("reason"), rs.getString("requested_by"),
                rs.getString("requested_at"), rs.getString("status"),
                rs.getString("approved_by"), rs.getString("approved_at"),
                rs.getString("executed_by"), rs.getString("executed_at"),
                rs.getString("backup_path"), rs.getString("backup_sha256"));
    }

    private static DestructionItem mapItem(ResultSet rs) throws SQLException {
        long attachVal = rs.getLong("attachment_id");
        Long attachmentId = rs.wasNull() ? null : attachVal;
        long custodyVal = rs.getLong("custody_id");
        Long custodyId = rs.wasNull() ? null : custodyVal;
        long voucherVal = rs.getLong("voucher_id");
        Long voucherId = rs.wasNull() ? null : voucherVal;
        return new DestructionItem(rs.getLong("id"), rs.getString("batch_id"),
                rs.getString("item_key"), rs.getString("item_type"),
                attachmentId, custodyId, voucherId, rs.getString("voucher_date"),
                rs.getString("custody_no"), rs.getString("file_name"),
                rs.getString("stored_path"), rs.getString("sha256_hex"),
                rs.getString("status"), rs.getString("error_message"),
                rs.getString("destroyed_at"));
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value)
            throws SQLException {
        if (value != null) {
            ps.setLong(index, value);
        } else {
            ps.setNull(index, Types.INTEGER);
        }
    }
}
