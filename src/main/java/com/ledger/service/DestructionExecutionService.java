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
import java.util.logging.Logger;

/**
 * 保存期限屆滿後實際銷毀（J 批，schema v13）。
 *
 * <p>法源（僅引用已驗證條文）：商業會計法第 38 條 — 會計憑證保存
 * 5 年、會計帳簿及財務報表保存 10 年，自年度決算程序辦理終了之日
 * 起算，未了結事項除外。RETENTION 批次銷毀範圍僅原始憑證附件檔案
 * 與另行保管索引對應關係（憑證類，5 年），傳票列與分錄列保留不動；
 * AQ 批 LEDGER 批次（schema v17）另依帳簿 10 年閘門銷毀帳冊本體
 * （某年度傳票／分錄列刪除，見下）。</p>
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
 *   <li><b>執行</b>（CHECKER，<b>不得為申請人</b>——L6 雙人控制延伸至
 *       執行時點，核准人或其他 CHECKER 可執行；申請人執行一律拒絕並
 *       寫 DESTROY_DENIED）：再次驗證閘門與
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
 * <p><b>簽名圖檔銷毀（L5，schema v15 區段 3）</b>：獨立 SIGNATURE
 * 批次（batch_type=SIGNATURE，不與年度項目混合，fiscal_year 固定 0
 * 表示無會計年度），共用本服務雙人狀態機、執行前備份、銷毀證明與
 * 審計，執行人不得為申請人（L6）一併適用。被任一傳票快照引用
 * （制單／審核 snapshot id，含 DRAFT／POSTED／VOID——草稿日後過帳
 * 即成已過帳引用，故一併阻擋）的簽名版本不得銷毀，申請／核准／
 * 執行三時點皆檢查並明示引用傳票數；被引用版本保留至引用傳票
 * 本身依保存規則處理（AQ 帳冊銷毀刪除引用傳票後，引用消失、
 * 版本始可申請銷毀）。未被引用者不受憑證保存年限屆滿閘門約束（簽名
 * 無傳票年度、非原始憑證），但雙人流程與證明不減。現行版本可
 * 銷毀（離職使用者清理），銷毀後該使用者視為未設定簽名、不回退
 * 舊版，UI 明示警告。使用者離職／停用不自動刪除簽名，無自動
 * 刪除路徑。簽名為內部簽核圖檔，不是政府 CA 電子簽章。</p>
 *
 * <p><b>銷毀前備份保存政策（O 批＋P 批 P1／P2，不升 schema）</b>：
 * 執行前備份（AP 批起 ZIP bundle 含資料庫快照與附件／簽名圖檔
 * 本身）於記錄批次備份路徑的同一交易內在 {@code system_meta}
 * 標記與批次的關聯（備份時間、執行時間、清理依據），執行完成
 * 回填執行時間；標記者豁免排程份數修剪。已執行者自銷毀執行、
 * 未實際執行者（備份後閘門重驗失敗中止時標記
 * {@code EXECUTION_ABORTED}、批次取消時標記
 * {@code BATCH_CANCELLED}）自備份時間起算滿 90 天，且起算點後
 * 已有一份經唯讀解密抽驗通過的成功加密備份時，於排程備份成功
 * 後或銷毀執行後自動覆寫（fsync）刪除（含 sidecar 與異地副本）
 * 並寫審計；部分執行後取消剩餘項目者仍自銷毀執行起算，不因
 * 取消提前。到期前 CHECKER 可填理由提前刪除
 * （{@link #deletePreDestructionBackupsEarly}，於銷毀鎖內執行）。
 * 刪除事實記於標記紀錄與審計，銷毀證明不可變、不因備份刪除而
 * 改動。政策細節見 {@link BackupService}。</p>
 *
 * <p><b>帳冊本體銷毀（AQ 批，schema v17）</b>：獨立 LEDGER 批次
 * （batch_type=LEDGER、item_type=VOUCHER 逐張快照傳票編號／日期／
 * 傳票＋分錄＋簽核列 SHA-256，voucher_id 留 NULL 免外鍵阻擋刪除），
 * 共用雙人狀態機（申請≠核准、執行人≠申請人 L6、執行前 AP bundle
 * 加密備份含附件／簽名圖檔、不可變證明、審計）。閘門改帳簿 BOOK
 * 10 年：未屆期、未登記實際決算完成日、未了結一律拒絕並寫
 * DESTROY_DENIED（申請／核准／執行三時點重驗，清單快照變動亦
 * 拒絕）。前置條件：該年度附件須先經 RETENTION 批次全數銷毀、
 * 保管索引不得仍為 ACTIVE，否則拒絕並指引先行處理（不讓附件檔案
 * 因傳票 CASCADE 刪列而成孤兒檔）。執行於<b>單一交易</b>內受控
 * 停用（DROP）傳票／分錄保護 trigger（trg_voucher_no_delete、
 * trg_voucher_no_update、trg_entry_no_delete_on_posted，及處置
 * 折舊用量連結時之 trg_dep_usage_immutable_update），逐表處置
 * 外鍵參照（見 executeLedgerItems 說明），刪除該年度分錄與傳票
 * 後以原定義重建 trigger、foreign_key_check 通過才提交；任一
 * 失敗整筆回滾（trigger 與資料回復、批次維持 APPROVED、不寫
 * 證明），一般路徑保護不變。銷毀後該年度試算表／財務報表／總
 * 分類帳不可再產，附註勾稽與稅務匯出該年度資料不可再組裝，比較
 * 期上期欄位為空；僅保留不可變銷毀證明、審計鏈（audit_log 不刪）
 * 與銷毀前備份保存期間（O／P 政策）內的回復窗口，不假裝可回復。
 * 附註（report_notes）與期間／決算登記列保留為歷史紀錄，不構成
 * 可再產之報表。電子簽章維持擱置，簽名為內部簽核圖檔。</p>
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

    /** 批次類型：年度保存屆滿銷毀（附件／保管，fiscal_year 為會計年度）。 */
    public static final String BATCH_TYPE_RETENTION = "RETENTION";
    /** 批次類型：未被傳票引用之簽名版本銷毀（L5，fiscal_year 固定 0）。 */
    public static final String BATCH_TYPE_SIGNATURE = "SIGNATURE";
    /** 批次類型：帳冊本體銷毀（AQ，BOOK 10 年，fiscal_year 為會計年度）。 */
    public static final String BATCH_TYPE_LEDGER = "LEDGER";

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Logger LOG =
            Logger.getLogger(DestructionExecutionService.class.getName());
    private static final Object DESTRUCTION_LOCK = new Object();
    private static final SecureRandom RANDOM = new SecureRandom();

    /** 銷毀批次一列（batchType RETENTION／SIGNATURE／LEDGER；SIGNATURE 批次 fiscalYear=0）。 */
    public record DestructionBatch(String id, String batchType, int fiscalYear, String reason,
                                   String requestedBy, String requestedAt, String status,
                                   String approvedBy, String approvedAt,
                                   String executedBy, String executedAt,
                                   String backupPath, String backupSha256) {
        public boolean isSignatureBatch() {
            return BATCH_TYPE_SIGNATURE.equals(batchType);
        }

        public boolean isLedgerBatch() {
            return BATCH_TYPE_LEDGER.equals(batchType);
        }
    }

    /** 銷毀批次項目一列（申請當下快照；status PENDING／DESTROYED／FAILED／CANCELLED）。
     *  SIGNATURE 項目另含 signatureId／signatureUsername／signatureVersion 快照，
     *  銷毀前 SHA-256 存 sha256Hex。 */
    public record DestructionItem(long id, String batchId, String itemKey, String itemType,
                                  Long attachmentId, Long custodyId, Long voucherId,
                                  String voucherDate, String custodyNo, String fileName,
                                  String storedPath, String sha256Hex, String status,
                                  String errorMessage, String destroyedAt,
                                  Long signatureId, String signatureUsername,
                                  Integer signatureVersion) {}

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
        // L5：已升 v15 未跑區段 3 的帳套於服務入口冪等補齊結構。
        DbManager.ensureSignatureDestructionSchema(conn);
        // AQ：版本號已是 v17 但 CHECK 未擴充 LEDGER／VOUCHER 的部分
        // 升級帳套於服務入口冪等補齊（已是 v17 結構時僅唯讀檢查）。
        DbManager.migrateToV17(conn);
    }

    /** DESTROY_DENIED 審計的 dataType（SIGNATURE／BOOK／VOUCHER）。 */
    private static String deniedDataType(DestructionBatch batch) {
        if (batch.isSignatureBatch()) {
            return "SIGNATURE";
        }
        return batch.isLedgerBatch() ? "BOOK" : "VOUCHER";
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
                            storedPath, sha, "PENDING", null, null, null, null, null));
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
                            "PENDING", null, null, null, null, null));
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
                    String batchId = newBatchId(conn, "DST-" + fiscalYear + "-");
                    String requestedAt = now();
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO destruction_batches (id, batch_type, fiscal_year, reason, "
                            + "requested_by, requested_at, status) VALUES (?,?,?,?,?,?,?)")) {
                        ps.setString(1, batchId);
                        ps.setString(2, BATCH_TYPE_RETENTION);
                        ps.setInt(3, fiscalYear);
                        ps.setString(4, reason.trim());
                        ps.setString(5, norm);
                        ps.setString(6, requestedAt);
                        ps.setString(7, STATUS_REQUESTED);
                        ps.executeUpdate();
                    }
                    for (DestructionItem item : scope) {
                        insertItem(conn, batchId, item);
                    }
                    auditDao.log(conn, "DESTROY_REQUEST", "destruction_batches", null, norm,
                            null, "batchId=" + batchId + "; batchType=" + BATCH_TYPE_RETENTION
                                    + "; fiscalYear=" + fiscalYear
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

    // ---------- 帳冊本體銷毀申請（AQ） ----------

    /**
     * 預覽某年度帳冊本體銷毀清單（申請前呈現）：先驗證 BOOK 10 年
     * 閘門與前置條件（附件已全數銷毀、保管非 ACTIVE），再列出該
     * 年度 POSTED／VOID 傳票快照（編號、日期、快照雜湊）。僅 CHECKER。
     * 銷毀後該年度報表不可再產，UI 須明示警告。
     */
    public List<DestructionItem> previewLedgerDestructionScope(int fiscalYear, String operator) {
        String norm = requireChecker(operator, "預覽帳冊銷毀清單");
        synchronized (DESTRUCTION_LOCK) {
            try (Connection conn = DbManager.get()) {
                ensureTables(conn);
                try {
                    retentionService.requireLedgerDestructionGateForYear(
                            conn, fiscalYear, LocalDate.now());
                    assertLedgerPrerequisites(conn, fiscalYear);
                } catch (BusinessException e) {
                    retentionService.logDestructionDenied("BOOK",
                            "fiscalYear:" + fiscalYear, norm, e.getMessage());
                    throw e;
                }
                return loadLedgerScope(conn, fiscalYear);
            } catch (BusinessException e) {
                throw e;
            } catch (SQLException e) {
                throw new BusinessException("預覽帳冊銷毀清單失敗: " + e.getMessage(), e);
            }
        }
    }

    /**
     * 提出帳冊本體銷毀申請（CHECKER，AQ）：驗證 BOOK 10 年閘門與
     * 前置條件、快照該年度傳票清單、建立 LEDGER REQUESTED 批次。
     * 清單為空或傳票已在其他未結批次中即拒絕並寫 DESTROY_DENIED。
     */
    public DestructionBatch requestLedgerDestruction(int fiscalYear, String reason,
                                                     String operator) {
        String norm = requireChecker(operator, "申請帳冊銷毀");
        if (reason == null || reason.isBlank()) {
            throw new BusinessException("帳冊銷毀申請必須填寫原因");
        }
        synchronized (DESTRUCTION_LOCK) {
            try (Connection conn = DbManager.get()) {
                ensureTables(conn);
                boolean originAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    retentionService.requireLedgerDestructionGateForYear(
                            conn, fiscalYear, LocalDate.now());
                    assertLedgerPrerequisites(conn, fiscalYear);
                    List<DestructionItem> scope = loadLedgerScope(conn, fiscalYear);
                    if (scope.isEmpty()) {
                        throw new BusinessException("會計年度 " + fiscalYear
                                + " 無可銷毀之帳冊傳票（清單為空），不建立銷毀批次");
                    }
                    assertNoOpenOverlap(conn, scope);
                    String batchId = newBatchId(conn, "DST-LEDGER-" + fiscalYear + "-");
                    String requestedAt = now();
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO destruction_batches (id, batch_type, fiscal_year, reason, "
                            + "requested_by, requested_at, status) VALUES (?,?,?,?,?,?,?)")) {
                        ps.setString(1, batchId);
                        ps.setString(2, BATCH_TYPE_LEDGER);
                        ps.setInt(3, fiscalYear);
                        ps.setString(4, reason.trim());
                        ps.setString(5, norm);
                        ps.setString(6, requestedAt);
                        ps.setString(7, STATUS_REQUESTED);
                        ps.executeUpdate();
                    }
                    for (DestructionItem item : scope) {
                        insertItem(conn, batchId, item);
                    }
                    auditDao.log(conn, "DESTROY_REQUEST", "destruction_batches", null, norm,
                            null, "batchId=" + batchId + "; batchType=" + BATCH_TYPE_LEDGER
                                    + "; fiscalYear=" + fiscalYear
                                    + "; items=" + scope.size()
                                    + "; basis=BOOK_10Y; closingBasis=REGISTERED"
                                    + "; reason=" + reason.trim());
                    conn.commit();
                    return getBatch(conn, batchId);
                } catch (Exception e) {
                    conn.rollback();
                    if (e instanceof BusinessException be) {
                        retentionService.logDestructionDenied("BOOK",
                                "fiscalYear:" + fiscalYear, norm, be.getMessage());
                        throw be;
                    }
                    throw new BusinessException("提出帳冊銷毀申請失敗: " + e.getMessage(), e);
                } finally {
                    conn.setAutoCommit(originAutoCommit);
                }
            } catch (BusinessException e) {
                throw e;
            } catch (SQLException e) {
                throw new BusinessException("提出帳冊銷毀申請失敗: " + e.getMessage(), e);
            }
        }
    }

    /**
     * 帳冊銷毀前置條件（申請／核准／執行三時點共用）：該年度傳票的
     * 附件須先經 RETENTION 雙人批次全數銷毀（status=DESTROYED），
     * 且連結該年度傳票／附件的保管索引不得仍為 ACTIVE。否則拒絕並
     * 指引先行處理，避免傳票刪除時附件列 CASCADE 消失而檔案成孤兒、
     * 或有效保管對應關係被默默切斷。
     */
    private void assertLedgerPrerequisites(Connection conn, int fiscalYear) throws SQLException {
        int undestroyedAttachments = countQuery(conn,
                "SELECT COUNT(*) FROM voucher_attachments a JOIN vouchers v ON v.id = a.voucher_id "
                        + "WHERE substr(v.voucher_date, 1, 4) = ? AND a.status <> 'DESTROYED'",
                String.valueOf(fiscalYear));
        if (undestroyedAttachments > 0) {
            throw new BusinessException("會計年度 " + fiscalYear + " 尚有 "
                    + undestroyedAttachments + " 筆未銷毀附件，拒絕帳冊銷毀；"
                    + "請先經附件／保管雙人銷毀批次（憑證 5 年）銷毀後再申請帳冊銷毀");
        }
        int activeCustody = countQuery(conn,
                "SELECT COUNT(*) FROM custody_records c "
                        + "LEFT JOIN vouchers v ON v.id = c.voucher_id "
                        + "LEFT JOIN voucher_attachments a ON a.id = c.attachment_id "
                        + "LEFT JOIN vouchers av ON av.id = a.voucher_id "
                        + "WHERE c.status = 'ACTIVE' AND ("
                        + "substr(v.voucher_date, 1, 4) = ? OR substr(av.voucher_date, 1, 4) = ?)",
                String.valueOf(fiscalYear), String.valueOf(fiscalYear));
        if (activeCustody > 0) {
            throw new BusinessException("會計年度 " + fiscalYear + " 尚有 "
                    + activeCustody + " 筆有效（ACTIVE）保管索引，拒絕帳冊銷毀；"
                    + "請先經附件／保管雙人銷毀批次處理後再申請帳冊銷毀");
        }
    }

    private static int countQuery(Connection conn, String sql, String... params)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setString(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    /**
     * 載入年度帳冊範圍：該年度 POSTED／VOID 傳票逐張快照（DRAFT
     * 屬未了結，閘門已拒絕）。item_key='V:&lt;傳票id&gt;'、file_name=
     * 傳票編號、sha256_hex=傳票全欄位＋分錄＋簽核列快照雜湊；
     * voucher_id 留 NULL（外鍵會阻擋傳票刪除，識別由 item_key 與
     * 證明明細承載）。
     */
    private List<DestructionItem> loadLedgerScope(Connection conn, int fiscalYear)
            throws SQLException {
        List<DestructionItem> items = new ArrayList<>();
        List<Long> voucherIds = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, voucher_no, voucher_date FROM vouchers "
                        + "WHERE substr(voucher_date, 1, 4) = ? "
                        + "AND status IN ('POSTED', 'VOID') ORDER BY id")) {
            ps.setString(1, String.valueOf(fiscalYear));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    voucherIds.add(rs.getLong("id"));
                    items.add(new DestructionItem(0, null, "V:" + rs.getLong("id"), "VOUCHER",
                            null, null, null, rs.getString("voucher_date"), null,
                            rs.getString("voucher_no"), null, null,
                            "PENDING", null, null, null, null, null));
                }
            }
        }
        List<DestructionItem> withHash = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            DestructionItem item = items.get(i);
            withHash.add(new DestructionItem(0, null, item.itemKey(), "VOUCHER",
                    null, null, null, item.voucherDate(), null, item.fileName(), null,
                    voucherSnapshotHash(conn, voucherIds.get(i)),
                    "PENDING", null, null, null, null, null));
        }
        return withHash;
    }

    /**
     * 傳票快照雜湊：傳票全欄位（依欄名排序，含 closing_year 等執行期
     * 欄位）＋分錄（line_no 序，金額為 minor units）＋簽核列
     * （voucher_signatures）之 canonical 字串 SHA-256。申請快照與
     * 核准／執行重算比對，傳票內容任何變動即清單變動拒絕。
     */
    private String voucherSnapshotHash(Connection conn, long voucherId) throws SQLException {
        StringBuilder canonical = new StringBuilder();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT * FROM vouchers WHERE id = ?")) {
            ps.setLong(1, voucherId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new BusinessException("傳票不存在（ID: " + voucherId + "）");
                }
                var meta = rs.getMetaData();
                Map<String, String> fields = new java.util.TreeMap<>();
                for (int i = 1; i <= meta.getColumnCount(); i++) {
                    Object value = rs.getObject(i);
                    fields.put(meta.getColumnName(i), value == null ? "" : value.toString());
                }
                fields.forEach((k, v) -> canonical.append(k).append('=').append(v).append('|'));
            }
        }
        canonical.append("#entries");
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT line_no, account_id, memo, debit_minor, credit_minor "
                        + "FROM voucher_entries WHERE voucher_id = ? ORDER BY line_no, id")) {
            ps.setLong(1, voucherId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    canonical.append('|').append(rs.getInt(1)).append(',')
                            .append(rs.getLong(2)).append(',')
                            .append(rs.getString(3) == null ? "" : rs.getString(3)).append(',')
                            .append(rs.getLong(4)).append(',').append(rs.getLong(5));
                }
            }
        }
        if (tableExists(conn, "voucher_signatures")) {
            canonical.append("#signatures");
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT signer_name, role, signed_at FROM voucher_signatures "
                            + "WHERE voucher_id = ? ORDER BY role, id")) {
                ps.setLong(1, voucherId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        canonical.append('|').append(rs.getString(1)).append(',')
                                .append(rs.getString(2)).append(',').append(rs.getString(3));
                    }
                }
            }
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new SQLException("傳票快照雜湊計算失敗: " + e.getMessage(), e);
        }
    }

    private static boolean tableExists(Connection conn, String table) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static boolean columnExists(Connection conn, String table, String column)
            throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 帳冊清單未變動檢查（核准／執行時點）：BOOK 閘門與前置條件由
     * 呼叫端先驗；本方法比對目前年度傳票集合與快照雜湊須與批次未
     * 銷毀項目一致，申請後新增傳票或內容變動即拒絕，須取消重申請。
     */
    private void assertLedgerScopeUnchanged(Connection conn, DestructionBatch batch)
            throws SQLException {
        Map<String, String> current = new LinkedHashMap<>();
        for (DestructionItem item : loadLedgerScope(conn, batch.fiscalYear())) {
            current.put(item.itemKey(), item.sha256Hex());
        }
        Map<String, String> open = new LinkedHashMap<>();
        for (DestructionItem item : listItems(conn, batch.id())) {
            if ("PENDING".equals(item.status()) || "FAILED".equals(item.status())) {
                open.put(item.itemKey(), item.sha256Hex());
            }
        }
        if (!current.equals(open)) {
            Set<String> added = new TreeSet<>(current.keySet());
            added.removeAll(open.keySet());
            Set<String> removed = new TreeSet<>(open.keySet());
            removed.removeAll(current.keySet());
            Set<String> changed = new TreeSet<>();
            for (String key : current.keySet()) {
                if (open.containsKey(key) && !current.get(key).equals(open.get(key))) {
                    changed.add(key);
                }
            }
            throw new BusinessException("帳冊銷毀清單已變動，拒絕繼續：批次 [" + batch.id()
                    + "] 申請後新增傳票 " + added + "、消失傳票 " + removed
                    + "、內容變動傳票 " + changed
                    + "；請取消本批次後重新申請，確保核准清單與實際銷毀一致");
        }
    }

    // ---------- 簽名銷毀申請（L5） ----------

    /**
     * 簽名銷毀候選一列（預覽）：未銷毀版本、是否現行版本、引用傳票數
     * （postedReferenceCount 含 POSTED／VOID，draftReferenceCount 為
     * DRAFT）、是否已在未結批次、是否可申請銷毀（eligible）。
     */
    public record SignatureDestructionCandidate(long signatureId, String username, int version,
                                                String fileName, String sha256Hex,
                                                String uploadedAt, boolean currentVersion,
                                                int postedReferenceCount,
                                                int draftReferenceCount,
                                                boolean inOpenBatch, boolean eligible) {}

    /** 簽名版本引用傳票數（依傳票狀態分計）。 */
    private record SignatureReferences(int postedOrVoid, int draft) {
        int total() {
            return postedOrVoid + draft;
        }
    }

    private record SignatureRow(long id, String username, int version, String fileName,
                                String storedPath, String sha256Hex, String destroyedAt,
                                String destructionBatchId) {}

    /**
     * 預覽簽名銷毀候選清單（僅 CHECKER）：全部未銷毀簽名版本與引用
     * 狀況。被傳票引用或已在未結批次者 eligible=false 並明示原因
     * 欄位；現行版本標記 currentVersion（銷毀後該使用者視為未設定
     * 簽名，申請前須明示警告）。
     */
    public List<SignatureDestructionCandidate> previewSignatureDestructionScope(String operator) {
        requireChecker(operator, "預覽簽名銷毀清單");
        synchronized (DESTRUCTION_LOCK) {
            try (Connection conn = DbManager.get()) {
                ensureTables(conn);
                List<SignatureDestructionCandidate> list = new ArrayList<>();
                String sql = "SELECT s.id, s.username, s.version, s.file_name, s.sha256_hex, "
                        + "s.uploaded_at, "
                        + "(SELECT MAX(s2.version) FROM user_signatures s2 "
                        + "WHERE s2.username = s.username COLLATE NOCASE) AS max_version, "
                        + "EXISTS (SELECT 1 FROM destruction_batch_items i "
                        + "WHERE i.item_type = 'SIGNATURE' AND i.signature_id = s.id "
                        + "AND i.status IN ('PENDING', 'FAILED')) AS in_open_batch "
                        + "FROM user_signatures s WHERE s.destroyed_at IS NULL "
                        + "ORDER BY s.username, s.version";
                try (PreparedStatement ps = conn.prepareStatement(sql);
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long signatureId = rs.getLong("id");
                        SignatureReferences refs = countSignatureReferences(conn, signatureId);
                        boolean inOpenBatch = rs.getInt("in_open_batch") != 0;
                        list.add(new SignatureDestructionCandidate(
                                signatureId, rs.getString("username"), rs.getInt("version"),
                                rs.getString("file_name"), rs.getString("sha256_hex"),
                                rs.getString("uploaded_at"),
                                rs.getInt("version") == rs.getInt("max_version"),
                                refs.postedOrVoid(), refs.draft(), inOpenBatch,
                                refs.total() == 0 && !inOpenBatch));
                    }
                }
                return list;
            } catch (BusinessException e) {
                throw e;
            } catch (SQLException e) {
                throw new BusinessException("預覽簽名銷毀清單失敗: " + e.getMessage(), e);
            }
        }
    }

    /**
     * 提出簽名銷毀申請（CHECKER，L5）：指定未被任何傳票引用的簽名
     * 版本識別清單，系統快照版本識別與銷毀前 SHA-256，建立獨立
     * SIGNATURE 批次（不與年度項目混合、不受憑證保存年限閘門
     * 約束）。被引用、已銷毀、不存在或已在未結批次者拒絕並寫
     * DESTROY_DENIED；拒絕訊息明示引用傳票數。現行版本可申請，
     * 審計註記 includesCurrentVersion（銷毀後該使用者視為未設定
     * 簽名，UI 須明示警告）。
     */
    public DestructionBatch requestSignatureDestruction(List<Long> signatureIds, String reason,
                                                        String operator) {
        String norm = requireChecker(operator, "申請簽名銷毀");
        if (reason == null || reason.isBlank()) {
            throw new BusinessException("簽名銷毀申請必須填寫原因");
        }
        if (signatureIds == null || signatureIds.isEmpty()) {
            throw new BusinessException("簽名銷毀申請必須指定至少一個簽名版本");
        }
        List<Long> ids = new ArrayList<>(new java.util.LinkedHashSet<>(signatureIds));
        synchronized (DESTRUCTION_LOCK) {
            try (Connection conn = DbManager.get()) {
                ensureTables(conn);
                boolean originAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    List<DestructionItem> scope = new ArrayList<>();
                    boolean includesCurrent = false;
                    for (Long signatureId : ids) {
                        if (signatureId == null || signatureId <= 0) {
                            throw new BusinessException("簽名版本識別不合法: " + signatureId);
                        }
                        SignatureRow row = loadSignatureRow(conn, signatureId);
                        if (row == null) {
                            throw new BusinessException("簽名版本不存在（ID: " + signatureId + "）");
                        }
                        if (row.destroyedAt() != null) {
                            throw new BusinessException("簽名版本 " + row.username()
                                    + " v" + row.version() + "（ID: " + signatureId
                                    + "）已銷毀，不可重複申請");
                        }
                        assertSignatureUnreferenced(conn, row);
                        if (isCurrentSignatureVersion(conn, row)) {
                            includesCurrent = true;
                        }
                        scope.add(new DestructionItem(0, null, "S:" + signatureId, "SIGNATURE",
                                null, null, null, null, null, row.fileName(),
                                row.storedPath(), row.sha256Hex(), "PENDING", null, null,
                                signatureId, row.username(), row.version()));
                    }
                    assertNoOpenOverlap(conn, scope);
                    String batchId = newBatchId(conn, "DST-SIG-");
                    String requestedAt = now();
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO destruction_batches (id, batch_type, fiscal_year, reason, "
                            + "requested_by, requested_at, status) VALUES (?,?,?,?,?,?,?)")) {
                        ps.setString(1, batchId);
                        ps.setString(2, BATCH_TYPE_SIGNATURE);
                        ps.setInt(3, 0);
                        ps.setString(4, reason.trim());
                        ps.setString(5, norm);
                        ps.setString(6, requestedAt);
                        ps.setString(7, STATUS_REQUESTED);
                        ps.executeUpdate();
                    }
                    for (DestructionItem item : scope) {
                        insertItem(conn, batchId, item);
                    }
                    auditDao.log(conn, "DESTROY_REQUEST", "destruction_batches", null, norm,
                            null, "batchId=" + batchId + "; batchType=" + BATCH_TYPE_SIGNATURE
                                    + "; signatureIds=" + ids + "; items=" + scope.size()
                                    + "; includesCurrentVersion=" + includesCurrent
                                    + "; reason=" + reason.trim());
                    conn.commit();
                    return getBatch(conn, batchId);
                } catch (Exception e) {
                    conn.rollback();
                    if (e instanceof BusinessException be) {
                        retentionService.logDestructionDenied("SIGNATURE",
                                "signatureIds=" + ids, norm, be.getMessage());
                        throw be;
                    }
                    throw new BusinessException("提出簽名銷毀申請失敗: " + e.getMessage(), e);
                } finally {
                    conn.setAutoCommit(originAutoCommit);
                }
            } catch (BusinessException e) {
                throw e;
            } catch (SQLException e) {
                throw new BusinessException("提出簽名銷毀申請失敗: " + e.getMessage(), e);
            }
        }
    }

    private SignatureRow loadSignatureRow(Connection conn, long signatureId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, username, version, file_name, stored_path, sha256_hex, "
                        + "destroyed_at, destruction_batch_id FROM user_signatures WHERE id = ?")) {
            ps.setLong(1, signatureId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new SignatureRow(rs.getLong("id"), rs.getString("username"),
                        rs.getInt("version"), rs.getString("file_name"),
                        rs.getString("stored_path"), rs.getString("sha256_hex"),
                        rs.getString("destroyed_at"), rs.getString("destruction_batch_id"));
            }
        }
    }

    /** 引用傳票數：制單或審核快照指向此簽名版本的傳票，依狀態分計。 */
    private SignatureReferences countSignatureReferences(Connection conn, long signatureId)
            throws SQLException {
        int postedOrVoid = 0;
        int draft = 0;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT status, COUNT(*) AS cnt FROM vouchers "
                + "WHERE preparer_signature_id = ? OR reviewer_signature_id = ? "
                + "GROUP BY status")) {
            ps.setLong(1, signatureId);
            ps.setLong(2, signatureId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if ("DRAFT".equals(rs.getString("status"))) {
                        draft += rs.getInt("cnt");
                    } else {
                        postedOrVoid += rs.getInt("cnt");
                    }
                }
            }
        }
        return new SignatureReferences(postedOrVoid, draft);
    }

    /**
     * 被引用簽名版本不得銷毀（L5 三時點共用檢查）：已過帳（POSTED／
     * VOID）引用為硬性阻擋；DRAFT 引用一併阻擋——草稿日後過帳即成
     * 已過帳引用，若先銷毀將使已過帳傳票快照指向已銷毀圖檔。
     */
    private void assertSignatureUnreferenced(Connection conn, SignatureRow row)
            throws SQLException {
        SignatureReferences refs = countSignatureReferences(conn, row.id());
        if (refs.total() > 0) {
            throw new BusinessException("簽名版本 " + row.username() + " v" + row.version()
                    + "（ID: " + row.id() + "）被 " + refs.total() + " 張傳票快照引用"
                    + "（已過帳／作廢 " + refs.postedOrVoid() + " 張、草稿 " + refs.draft()
                    + " 張），不得銷毀；被引用版本保留至引用傳票本身依保存規則處理"
                    + "（AQ 帳冊銷毀刪除引用傳票後引用消失，始可申請）");
        }
    }

    private boolean isCurrentSignatureVersion(Connection conn, SignatureRow row)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT MAX(version) FROM user_signatures WHERE username = ? COLLATE NOCASE")) {
            ps.setString(1, row.username());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) == row.version();
            }
        }
    }

    /**
     * 簽名批次未銷毀項目重驗（核准／執行時點）：版本仍存在、未銷毀、
     * 快照（使用者／版本／路徑／雜湊）未變動、仍未被任何傳票引用。
     * 申請後傳票快照引用該版本（例如使用者以現行簽名制單）即拒絕，
     * 須取消批次後重新評估。
     */
    private void assertSignatureItemsStillEligible(Connection conn, DestructionBatch batch)
            throws SQLException {
        for (DestructionItem item : listItems(conn, batch.id())) {
            if (!"PENDING".equals(item.status()) && !"FAILED".equals(item.status())) {
                continue;
            }
            SignatureRow row = loadSignatureRow(conn, item.signatureId());
            if (row == null) {
                throw new BusinessException("簽名版本紀錄不存在（ID: " + item.signatureId()
                        + "），拒絕繼續銷毀批次 [" + batch.id() + "]");
            }
            if (row.destroyedAt() != null) {
                throw new BusinessException("簽名版本 " + row.username() + " v" + row.version()
                        + " 已於批次 [" + row.destructionBatchId() + "] 銷毀，拒絕繼續本批次");
            }
            if (!row.username().equals(item.signatureUsername())
                    || row.version() != item.signatureVersion()
                    || !row.storedPath().equals(item.storedPath())
                    || !row.sha256Hex().equalsIgnoreCase(item.sha256Hex())) {
                throw new BusinessException("簽名版本 " + row.username() + " v" + row.version()
                        + " 與申請快照不一致，拒絕繼續銷毀批次 [" + batch.id() + "]");
            }
            assertSignatureUnreferenced(conn, row);
        }
    }

    private String newBatchId(Connection conn, String prefix) throws SQLException {
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        for (int attempt = 0; attempt < 20; attempt++) {
            String candidate = prefix + stamp + "-"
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
                + "file_name, stored_path, sha256_hex, signature_id, signature_username, "
                + "signature_version, status) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) {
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
            setNullableLong(ps, 12, item.signatureId());
            ps.setString(13, item.signatureUsername());
            if (item.signatureVersion() != null) {
                ps.setInt(14, item.signatureVersion());
            } else {
                ps.setNull(14, Types.INTEGER);
            }
            ps.setString(15, "PENDING");
            ps.executeUpdate();
        }
    }

    private void assertNoOpenOverlap(Connection conn, List<DestructionItem> scope) throws SQLException {
        for (DestructionItem item : scope) {
            // AQ VOUCHER 項目 voucher_id 留 NULL，未結重複以 item_key 判定。
            if ("VOUCHER".equals(item.itemType())) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT batch_id FROM destruction_batch_items WHERE item_key = ? "
                                + "AND item_type = 'VOUCHER' "
                                + "AND status IN ('PENDING', 'FAILED')")) {
                    ps.setString(1, item.itemKey());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            throw new BusinessException("銷毀項目 " + item.itemKey()
                                    + " 已在未結銷毀批次 [" + rs.getString(1)
                                    + "] 中，禁止重複申請；請先完成或取消該批次");
                        }
                    }
                }
                continue;
            }
            String column = switch (item.itemType()) {
                case "ATTACHMENT" -> "attachment_id";
                case "SIGNATURE" -> "signature_id";
                default -> "custody_id";
            };
            String sql = "SELECT batch_id FROM destruction_batch_items WHERE " + column
                    + " = ? AND item_type = ? AND status IN ('PENDING', 'FAILED')";
            long targetId = switch (item.itemType()) {
                case "ATTACHMENT" -> item.attachmentId();
                case "SIGNATURE" -> item.signatureId();
                default -> item.custodyId();
            };
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, targetId);
                ps.setString(2, item.itemType());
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
                String deniedType = "VOUCHER";
                try {
                    DestructionBatch batch = getBatch(conn, batchId);
                    deniedType = deniedDataType(batch);
                    if (!STATUS_REQUESTED.equals(batch.status())) {
                        throw new BusinessException("銷毀批次 [" + batchId + "] 狀態為 "
                                + batch.status() + "，僅 REQUESTED 批次可核准");
                    }
                    if (norm.equals(batch.requestedBy())) {
                        throw new BusinessException("雙人核准：銷毀申請人（" + batch.requestedBy()
                                + "）不得核准自己的申請，須由另一位 CHECKER 核准");
                    }
                    if (batch.isSignatureBatch()) {
                        // L5：簽名批次不受憑證保存年限閘門約束，改重驗
                        // 未引用／未銷毀／快照未變動。
                        assertSignatureItemsStillEligible(conn, batch);
                    } else if (batch.isLedgerBatch()) {
                        // AQ：BOOK 10 年閘門＋前置條件＋傳票快照重驗。
                        retentionService.requireLedgerDestructionGateForYear(
                                conn, batch.fiscalYear(), LocalDate.now());
                        assertLedgerPrerequisites(conn, batch.fiscalYear());
                        assertLedgerScopeUnchanged(conn, batch);
                    } else {
                        retentionService.requireDestructionGateForYear(
                                conn, batch.fiscalYear(), LocalDate.now());
                        assertScopeUnchanged(conn, batch);
                    }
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
                            "batchId=" + batchId + "; batchType=" + batch.batchType()
                                    + "; fiscalYear=" + batch.fiscalYear()
                                    + "; approvedBy=" + norm
                                    + (batch.isSignatureBatch()
                                            ? "; basis=SIGNATURE_UNREFERENCED_POLICY"
                                            : batch.isLedgerBatch()
                                                    ? "; basis=BOOK_10Y; closingBasis=REGISTERED"
                                                    : "; closingBasis=REGISTERED"));
                    conn.commit();
                    return getBatch(conn, batchId);
                } catch (Exception e) {
                    conn.rollback();
                    if (e instanceof BusinessException be) {
                        retentionService.logDestructionDenied(deniedType,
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
     * 紀錄保留。EXECUTED／CANCELLED 批次不可取消。P1：取消同交易
     * 標記該批次未執行銷毀前備份為可清理（自備份時間起算 90 天
     * 納入到期清理，仍須後續解密抽驗通過的備份）；部分執行後
     * 取消者，已執行備份起算點不變。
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
                    // P1：同交易標記未執行銷毀前備份為可清理（自備份
                    // 時間起算 90 天納入到期清理）；已實際執行（含
                    // 部分執行後取消）者不標記、起算點不變。
                    int markedCleanable = backupService
                            .markPreDestructionBackupsBatchCancelled(conn, batchId, now());
                    auditDao.log(conn, "DESTROY_BATCH_CANCEL", "destruction_batches", null, norm,
                            "batchId=" + batchId + "; status=" + batch.status(),
                            "batchId=" + batchId + "; reason=" + reason.trim()
                                    + "; preDestructionBackupsMarkedCleanable="
                                    + markedCleanable);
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
     * 執行已核准銷毀批次（CHECKER，執行人不得為申請人——L6，核准人
     * 或其他 CHECKER 可執行，申請人執行拒絕並寫 DESTROY_DENIED）：
     * 閘門與清單驗證 → 執行前自動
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
                // L6：執行人不得為申請人（核准人或其他 CHECKER 可執行）。
                // 含 PARTIALLY_EXECUTED 重跑與 EXECUTED 冪等重跑在內，
                // 執行入口一律檢查，拒絕寫 DESTROY_DENIED 審計。
                if (norm.equals(batch.requestedBy())) {
                    String msg = "銷毀執行人不得為申請人（申請人：" + batch.requestedBy()
                            + "）：雙人控制延伸至執行時點，須由核准人或其他 CHECKER 執行批次 ["
                            + batchId + "]";
                    retentionService.logDestructionDenied(deniedDataType(batch),
                            "batchId=" + batchId, norm, msg);
                    throw new BusinessException(msg);
                }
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
                    assertBatchStillEligible(conn, batch);
                } catch (BusinessException e) {
                    retentionService.logDestructionDenied(deniedDataType(batch),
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
                retentionService.logDestructionDenied(deniedDataType(batch),
                        "batchId=" + batchId, norm, msg);
                throw new BusinessException(msg);
            }

            Path backupPath;
            String backupSha;
            try {
                backupPath = backupService.backup(dbFile, backupDir, norm);
                backupSha = AttachmentService.sha256Hex(backupPath);
            } catch (IOException | RuntimeException e) {
                String msg = "執行前自動備份失敗，中止銷毀（未銷毀任何項目）: " + e.getMessage();
                retentionService.logDestructionDenied(deniedDataType(batch),
                        "batchId=" + batchId, norm, msg);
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
                    // O 批：同交易標記銷毀前備份與批次關聯（修剪豁免）；
                    // 標記失敗隨交易回滾、銷毀中止，不在無保護下銷毀。
                    backupService.markPreDestructionBackup(
                            conn, batchId, backupPath, backupSha);
                    auditDao.log(conn, "DESTROY_PRE_BACKUP", "destruction_batches", null, norm,
                            null, "batchId=" + batchId + "; backup=" + backupPath
                                    + "; sha256=" + backupSha
                                    + "; preDestructionBackupMarked=true"
                                    + "; pruneExempt=true");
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
                    assertBatchStillEligible(conn, refreshed);
                } catch (BusinessException e) {
                    retentionService.logDestructionDenied(deniedDataType(refreshed),
                            "batchId=" + batchId, norm, e.getMessage());
                    // P1：備份後重驗失敗、該次執行中止（批次維持
                    // APPROVED／PARTIALLY_EXECUTED，未銷毀任何項目）：
                    // 標記本份備份未對應實際銷毀，自備份時間起算
                    // 90 天納入到期清理，不再無限期保留無人知悉。
                    backupService.markPreDestructionBackupExecutionAborted(
                            batchId, backupPath, backupSha, now(), norm);
                    throw e;
                }
                batch = refreshed;
            } catch (BusinessException e) {
                throw e;
            } catch (SQLException e) {
                throw new BusinessException("記錄執行前備份失敗: " + e.getMessage(), e);
            }

            ExecutionResult result = executeItems(batch, norm, backupPath, backupSha);
            // O 批到期清理觸發時機之二：銷毀執行後檢查（較舊批次的
            // 銷毀前備份可能已滿 90 天且本次執行前備份即銷毀後狀態
            // 備份）。既有時機、不新增背景執行緒，執行者為 CHECKER
            // session；清理失敗不中斷已完成的銷毀、僅記錄警告
            // （清理本身逐份寫失敗審計）。
            try {
                backupService.cleanupExpiredPreDestructionBackups(
                        norm, LocalDateTime.now());
            } catch (Exception e) {
                LOG.warning("銷毀執行後銷毀前備份到期清理失敗（銷毀本身已完成，不中斷）: "
                        + e.getMessage());
            }
            return result;
        }
    }

    /** 執行時點批次重驗（依批次類型分派閘門與清單檢查）。 */
    private void assertBatchStillEligible(Connection conn, DestructionBatch batch)
            throws SQLException {
        if (batch.isSignatureBatch()) {
            assertSignatureItemsStillEligible(conn, batch);
        } else if (batch.isLedgerBatch()) {
            retentionService.requireLedgerDestructionGateForYear(
                    conn, batch.fiscalYear(), LocalDate.now());
            assertLedgerPrerequisites(conn, batch.fiscalYear());
            assertLedgerScopeUnchanged(conn, batch);
        } else {
            retentionService.requireDestructionGateForYear(
                    conn, batch.fiscalYear(), LocalDate.now());
            assertScopeUnchanged(conn, batch);
        }
    }

    private ExecutionResult executeItems(DestructionBatch batch, String norm,
                                         Path backupPath, String backupSha) {
        if (batch.isLedgerBatch()) {
            return executeLedgerItems(batch, norm, backupPath, backupSha);
        }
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
                } else if ("SIGNATURE".equals(item.itemType())) {
                    destroySignatureItem(batch, item, norm);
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
                // O 批：同交易回填執行時間到銷毀前備份標記（90 天
                // 到期起算點）；證明內容不因日後備份刪除而改動。
                backupService.recordPreDestructionBackupExecuted(
                        conn, batch.id(), backupPath, backupSha, executedAt);
                auditDao.log(conn,
                        STATUS_EXECUTED.equals(resultStatus) ? "DESTROY_EXECUTE" : "DESTROY_PARTIAL",
                        "destruction_batches", certificateId, norm,
                        "batchId=" + batch.id() + "; status=" + batch.status(),
                        "batchId=" + batch.id() + "; batchType=" + batch.batchType()
                                + "; fiscalYear=" + batch.fiscalYear()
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

    /**
     * 執行帳冊本體銷毀（AQ）：<b>單一交易</b>內完成，任一失敗整筆
     * 回滾（批次維持 APPROVED、不寫證明、備份標記 EXECUTION_ABORTED
     * 納入 O／P 到期清理），不產生 PARTIALLY_EXECUTED 半套帳冊。
     *
     * <p>受控 trigger 處置：先確認核心保護 trigger 存在（缺失即
     * fail-closed 拒絕，不在保護已遭移除的帳套上執行），擷取原定義
     * 後 DROP trg_voucher_no_delete／trg_voucher_no_update／
     * trg_entry_no_delete_on_posted（及處置折舊用量連結所需之
     * trg_dep_usage_immutable_update，如存在），刪除後以原定義重建
     * 並 foreign_key_check，全部在同一交易；回滾即回復 trigger 與
     * 資料，一般路徑保護不變。FTS 同步 trigger 不停用（刪除同步
     * 清除全文索引）。</p>
     *
     * <p>外鍵參照逐表處置（處置筆數寫入證明明細與審計）：</p>
     * <ul>
     *   <li>voucher_entries：隨傳票刪除（先刪分錄列，筆數入證明）。</li>
     *   <li>voucher_attachments：前置條件已保證全數 DESTROYED；
     *       紀錄列隨傳票 ON DELETE CASCADE 刪除（檔案已於 RETENTION
     *       批次覆寫刪除，RETENTION 證明明細保留識別與雜湊）。</li>
     *   <li>custody_records（DESTROYED／VOID 歷史列）：voucher_id／
     *       attachment_id 置 NULL，保管編號等歷史欄位保留。</li>
     *   <li>destruction_batch_items（舊 RETENTION 項目）：voucher_id／
     *       attachment_id 置 NULL，item_key／保管編號／雜湊快照保留，
     *       證明明細另有原識別。</li>
     *   <li>voucher_signatures（傳票簽核列）：隨傳票刪除（屬帳冊
     *       本體；快照雜湊已含簽核列）。</li>
     *   <li>fixed_assets.disposal_voucher_id、depreciation_usage_history
     *       .voucher_id、year_end_closings.voucher_id／reverse_voucher_id：
     *       置 NULL，資產／用量／年結歷史列保留。</li>
     *   <li>vouchers.reversed_id（存續傳票指向被銷毀傳票）：置 NULL，
     *       存續傳票本身不動（其摘要／審計仍可查沖銷事實）。</li>
     *   <li>audit_log、destruction_log、destruction_certificates、
     *       retention_closing、fiscal_periods、report_notes：不刪，
     *       保留證明與審計摘要（報表不可再產，附註列不構成報表）。</li>
     * </ul>
     */
    private ExecutionResult executeLedgerItems(DestructionBatch batch, String norm,
                                               Path backupPath, String backupSha) {
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                // 交易內再驗（與備份後重驗同條件，原子性內完成）。
                assertBatchStillEligible(conn, batch);
                List<DestructionItem> openItems = listItems(conn, batch.id()).stream()
                        .filter(i -> "PENDING".equals(i.status())
                                || "FAILED".equals(i.status()))
                        .toList();
                if (openItems.isEmpty()) {
                    throw new BusinessException("帳冊銷毀批次 [" + batch.id()
                            + "] 無未銷毀項目，拒絕執行");
                }
                List<Long> voucherIds = new ArrayList<>();
                for (DestructionItem item : openItems) {
                    voucherIds.add(Long.parseLong(item.itemKey().substring(2)));
                }
                String inList = voucherIds.stream().map(String::valueOf)
                        .collect(java.util.stream.Collectors.joining(","));

                // 核心保護 trigger 必須存在，擷取原定義後受控停用。
                Map<String, String> droppedTriggers = new LinkedHashMap<>();
                for (String trigger : List.of("trg_voucher_no_delete",
                        "trg_voucher_no_update", "trg_entry_no_delete_on_posted")) {
                    String sql = triggerSql(conn, trigger);
                    if (sql == null) {
                        throw new BusinessException("傳票保護 trigger " + trigger
                                + " 不存在，帳套完整性異常，拒絕帳冊銷毀");
                    }
                    droppedTriggers.put(trigger, sql);
                }
                String depUsageTrigger = triggerSql(conn, "trg_dep_usage_immutable_update");
                if (depUsageTrigger != null) {
                    droppedTriggers.put("trg_dep_usage_immutable_update", depUsageTrigger);
                }
                try (Statement st = conn.createStatement()) {
                    for (String trigger : droppedTriggers.keySet()) {
                        st.execute("DROP TRIGGER IF EXISTS " + trigger);
                    }
                }

                Map<String, Integer> disposition = new LinkedHashMap<>();
                disposition.put("custodyLinksNulled", executeUpdate(conn,
                        "UPDATE custody_records SET voucher_id = NULL, attachment_id = NULL "
                                + "WHERE voucher_id IN (" + inList + ") OR attachment_id IN "
                                + "(SELECT id FROM voucher_attachments WHERE voucher_id IN ("
                                + inList + "))"));
                disposition.put("priorDestructionItemLinksNulled", executeUpdate(conn,
                        "UPDATE destruction_batch_items SET voucher_id = NULL, "
                                + "attachment_id = NULL WHERE batch_id <> ? AND "
                                + "(voucher_id IN (" + inList + ") OR attachment_id IN "
                                + "(SELECT id FROM voucher_attachments WHERE voucher_id IN ("
                                + inList + ")))", batch.id()));
                disposition.put("voucherSignaturesDeleted", tableExists(conn, "voucher_signatures")
                        ? executeUpdate(conn, "DELETE FROM voucher_signatures "
                                + "WHERE voucher_id IN (" + inList + ")") : 0);
                disposition.put("fixedAssetDisposalLinksNulled",
                        tableExists(conn, "fixed_assets")
                                && columnExists(conn, "fixed_assets", "disposal_voucher_id")
                                ? executeUpdate(conn, "UPDATE fixed_assets "
                                        + "SET disposal_voucher_id = NULL "
                                        + "WHERE disposal_voucher_id IN (" + inList + ")") : 0);
                disposition.put("depreciationUsageLinksNulled",
                        tableExists(conn, "depreciation_usage_history")
                                ? executeUpdate(conn, "UPDATE depreciation_usage_history "
                                        + "SET voucher_id = NULL WHERE voucher_id IN ("
                                        + inList + ")") : 0);
                int yearEndNulled = 0;
                if (tableExists(conn, "year_end_closings")) {
                    yearEndNulled += executeUpdate(conn, "UPDATE year_end_closings "
                            + "SET voucher_id = NULL WHERE voucher_id IN (" + inList + ")");
                    if (columnExists(conn, "year_end_closings", "reverse_voucher_id")) {
                        yearEndNulled += executeUpdate(conn, "UPDATE year_end_closings "
                                + "SET reverse_voucher_id = NULL "
                                + "WHERE reverse_voucher_id IN (" + inList + ")");
                    }
                }
                disposition.put("yearEndClosingLinksNulled", yearEndNulled);
                disposition.put("survivingReversalLinksNulled", executeUpdate(conn,
                        "UPDATE vouchers SET reversed_id = NULL WHERE reversed_id IN ("
                                + inList + ") AND id NOT IN (" + inList + ")"));
                disposition.put("destroyedAttachmentRowsCascadeDeleted", countQuery(conn,
                        "SELECT COUNT(*) FROM voucher_attachments WHERE voucher_id IN ("
                                + inList + ")"));
                disposition.put("entriesDeleted", executeUpdate(conn,
                        "DELETE FROM voucher_entries WHERE voucher_id IN (" + inList + ")"));
                int vouchersDeleted = executeUpdate(conn,
                        "DELETE FROM vouchers WHERE id IN (" + inList + ")");
                if (vouchersDeleted != voucherIds.size()) {
                    throw new BusinessException("帳冊銷毀傳票刪除筆數不符（預期 "
                            + voucherIds.size() + "、實際 " + vouchersDeleted
                            + "），整筆回滾");
                }
                disposition.put("vouchersDeleted", vouchersDeleted);

                // 以原定義重建 trigger，保護回復後才提交。
                try (Statement st = conn.createStatement()) {
                    for (String sql : droppedTriggers.values()) {
                        st.execute(sql);
                    }
                }
                assertForeignKeyCheck(conn);

                String executedAt = now();
                for (DestructionItem item : openItems) {
                    updateItemDestroyed(conn, item.id(), executedAt, null);
                }
                List<DestructionItem> allItems = listItems(conn, batch.id());
                int totalDestroyed = (int) allItems.stream()
                        .filter(i -> "DESTROYED".equals(i.status())).count();
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE destruction_batches SET status = ?, executed_by = ?, "
                        + "executed_at = ?, backup_path = ?, backup_sha256 = ? WHERE id = ?")) {
                    ps.setString(1, STATUS_EXECUTED);
                    ps.setString(2, norm);
                    ps.setString(3, executedAt);
                    ps.setString(4, backupPath.toString());
                    ps.setString(5, backupSha);
                    ps.setString(6, batch.id());
                    ps.executeUpdate();
                }
                StringBuilder dispositionText = new StringBuilder(
                        "ledgerDisposition fiscalYear=").append(batch.fiscalYear())
                        .append("; basis=BOOK_10Y; closingBasis=REGISTERED");
                disposition.forEach((k, v) -> dispositionText.append("; ")
                        .append(k).append('=').append(v));
                dispositionText.append("; reportHistory=NOT_REPRODUCIBLE"
                        + "（該年度試算表／財務報表／總分類帳不可再產，附註勾稽與"
                        + "稅務匯出該年度資料不可再組裝，比較期上期欄位為空；"
                        + "僅保留本證明、審計鏈與銷毀前備份保存期間內回復窗口）");
                long certificateId = insertCertificate(conn, batch, norm, executedAt,
                        backupPath, backupSha, STATUS_EXECUTED,
                        openItems.size(), 0, allItems, dispositionText.toString());
                upsertLedgerDestructionLog(conn, batch);
                backupService.recordPreDestructionBackupExecuted(
                        conn, batch.id(), backupPath, backupSha, executedAt);
                auditDao.log(conn, "DESTROY_EXECUTE", "destruction_batches",
                        certificateId, norm,
                        "batchId=" + batch.id() + "; status=" + batch.status(),
                        "batchId=" + batch.id() + "; batchType=" + batch.batchType()
                                + "; fiscalYear=" + batch.fiscalYear()
                                + "; requestedBy=" + batch.requestedBy()
                                + "; approvedBy=" + batch.approvedBy()
                                + "; executedBy=" + norm
                                + "; destroyedThisRun=" + openItems.size()
                                + "; failed=0; backup=" + backupPath
                                + "; certificateId=" + certificateId
                                + "; " + dispositionText);
                conn.commit();
                return new ExecutionResult(batch.id(), STATUS_EXECUTED, openItems.size(),
                        0, totalDestroyed, backupPath, certificateId, allItems);
            } catch (Exception e) {
                conn.rollback();
                // P1：執行中止、未銷毀任何傳票，本份銷毀前備份標記未
                // 對應實際銷毀，納入 90 天到期清理（批次維持 APPROVED）。
                backupService.markPreDestructionBackupExecutionAborted(
                        batch.id(), backupPath, backupSha, now(), norm);
                if (e instanceof BusinessException be) {
                    retentionService.logDestructionDenied("BOOK",
                            "batchId=" + batch.id(), norm, be.getMessage());
                    throw be;
                }
                throw new BusinessException("帳冊銷毀執行失敗（整筆回滾，未銷毀任何傳票）: "
                        + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (BusinessException e) {
            throw e;
        } catch (SQLException e) {
            throw new BusinessException("帳冊銷毀執行失敗: " + e.getMessage(), e);
        }
    }

    private static String triggerSql(Connection conn, String trigger) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT sql FROM sqlite_master WHERE type = 'trigger' AND name = ?")) {
            ps.setString(1, trigger);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static int executeUpdate(Connection conn, String sql, String... params)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setString(i + 1, params[i]);
            }
            return ps.executeUpdate();
        }
    }

    private static void assertForeignKeyCheck(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA foreign_key_check")) {
            if (rs.next()) {
                throw new BusinessException("帳冊銷毀後 foreign_key_check 違規：table="
                        + rs.getString(1) + " rowid=" + rs.getString(2)
                        + " parent=" + rs.getString(3) + "，整筆回滾");
            }
        }
    }

    /** 帳冊銷毀同步 destruction_log（data_type=BOOK，retention_years=10）。 */
    private void upsertLedgerDestructionLog(Connection conn, DestructionBatch batch)
            throws SQLException {
        retentionService.ensureTables(conn);
        String targetRef = "ledger:" + batch.fiscalYear();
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
                "SELECT id FROM destruction_log WHERE data_type = 'BOOK' AND target_ref = ?")) {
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
                    + "fiscal_year = ?, retention_years = 10, "
                    + "closing_completion_date = ? WHERE id = ?")) {
                ps.setString(1, batch.id());
                ps.setInt(2, batch.fiscalYear());
                ps.setString(3, closing);
                ps.setLong(4, existingId);
                ps.executeUpdate();
            }
        } else {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO destruction_log (batch_id, data_type, target_ref, "
                    + "fiscal_year, record_date, closing_completion_date, reason, "
                    + "approved_by, status, retention_years) "
                    + "VALUES (?,?,?,?,NULL,?,?,?,'EXECUTED',10)")) {
                ps.setString(1, batch.id());
                ps.setString(2, "BOOK");
                ps.setString(3, targetRef);
                ps.setInt(4, batch.fiscalYear());
                ps.setString(5, closing);
                ps.setString(6, batch.reason());
                ps.setString(7, batch.approvedBy());
                ps.executeUpdate();
            }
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

    /**
     * 執行單一簽名項目（L5）：圖檔雜湊與申請快照相符才覆寫刪除，
     * 版本列標記已銷毀（trigger 僅允許此一次性標記），不物理刪列。
     * 執行當下再驗未被引用（備份後重驗與逐項執行之間的競態防護）。
     */
    private void destroySignatureItem(DestructionBatch batch, DestructionItem item,
                                      String norm) throws Exception {
        SignatureRow row;
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            row = loadSignatureRow(conn, item.signatureId());
            if (row == null) {
                throw new BusinessException("簽名版本紀錄不存在（ID: " + item.signatureId() + "）");
            }
            if (row.destroyedAt() != null) {
                if (batch.id().equals(row.destructionBatchId())) {
                    markItemDestroyed(item.id());
                    return;
                }
                throw new BusinessException("簽名版本 " + row.username() + " v" + row.version()
                        + " 已於批次 [" + row.destructionBatchId() + "] 銷毀，拒絕重複銷毀");
            }
            assertSignatureUnreferenced(conn, row);
        }
        if (!row.storedPath().equals(item.storedPath())) {
            throw new BusinessException("簽名圖檔儲存路徑與申請快照不一致（快照："
                    + item.storedPath() + "，現行：" + row.storedPath() + "），拒絕銷毀");
        }
        if (!row.sha256Hex().equalsIgnoreCase(item.sha256Hex())) {
            throw new BusinessException("簽名圖檔雜湊紀錄與申請快照不一致，拒絕銷毀");
        }
        Path path = Paths.get(row.storedPath());
        boolean alreadyMissing = !Files.exists(path, LinkOption.NOFOLLOW_LINKS);
        if (!alreadyMissing) {
            if (Files.isSymbolicLink(path)
                    || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new BusinessException("簽名圖檔非一般檔案或為符號連結，拒絕銷毀: " + path);
            }
            com.ledger.config.TenantPathResolver.assertNoSymlinkOrJunction(
                    path.toAbsolutePath().normalize(),
                    AttachmentService.getAttachmentsRoot());
            String actual = AttachmentService.sha256Hex(path);
            if (!item.sha256Hex().equalsIgnoreCase(actual)) {
                throw new BusinessException("簽名圖檔雜湊與申請快照不符（疑似竄改或更換），拒絕銷毀");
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
                        "UPDATE user_signatures SET destroyed_at = ?, destroyed_by = ?, "
                        + "destruction_batch_id = ? WHERE id = ? AND destroyed_at IS NULL")) {
                    ps.setString(1, destroyedAt);
                    ps.setString(2, norm);
                    ps.setString(3, batch.id());
                    ps.setLong(4, item.signatureId());
                    updated = ps.executeUpdate();
                }
                if (updated != 1) {
                    throw new BusinessException("簽名版本狀態已變更，標記銷毀中止（ID: "
                            + item.signatureId() + "）");
                }
                updateItemDestroyed(conn, item.id(), destroyedAt,
                        alreadyMissing ? "圖檔於執行前已不存在，僅標記銷毀" : null);
                upsertSignatureDestructionLog(conn, batch, item);
                auditDao.log(conn, "SIGNATURE_DESTROY", "user_signatures",
                        item.signatureId(), norm,
                        "username=" + item.signatureUsername()
                                + "; version=" + item.signatureVersion()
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

    /** 簽名銷毀同步 destruction_log（data_type=SIGNATURE，無會計年度／保存年限）。 */
    private void upsertSignatureDestructionLog(Connection conn, DestructionBatch batch,
                                               DestructionItem item) throws SQLException {
        retentionService.ensureTables(conn);
        String targetRef = "signature:" + item.signatureId();
        Long existingId = null;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM destruction_log WHERE data_type = 'SIGNATURE' AND target_ref = ?")) {
            ps.setString(1, targetRef);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    existingId = rs.getLong(1);
                }
            }
        }
        if (existingId != null) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE destruction_log SET batch_id = ?, status = 'EXECUTED' WHERE id = ?")) {
                ps.setString(1, batch.id());
                ps.setLong(2, existingId);
                ps.executeUpdate();
            }
        } else {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO destruction_log (batch_id, data_type, target_ref, "
                    + "fiscal_year, record_date, closing_completion_date, reason, "
                    + "approved_by, status, retention_years) "
                    + "VALUES (?,?,?,NULL,NULL,NULL,?,?,'EXECUTED',NULL)")) {
                ps.setString(1, batch.id());
                ps.setString(2, "SIGNATURE");
                ps.setString(3, targetRef);
                ps.setString(4, batch.reason());
                ps.setString(5, batch.approvedBy());
                ps.executeUpdate();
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
        return insertCertificate(conn, batch, norm, executedAt, backupPath, backupSha,
                resultStatus, destroyedThisRun, failed, allItems, null);
    }

    private long insertCertificate(Connection conn, DestructionBatch batch, String norm,
                                   String executedAt, Path backupPath, String backupSha,
                                   String resultStatus, int destroyedThisRun, int failed,
                                   List<DestructionItem> allItems, String extraDetails)
            throws SQLException {
        StringBuilder details = new StringBuilder();
        for (DestructionItem item : allItems) {
            if (details.length() > 0) {
                details.append('\n');
            }
            details.append("itemKey=").append(item.itemKey())
                    .append("; type=").append(item.itemType())
                    .append("; attachmentId=").append(item.attachmentId())
                    .append("; custodyId=").append(item.custodyId())
                    .append("; signatureId=").append(item.signatureId())
                    .append("; signatureUsername=").append(item.signatureUsername())
                    .append("; signatureVersion=").append(item.signatureVersion())
                    .append("; custodyNo=").append(item.custodyNo())
                    .append("; voucherId=").append(item.voucherId())
                    .append("; file=").append(item.fileName())
                    .append("; sha256=").append(item.sha256Hex())
                    .append("; status=").append(item.status());
            if (item.errorMessage() != null) {
                details.append("; note=").append(item.errorMessage());
            }
        }
        if (extraDetails != null && !extraDetails.isBlank()) {
            if (details.length() > 0) {
                details.append('\n');
            }
            details.append(extraDetails);
        }
        String prevHash = "GENESIS";
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT hash FROM destruction_certificates ORDER BY id DESC LIMIT 1")) {
            if (rs.next() && rs.getString(1) != null && !rs.getString(1).isBlank()) {
                prevHash = rs.getString(1);
            }
        }
        String canonical = prevHash + "|" + batch.id() + "|" + batch.batchType()
                + "|" + batch.fiscalYear()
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

    // ---------- 銷毀前備份保存政策（O 批） ----------

    /**
     * 列出銷毀前備份標記（含批次關聯、執行時間、保存／刪除狀態；
     * 僅 CHECKER）。供提前刪除前呈現與人工複核。
     */
    public List<BackupService.PreDestructionBackupInfo> listPreDestructionBackups(
            String operator) {
        return backupService.listPreDestructionBackups(operator);
    }

    /**
     * 到期前提前刪除某批次全部保存中的銷毀前備份（O 批）：僅
     * CHECKER、理由必填（服務層強制），覆寫（fsync）刪除含
     * sidecar 與異地副本並逐份寫審計；銷毀證明不變。於銷毀鎖內
     * 執行，避免與執行中銷毀競態刪除其執行前備份；批次尚未執行
     * 時刪除亦安全（日後執行會重新備份並重新標記）。
     *
     * @return 刪除的份數
     */
    public int deletePreDestructionBackupsEarly(String batchId, String reason,
                                                String operator) {
        String norm = requireChecker(operator, "提前刪除銷毀前備份");
        if (reason == null || reason.isBlank()) {
            throw new BusinessException("提前刪除銷毀前備份必須填寫理由（將寫入審計）");
        }
        synchronized (DESTRUCTION_LOCK) {
            return backupService.deletePreDestructionBackupsEarly(batchId, reason, norm);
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
                "SELECT id, batch_type, fiscal_year, reason, requested_by, requested_at, status, "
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
                         "SELECT id, batch_type, fiscal_year, reason, requested_by, requested_at, status, "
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
                + "sha256_hex, status, error_message, destroyed_at, signature_id, "
                + "signature_username, signature_version "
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
        return new DestructionBatch(rs.getString("id"), rs.getString("batch_type"),
                rs.getInt("fiscal_year"),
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
        long signatureVal = rs.getLong("signature_id");
        Long signatureId = rs.wasNull() ? null : signatureVal;
        int signatureVersionVal = rs.getInt("signature_version");
        Integer signatureVersion = rs.wasNull() ? null : signatureVersionVal;
        return new DestructionItem(rs.getLong("id"), rs.getString("batch_id"),
                rs.getString("item_key"), rs.getString("item_type"),
                attachmentId, custodyId, voucherId, rs.getString("voucher_date"),
                rs.getString("custody_no"), rs.getString("file_name"),
                rs.getString("stored_path"), rs.getString("sha256_hex"),
                rs.getString("status"), rs.getString("error_message"),
                rs.getString("destroyed_at"), signatureId,
                rs.getString("signature_username"), signatureVersion);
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
