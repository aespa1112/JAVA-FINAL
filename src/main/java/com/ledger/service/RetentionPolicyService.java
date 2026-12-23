package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.FiscalPeriod;
import com.ledger.model.OperatorRole;
import com.ledger.policy.RetentionPolicy;
import java.sql.*;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 保存年限與銷毀核准閘門。
 *
 * <p>法源（僅引用已驗證條文）：商業會計法第 38 條 — 會計憑證保存 5 年，
 * 會計帳簿及財務報表保存 10 年；保存年限自「年度決算程序辦理終了之日」起算，
 * 未了結事項除外（其保存年限自該事項了結之日起算）。</p>
 *
 * <p>本系統的落實方式（皆可測試）：</p>
 * <ul>
 *   <li><b>起算日＝年度決算程序辦理終了日</b>（商業會計法第 38 條原文）：
 *       每會計年度的決算終了日登記於 {@code retention_closing} 表
 *       （{@link #getClosingCompletionDate(int)}），未登記者以次年 6 月 30 日
 *       （股東常會承認財務報表期限）為預設值。合格日為
 *       {@code 決算終了日 + 保存年數} 之「翌日」起（嚴格大於），
 *       例如 2025 年度憑證（5 年，決算終了日 2026-06-30）須到 2031-07-01 才合格，
 *       2031-06-30 仍不合格。一律不用「紀錄建立日」起算，
 *       亦不再以會計年度終了日（12 月 31 日）起算。</li>
 *   <li><b>未了結事項（unsettled）定義</b>（查無資料時一律視為未了結，fail-closed）：
 *       <ul>
 *         <li>VOUCHER：傳票狀態非 POSTED（草稿／作廢）；或其所屬會計期間未結帳（OPEN）；
 *             或存在一張狀態為 DRAFT 的紅字沖銷傳票（沖銷未完成）；或查無該傳票。</li>
 *         <li>BOOK／REPORT／AUDIT_LOG：該年度任一月份期間未結帳（OPEN），
 *             或該年度尚無任何期間紀錄（年度未建立／未結帳）；或無法判定年度。</li>
 *         <li>未知資料類型：一律視為未了結。</li>
 *       </ul>
 *       此定義未窮盡所有實務上的「未了結」（如訴訟、稅務查核、主管機關調查等
 *       外部事項無系統內狀態可查）；外部未了結事項須由人工在銷毀核准時另行確認，
 *       本服務不宣稱能自動偵測。</li>
 *   <li><b>銷毀核准四要件</b>：年限屆滿、未了結＝否、該年度已登記實際決算完成日、核准人為 CHECKER（會計師／審核人）
 *       且理由非空。任一要件不符即拒絕，不寫入 destruction_log；
 *       拒絕時另寫一筆 {@code DESTROY_DENIED} 審計日誌（盡力而為，失敗不掩蓋原錯誤）。</li>
 *   <li><b>銷毀本身</b>：本服務做「核准紀錄」與閘門判定，不實際刪除業務資料。
 *       實際銷毀（J 批，schema v13）由 DestructionExecutionService 執行：
 *       雙人核准（申請≠核准）、執行前自動加密備份、僅刪附件檔案與保管
 *       索引對應（標記 DESTROYED 留痕，傳票／分錄列保留），申請／核准／
 *       執行三時點皆以 {@link #requireDestructionGateForYear} 重新驗證閘門；
 *       已過帳憑證另受資料庫 trigger（禁止刪除／修改）保護，只能以紅字沖銷更正。</li>
 * </ul>
 *
 * <p>程式內刪除／銷毀路徑盤點（2026-12-10）：</p>
 * <ul>
 *   <li>{@code VoucherDao.deleteDraft} — 僅刪 DRAFT 草稿（未過帳、保存時鐘尚未起算，
 *       非第 38 條所稱已成立之憑證），且由 VoucherService.deleteDraft 限定 MAKER
 *       與 DRAFT 狀態，已過帳憑證另有 trigger 攔截。非保留紀錄之銷毀。</li>
 *   <li>{@code AttachmentService.deleteAttachment} — DRAFT 傳票附件可直接刪；
 *       三參數核准銷毀 overload（J 批起封堵單人實際刪除，僅做閘門檢查後
 *       導向 DestructionExecutionService 雙人批次流程）。</li>
 *   <li>其餘 DELETE 皆為同一筆草稿更新時重建分錄（VoucherDao.updateDraft 內的
 *       voucher_entries 重建），非紀錄銷毀。</li>
 * </ul>
 *
 * <p><b>P0-05 銷毀閘門政策（2026-12-11，決定：未登錄實際完成日者直接拒絕）</b>：
 * 未登錄實際決算完成日之年度，保存起算預設值（次年 6 月 30 日）僅為「顯示／試算用
 * fallback」，不得在銷毀閘門上實質等同實際完成日。銷毀核准時，若該年度尚未登記
 * 實際決算完成日，一律拒絕（不寫入 destruction_log），錯誤訊息須明確指出該年度
 * 尚未登記實際決算完成日、須先登記後再申請銷毀；正確做法是以
 * {@link #recordAnnualClosingCompletion} 登記實際決算完成日後再申請銷毀。
 * 純時間查詢（{@link #isEligibleForDestruction}、
 * {@link #retentionExpiryDate}）仍以預設值計算供顯示與試算，惟其結果不得單獨作為
 * 銷毀依據。2026-12-11 之前曾短暫採方案 (b)「允許但標示」並寫入
 * {@code DESTROY_APPROVED_WITH_DEFAULT_DATE} 審計紀錄者，為歷史紀錄，不再產生；
 * 決算完成日事後登錄不改變已核准銷毀的效力，須另以人工覆核。</p>
 */
public class RetentionPolicyService {

    /**
     * 核准紀錄僅代表法定保存期限已滿且完成銷毀核准，不等同於實體檔案／資料列已實際執行銷毀。
     */
    public static final String STATUS_APPROVED_PENDING_EXECUTION = "APPROVED_PENDING_EXECUTION";

    private static final Object CLOSING_LOCK = new Object();
    private static final Object DESTRUCTION_LOCK = new Object();

    public record Policy(String dataType, int years, String description) {}
    public record DestructionRecord(long id, String dataType, String targetRef, String reason,
                                    String approvedBy, String createdAt,
                                    Integer fiscalYear, Integer retentionYears,
                                    String batchId, LocalDate recordDate,
                                    LocalDate closingCompletionDate, String status) {
        /** 相容舊版 6 欄位建構。 */
        public DestructionRecord(long id, String dataType, String targetRef, String reason,
                                 String approvedBy, String createdAt) {
            this(id, dataType, targetRef, reason, approvedBy, createdAt, null, null,
                    null, null, null, STATUS_APPROVED_PENDING_EXECUTION);
        }
        /** 相容舊版 8 欄位建構（fiscalYear／retentionYears）。 */
        public DestructionRecord(long id, String dataType, String targetRef, String reason,
                                 String approvedBy, String createdAt,
                                 Integer fiscalYear, Integer retentionYears) {
            this(id, dataType, targetRef, reason, approvedBy, createdAt, fiscalYear, retentionYears,
                    null, null, null, STATUS_APPROVED_PENDING_EXECUTION);
        }
    }
    public record ClosingCompletion(int fiscalYear, LocalDate completionDate, String recordedBy, String recordedAt) {}
    public record ClosingCompletionCorrection(long id, int fiscalYear, LocalDate oldCompletionDate,
                                              LocalDate newCompletionDate, String reason,
                                              String correctedBy, String correctedAt) {}

    private static final Pattern LEADING_YEAR = Pattern.compile("^(\\d{4})\\b");

    private final AuditDao auditDao;
    private final FiscalPeriodDao periodDao;

    public RetentionPolicyService() {
        this(new AuditDao(), new FiscalPeriodDao());
    }

    public RetentionPolicyService(AuditDao auditDao, FiscalPeriodDao periodDao) {
        this.auditDao = auditDao;
        this.periodDao = periodDao;
    }

    public void ensureTables(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS retention_policy (" +
                "data_type TEXT PRIMARY KEY, " +
                "retain_years INTEGER NOT NULL, " +
                "description TEXT)"
            );
            // v6：每會計年度之決算程序辦理終了日（商業會計法第 38 條起算日）。
            // 未登記者以次年 6 月 30 日為預設值（見 RetentionPolicy）。
            st.execute(
                "CREATE TABLE IF NOT EXISTS retention_closing (" +
                "fiscal_year INTEGER PRIMARY KEY, " +
                "closing_completed_date TEXT NOT NULL)"
            );
            st.execute(
                "CREATE TABLE IF NOT EXISTS destruction_log (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "data_type TEXT NOT NULL, " +
                "target_ref TEXT NOT NULL, " +
                "reason TEXT NOT NULL, " +
                "approved_by TEXT NOT NULL, " +
                "created_at TEXT NOT NULL DEFAULT (datetime('now','localtime')), " +
                "fiscal_year INTEGER, " +
                "retention_years INTEGER)"
            );
            // v7：年度決算終了日更正歷程（P7，port 自 r13）
            st.execute(
                "CREATE TABLE IF NOT EXISTS annual_closing_completion_history (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "fiscal_year INTEGER NOT NULL, " +
                "old_completion_date TEXT NOT NULL, " +
                "new_completion_date TEXT NOT NULL, " +
                "reason TEXT NOT NULL, " +
                "corrected_by TEXT NOT NULL, " +
                "corrected_at TEXT NOT NULL DEFAULT (datetime('now','localtime')))"
            );
            ensureDestructionColumns(conn);
            st.execute("INSERT OR IGNORE INTO retention_policy VALUES ('VOUCHER', 5, '會計憑證（記帳憑證／原始憑證）')");
            st.execute("INSERT OR IGNORE INTO retention_policy VALUES ('BOOK', 10, '會計帳簿')");
            st.execute("INSERT OR IGNORE INTO retention_policy VALUES ('REPORT', 10, '財務報表')");
            st.execute("INSERT OR IGNORE INTO retention_policy VALUES ('AUDIT_LOG', 10, '審計日誌')");
        }
    }

    /** 冪等補欄：舊版 destruction_log 若缺少新欄位，在此補上（v7 批次／狀態欄位）。 */
    private static void ensureDestructionColumns(Connection conn) throws SQLException {
        java.util.Set<String> cols = new java.util.HashSet<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(destruction_log)")) {
            while (rs.next()) {
                cols.add(rs.getString("name").toLowerCase());
            }
        }
        try (Statement st = conn.createStatement()) {
            if (!cols.contains("fiscal_year")) {
                st.execute("ALTER TABLE destruction_log ADD COLUMN fiscal_year INTEGER");
            }
            if (!cols.contains("retention_years")) {
                st.execute("ALTER TABLE destruction_log ADD COLUMN retention_years INTEGER");
            }
            if (!cols.contains("batch_id")) {
                st.execute("ALTER TABLE destruction_log ADD COLUMN batch_id TEXT NOT NULL DEFAULT 'LEGACY-BATCH'");
            }
            if (!cols.contains("record_date")) {
                st.execute("ALTER TABLE destruction_log ADD COLUMN record_date TEXT");
            }
            if (!cols.contains("closing_completion_date")) {
                st.execute("ALTER TABLE destruction_log ADD COLUMN closing_completion_date TEXT");
            }
            if (!cols.contains("status")) {
                st.execute("ALTER TABLE destruction_log ADD COLUMN status TEXT NOT NULL DEFAULT '" + STATUS_APPROVED_PENDING_EXECUTION + "'");
            }
        }
        // UNIQUE(data_type, target_ref)：重複銷毀核准防護；既有重複資料時 best-effort
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_unique_target "
                    + "ON destruction_log (data_type, target_ref)");
        } catch (SQLException ignored) {
            // 既有重複資料：索引無法建立，程式層 pre-check 仍可防護
        }
    }

    public List<Policy> listPolicies() {
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            List<Policy> list = new ArrayList<>();
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT data_type, retain_years, description FROM retention_policy")) {
                while (rs.next()) {
                    list.add(new Policy(rs.getString(1), rs.getInt(2), rs.getString(3)));
                }
            }
            return list;
        } catch (SQLException e) {
            throw new BusinessException("查詢保存政策失敗: " + e.getMessage(), e);
        }
    }

    /** 會計年度終了日：該年 12 月 31 日（僅為會計年度終了，非保存年限起算日；起算日為決算程序終了日，見 {@link RetentionPolicy}）。 */
    public static LocalDate fiscalYearEnd(int fiscalYear) {
        return RetentionPolicy.fiscalYearEnd(fiscalYear);
    }

    /**
     * 某會計年度的決算程序辦理終了日（商業會計法第 38 條保存年限起算日）。
     * 已登記者回傳登記值；未登記者回傳預設值次年 6 月 30 日
     * （股東常會承認財務報表期限）。
     *
     * <p>P0-05：此預設值僅為顯示／試算用的 fallback；銷毀核准時未登錄年度一律拒絕，
     * 不以此預設值起算核准。呼叫端如需區分「已登記實際完成日」與「未登錄（顯示預設值）」，請用
     * {@link #getAnnualClosingCompletionDate(int)}（未登錄回傳 null）或
     * {@link #isClosingCompletionDateRegistered(int)}。</p>
     */
    public LocalDate getClosingCompletionDate(int fiscalYear) {
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            return getClosingCompletionDate(conn, fiscalYear);
        } catch (SQLException e) {
            throw new BusinessException("查詢決算程序終了日失敗: " + e.getMessage(), e);
        }
    }

    /** {@link #getClosingCompletionDate(int)} 的共用 Connection 版本。 */
    public LocalDate getClosingCompletionDate(Connection conn, int fiscalYear) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT closing_completed_date FROM retention_closing WHERE fiscal_year = ?")) {
            ps.setInt(1, fiscalYear);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return LocalDate.parse(rs.getString(1));
                }
            }
        }
        return RetentionPolicy.closingCompletionDateDefault(fiscalYear);
    }

    /**
     * 該年度是否已登錄「實際」決算程序完成日（P0-05 區分用）。
     * 未登錄者回傳 false，此時 {@link #getClosingCompletionDate(int)} 回傳的次年
     * 6 月 30 日僅為顯示用預設值，不得視為實際完成日。
     */
    public boolean isClosingCompletionDateRegistered(int fiscalYear) {
        return getAnnualClosingCompletionDate(fiscalYear) != null;
    }

    /**
     * 登記某會計年度的決算程序辦理終了日（實際股東常會承認財務報表之日）。
     * 決算程序不可能在該會計年度終了前完成，故終了日不得早於該年 12 月 31 日
     * （12 月 31 日當日可接受，與 {@link #recordAnnualClosingCompletion} 同一規則）。
     *
     * <p>P0-05 舊 API 封堵：本方法現為正式寫入路徑，僅 CHECKER 可呼叫
     * （以 {@link SessionContext#requireOperatorRole} 強制，與
     * {@link #recordAnnualClosingCompletion} 同一白名單）；已登錄之年度禁止直接覆寫，
     * 須走 {@link #correctAnnualClosingCompletion} 正式更正流程（留存原因與歷程），
     * 否則以預設值／舊值覆寫實際完成日將無聲改寫保存起算日。未登錄者以 INSERT 登記，
     * 不再以 upsert 覆寫。</p>
     */
    public void setClosingCompletionDate(int fiscalYear, LocalDate closingCompletedDate, String operator) {
        if (closingCompletedDate == null) {
            throw new BusinessException("決算程序終了日不可為空");
        }
        if (closingCompletedDate.isBefore(RetentionPolicy.fiscalYearEnd(fiscalYear))) {
            throw new BusinessException("決算程序終了日不得早於會計年度終了日 "
                    + RetentionPolicy.fiscalYearEnd(fiscalYear) + "，實際為: " + closingCompletedDate);
        }
        if (operator == null || operator.isBlank()) {
            throw new BusinessException("設定決算程序終了日須指定操作人");
        }
        SessionContext.requireOperatorRole(operator, "權限不足：僅會計師（CHECKER）可登記決算程序終了日",
                OperatorRole.CHECKER);
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            // P0-05：舊 API 亦須檢查未結事項（與 recordAnnualClosingCompletion 一致），
            // 含該年度未過帳草稿傳票；有未結事項時拒絕登記。
            if (hasUnsettledMattersForYear(conn, fiscalYear)) {
                throw new BusinessException("會計年度 " + fiscalYear + " 仍有未結會計事項或未過帳草稿，不得登記決算完成日");
            }
            LocalDate existing = getAnnualClosingCompletionDate(conn, fiscalYear);
            if (existing != null) {
                throw new BusinessException("會計年度 " + fiscalYear + " 已登錄決算完成日（" + existing
                        + "），禁止直接覆寫；如需更正請使用 correctAnnualClosingCompletion 並留存原因");
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO retention_closing (fiscal_year, closing_completed_date) VALUES (?, ?)")) {
                ps.setInt(1, fiscalYear);
                ps.setString(2, closingCompletedDate.toString());
                ps.executeUpdate();
            }
        } catch (BusinessException e) {
            throw e;
        } catch (SQLException e) {
            throw new BusinessException("登記決算程序終了日失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 登記年度決算程序辦理終了日期（port 自 r13，寫入 main 的 {@code retention_closing} 表）。
     * 僅 CHECKER 可登錄；已登錄之年度不得直接覆寫或縮短（須走
     * {@link #correctAnnualClosingCompletion} 並留存原因）；該年度仍有未結年結事項時拒絕。
     * 完成日不得早於該會計年度終了日（12 月 31 日當日可接受，與 r13 一致；
     * 與 {@link #setClosingCompletionDate} 同一規則）。
     */
    public void recordAnnualClosingCompletion(int fiscalYear, LocalDate completionDate, String operator) {
        String norm = SessionContext.resolveOperator(operator);
        if (OperatorRole.resolve(norm) != OperatorRole.CHECKER) {
            throw new BusinessException("權限不足：僅會計師（CHECKER）可登錄年度決算程序完成日");
        }
        if (completionDate == null) {
            throw new BusinessException("年度決算完成日不可為空");
        }
        if (completionDate.isBefore(LocalDate.of(fiscalYear, 12, 31))) {
            throw new BusinessException("年度決算程序完成日不得早於該會計年度終了日（" + fiscalYear + "-12-31）");
        }
        synchronized (CLOSING_LOCK) {
            try (Connection conn = DbManager.get()) {
                ensureTables(conn);
                if (hasUnsettledMattersForYear(conn, fiscalYear)) {
                    throw new BusinessException("會計年度 " + fiscalYear + " 仍有未結會計事項或未過帳草稿，不得標記決算程序完成");
                }
                LocalDate existing = null;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT closing_completed_date FROM retention_closing WHERE fiscal_year = ?")) {
                    ps.setInt(1, fiscalYear);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            existing = LocalDate.parse(rs.getString(1));
                        }
                    }
                }
                if (existing != null) {
                    throw new BusinessException("會計年度 " + fiscalYear + " 已登錄決算完成日（" + existing
                            + "），禁止直接覆寫或縮短保存起算日；如需更正請使用 correctAnnualClosingCompletion 並留存原因");
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO retention_closing (fiscal_year, closing_completed_date) VALUES (?, ?)")) {
                    ps.setInt(1, fiscalYear);
                    ps.setString(2, completionDate.toString());
                    ps.executeUpdate();
                }
                auditDao.log(conn, "ANNUAL_CLOSING_COMPLETE", "retention_closing", (long) fiscalYear,
                        norm, null, "fiscalYear=" + fiscalYear + "; completionDate=" + completionDate);
            } catch (BusinessException e) {
                throw e;
            } catch (SQLException e) {
                throw new BusinessException("記錄年度決算完成日失敗: " + e.getMessage(), e);
            }
        }
    }

    /**
     * 更正年度決算程序完成日（port 自 r13）：僅允許延後，嚴禁縮短已登錄之保存起算日，
     * 並記錄更正歷程與審計軌跡。歷程寫入 {@code annual_closing_completion_history}，
     * 登記值更新於 {@code retention_closing}。
     */
    public ClosingCompletionCorrection correctAnnualClosingCompletion(int fiscalYear, LocalDate newCompletionDate,
                                                                      String reason, String operator) {
        String norm = SessionContext.resolveOperator(operator);
        if (OperatorRole.resolve(norm) != OperatorRole.CHECKER) {
            throw new BusinessException("權限不足：僅會計師（CHECKER）可更正年度決算程序完成日");
        }
        if (newCompletionDate == null) {
            throw new BusinessException("更正後年度決算完成日不可為空");
        }
        if (reason == null || reason.isBlank()) {
            throw new BusinessException("更正年度決算完成日必須填具明確原因");
        }
        if (newCompletionDate.isBefore(LocalDate.of(fiscalYear, 12, 31))) {
            throw new BusinessException("更正後年度決算完成日不得早於該會計年度終了日（" + fiscalYear + "-12-31）");
        }
        synchronized (CLOSING_LOCK) {
            try (Connection conn = DbManager.get()) {
                ensureTables(conn);
                LocalDate oldDate = null;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT closing_completed_date FROM retention_closing WHERE fiscal_year = ?")) {
                    ps.setInt(1, fiscalYear);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            oldDate = LocalDate.parse(rs.getString(1));
                        }
                    }
                }
                if (oldDate == null) {
                    throw new BusinessException("會計年度 " + fiscalYear + " 尚未登錄決算完成日，請先呼叫 recordAnnualClosingCompletion");
                }
                if (newCompletionDate.isBefore(oldDate)) {
                    throw new BusinessException("禁止縮短保存起算日：更正後完成日（" + newCompletionDate
                            + "）不得早於原登錄完成日（" + oldDate + "）");
                }
                if (newCompletionDate.equals(oldDate)) {
                    throw new BusinessException("更正後完成日與原登錄完成日相同（" + oldDate + "），無需變更");
                }

                boolean originAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE retention_closing SET closing_completed_date = ? WHERE fiscal_year = ?")) {
                        ps.setString(1, newCompletionDate.toString());
                        ps.setInt(2, fiscalYear);
                        ps.executeUpdate();
                    }
                    long histId;
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO annual_closing_completion_history"
                            + "(fiscal_year, old_completion_date, new_completion_date, reason, corrected_by) VALUES (?,?,?,?,?)",
                            Statement.RETURN_GENERATED_KEYS)) {
                        ps.setInt(1, fiscalYear);
                        ps.setString(2, oldDate.toString());
                        ps.setString(3, newCompletionDate.toString());
                        ps.setString(4, reason.trim());
                        ps.setString(5, norm);
                        ps.executeUpdate();
                        try (ResultSet keys = ps.getGeneratedKeys()) {
                            histId = keys.next() ? keys.getLong(1) : 0;
                        }
                    }
                    auditDao.log(conn, "ANNUAL_CLOSING_CORRECT", "retention_closing", (long) fiscalYear,
                            norm,
                            "completionDate=" + oldDate,
                            "completionDate=" + newCompletionDate + "; reason=" + reason.trim());
                    conn.commit();
                    return new ClosingCompletionCorrection(histId, fiscalYear, oldDate, newCompletionDate,
                            reason.trim(), norm, LocalDate.now().toString());
                } catch (Exception ex) {
                    conn.rollback();
                    throw ex;
                } finally {
                    conn.setAutoCommit(originAutoCommit);
                }
            } catch (BusinessException e) {
                throw e;
            } catch (SQLException e) {
                throw new BusinessException("更正年度決算完成日失敗: " + e.getMessage(), e);
            }
        }
    }

    /** 列出某會計年度的決算完成日更正歷程（依 id 排序）。 */
    public List<ClosingCompletionCorrection> listClosingCorrections(int fiscalYear) {
        List<ClosingCompletionCorrection> list = new ArrayList<>();
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, fiscal_year, old_completion_date, new_completion_date, reason, corrected_by, corrected_at "
                    + "FROM annual_closing_completion_history WHERE fiscal_year = ? ORDER BY id")) {
                ps.setInt(1, fiscalYear);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(new ClosingCompletionCorrection(
                                rs.getLong("id"),
                                rs.getInt("fiscal_year"),
                                LocalDate.parse(rs.getString("old_completion_date")),
                                LocalDate.parse(rs.getString("new_completion_date")),
                                rs.getString("reason"),
                                rs.getString("corrected_by"),
                                rs.getString("corrected_at")));
                    }
                }
            }
        } catch (SQLException e) {
            throw new BusinessException("查詢決算完成日更正紀錄失敗: " + e.getMessage(), e);
        }
        return list;
    }

    /**
     * 某會計年度已登錄的決算程序完成日；未登錄者回傳 null（無預設值，與 r13 一致；
     * 與 {@link #getClosingCompletionDate(int)} 的次年 6 月 30 日預設值不同）。
     */
    public LocalDate getAnnualClosingCompletionDate(int fiscalYear) {
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            return getAnnualClosingCompletionDate(conn, fiscalYear);
        } catch (SQLException e) {
            throw new BusinessException("查詢年度決算完成日失敗: " + e.getMessage(), e);
        }
    }

    private static LocalDate getAnnualClosingCompletionDate(Connection conn, int fiscalYear) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT closing_completed_date FROM retention_closing WHERE fiscal_year = ?")) {
            ps.setInt(1, fiscalYear);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return LocalDate.parse(rs.getString(1));
                }
            }
        }
        return null;
    }

    /**
     * 該年度年結表是否存在未完成狀態（PENDING/DRAFT/REOPEN/REVERSED/FAILED），
     * 或該年度尚有未過帳草稿傳票（DRAFT 狀態 vouchers，P0-05 擴大檢查）。
     * 任一成立即視為未了結，阻擋 {@link #recordAnnualClosingCompletion} 登記；
     * 表不存在時視為無（舊帳套相容）。
     */
    private static boolean hasUnsettledMattersForYear(Connection conn, int fiscalYear) throws SQLException {
        boolean hasClosings = false;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='year_end_closings'")) {
            if (rs.next() && rs.getInt(1) > 0) hasClosings = true;
        }
        if (hasClosings) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT 1 FROM year_end_closings WHERE fiscal_year = ? "
                    + "AND status IN ('PENDING_DRAFT', 'DRAFT', 'REOPEN_PENDING', 'REOPEN_DRAFT', 'REVERSED', 'REOPENED', 'FAILED') "
                    + "LIMIT 1")) {
                ps.setInt(1, fiscalYear);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return true;
                }
            }
        }
        // P0-05：該年度未過帳草稿傳票亦屬未了結（舊版只查 year_end_closings，
        // 錯誤訊息卻寫「包含未過帳草稿」——現改為真的檢查）。
        boolean hasVouchers = false;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='vouchers'")) {
            if (rs.next() && rs.getInt(1) > 0) hasVouchers = true;
        }
        if (hasVouchers) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT 1 FROM vouchers WHERE status = 'DRAFT' "
                    + "AND substr(voucher_date, 1, 4) = ? LIMIT 1")) {
                ps.setString(1, String.valueOf(fiscalYear));
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return true;
                }
            }
        }
        return false;
    }

    /** 是否存在日期 ≤ recordDate 的未過帳草稿傳票（r13 式未結檢查，用於紀錄日期版銷毀評估）。 */
    private static boolean hasDraftVouchersOnOrBefore(Connection conn, LocalDate recordDate) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM vouchers WHERE status = 'DRAFT' AND voucher_date <= ? LIMIT 1")) {
            ps.setString(1, recordDate.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * 是否屆滿保存年限（純時間判斷，不含未了結檢查）。
     * 合格條件：{@code asOf} 嚴格晚於 {@code 決算程序終了日(fiscalYear) + 保存年數}。
     * 例如 2025 年度憑證（5 年，預設決算終了日 2026-06-30）：2031-06-30 不合格，
     * 2031-07-01 合格。
     *
     * <p>P0-05：本方法為純計算／顯示用，未登錄年度以預設值次年 6 月 30 日起算；
     * 其結果不得單獨作為銷毀依據。銷毀核准必須走
     * {@link #recordDestructionApproval}，未登錄實際決算完成日的年度一律拒絕核准。</p>
     */
    public boolean isEligibleForDestruction(String dataType, int fiscalYear, LocalDate asOf) {
        if (asOf == null) {
            throw new BusinessException("asOf 不可為空");
        }
        try {
            LocalDate closingDate = getClosingCompletionDate(fiscalYear);
            return RetentionPolicy.DEFAULT.isEligible(dataType, fiscalYear, closingDate, asOf);
        } catch (IllegalArgumentException e) {
            throw new BusinessException("未知資料類型，無法判定保存年限: " + dataType);
        }
    }

    /**
     * 該資料類型的法定保存年數；未知類型拋錯（fail-closed，不預設 5 年）。
     * 年數值由 {@link RetentionPolicy} 承載（與 retention_policy 種子資料一致）。
     */
    public int retentionYears(String dataType) {
        try {
            return RetentionPolicy.DEFAULT.retentionYears(dataType);
        } catch (IllegalArgumentException e) {
            throw new BusinessException("未知資料類型，無法判定保存年限: " + dataType);
        }
    }

    /**
     * 相容舊簽章：以紀錄日期的「所屬會計年度」起算（決算終了日＋年數），
     * 而非紀錄日期本身＋年數。例如 2025-01-10 的憑證在 2031-06-01 仍不合格
     * （舊演算法會誤判為合格）。
     * 另加 r13 式草稿檢查：紀錄日期之前尚有未過帳草稿者，視為未了結、不可銷毀。
     * 未知資料類型先驗證並拋錯（fail-closed）。
     */
    public boolean isEligibleForDestruction(String dataType, LocalDate recordDate, LocalDate asOf) {
        return isEligibleForDestruction(dataType, recordDate, asOf, false);
    }

    public boolean isEligibleForDestruction(String dataType, LocalDate recordDate, LocalDate asOf,
                                            boolean hasUnsettledMatters) {
        if (recordDate == null) {
            throw new BusinessException("recordDate 不可為空");
        }
        if (asOf == null) {
            throw new BusinessException("asOf 不可為空");
        }
        if (hasUnsettledMatters) {
            return false;
        }
        retentionYears(dataType); // 未知類型先驗證並拋錯
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            if (hasDraftVouchersOnOrBefore(conn, recordDate)) {
                return false;
            }
        } catch (SQLException e) {
            throw new BusinessException("銷毀資格檢查失敗: " + e.getMessage(), e);
        }
        return isEligibleForDestruction(dataType, recordDate.getYear(), asOf);
    }

    /** 屆滿日（決算程序終了日＋保存年數）；asOf 須嚴格晚於此日才合格。
     * P0-05：未登錄年度以預設值次年 6 月 30 日起算，僅供顯示／試算；
     * 銷毀核准時未登錄年度一律拒絕，不以此預設值起算核准。 */
    public LocalDate retentionExpiryDate(String dataType, int fiscalYear) {
        try {
            LocalDate closingDate = getClosingCompletionDate(fiscalYear);
            return RetentionPolicy.DEFAULT.expiryDate(dataType, fiscalYear, closingDate);
        } catch (IllegalArgumentException e) {
            throw new BusinessException("未知資料類型，無法判定保存年限: " + dataType);
        }
    }

    /**
     * 未了結檢查（DB 判定，定義見類別說明）。查無資料／無法判定年度／未知類型
     * 一律回傳 true（未了結，fail-closed）。
     */
    public boolean isUnsettled(String dataType, String targetRef) {
        try (Connection conn = DbManager.get()) {
            return isUnsettled(conn, dataType, targetRef);
        } catch (SQLException e) {
            throw new BusinessException("未了結檢查失敗: " + e.getMessage(), e);
        }
    }

    public boolean isUnsettled(Connection conn, String dataType, String targetRef) throws SQLException {
        if (dataType == null || targetRef == null || targetRef.isBlank()) {
            return true;
        }
        switch (dataType) {
            case "VOUCHER":
                return isVoucherUnsettled(conn, targetRef.trim());
            case "BOOK":
            case "REPORT":
            case "AUDIT_LOG":
                Integer year = parseLeadingYear(targetRef.trim());
                if (year == null) {
                    return true;
                }
                return isYearUnsettled(conn, year);
            default:
                return true;
        }
    }

    private boolean isVoucherUnsettled(Connection conn, String targetRef) throws SQLException {
        // targetRef 為傳票 id（數字）或傳票編號（voucher_no）。
        String status = null;
        Long periodId = null;
        Long voucherId = null;
        String sql = targetRef.matches("\\d+")
                ? "SELECT id, period_id, status FROM vouchers WHERE id = ?"
                : "SELECT id, period_id, status FROM vouchers WHERE voucher_no = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            if (targetRef.matches("\\d+")) {
                ps.setLong(1, Long.parseLong(targetRef));
            } else {
                ps.setString(1, targetRef);
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return true; // 查無傳票，視為未了結
                }
                voucherId = rs.getLong("id");
                periodId = rs.getLong("period_id");
                status = rs.getString("status");
            }
        }
        if (!"POSTED".equalsIgnoreCase(status)) {
            return true; // 草稿／作廢：未過帳即未了結
        }
        if (periodId != null) {
            FiscalPeriod period = periodDao.findById(conn, periodId).orElse(null);
            if (period == null || !period.isClosed()) {
                return true; // 所屬期間未結帳
            }
        } else {
            return true;
        }
        // 存在狀態為 DRAFT 的紅字沖銷傳票：沖銷未完成，視為未了結。
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM vouchers WHERE reversed_id = ? AND status = 'DRAFT'")) {
            ps.setLong(1, voucherId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getInt(1) > 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isYearUnsettled(Connection conn, int year) throws SQLException {
        List<FiscalPeriod> periods = periodDao.findAll(conn).stream()
                .filter(p -> p.year() == year)
                .toList();
        if (periods.isEmpty()) {
            return true; // 該年度尚無期間紀錄，視為未結帳
        }
        return periods.stream().anyMatch(p -> !p.isClosed());
    }

    private static Integer parseLeadingYear(String targetRef) {
        Matcher m = LEADING_YEAR.matcher(targetRef);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    /**
     * 銷毀閘門（呼叫端在實際刪除前必須呼叫）。不符任一條件即拋 BusinessException：
     * 未了結、未屆滿保存年限、該年度尚未登記實際決算完成日。
     *
     * <p>P0-05：本方法為事前檢查，不寫審計紀錄。檢查順序為未了結、年限屆滿、
     * 實際完成日登記：未屆滿者先以「未達法定保存年限」拒絕；已屆滿（以預設值
     * 計亦屆滿）但未登錄實際完成日者，以「尚未登記實際決算完成日」拒絕，
     * 不得以預設次年 6 月 30 日起算核准銷毀，須先登記後再申請。</p>
     */
    public void requireEligibleForDestruction(String dataType, int fiscalYear, LocalDate asOf, boolean unsettled) {
        if (unsettled) {
            throw new BusinessException("未了結事項不得銷毀（商業會計法第 38 條但書）："
                    + dataType + "／會計年度 " + fiscalYear + " 尚有未了結事項");
        }
        if (!isEligibleForDestruction(dataType, fiscalYear, asOf)) {
            throw new BusinessException("未達法定保存年限，不得銷毀（商業會計法第 38 條）："
                    + dataType + "／會計年度 " + fiscalYear + " 之保存期限至 "
                    + retentionExpiryDate(dataType, fiscalYear) + "，須於 "
                    + retentionExpiryDate(dataType, fiscalYear).plusDays(1) + "（含）之後方可銷毀");
        }
        // P0-05（2026-12-11 改為拒絕制）：該年度尚未登記實際決算完成日時，
        // 不得以預設次年 6 月 30 日起算核准銷毀，須先登記後再申請。
        if (!isClosingCompletionDateRegistered(fiscalYear)) {
            throw new BusinessException("拒絕銷毀：會計年度 " + fiscalYear
                    + " 尚未登記實際決算完成日，須先登記實際決算完成日後再申請銷毀"
                    + "（商業會計法第 38 條：保存年限自年度決算程序辦理終了之日起算）");
        }
    }

    /** 便利 overload：以今日為 asOf、由 DB 判定未了結。 */
    public void requireEligibleForDestruction(String dataType, String targetRef, int fiscalYear) {
        requireEligibleForDestruction(dataType, fiscalYear, LocalDate.now(), isUnsettled(dataType, targetRef));
    }

    /**
     * 年度實際銷毀閘門（J 批，共用 Connection 版本）：申請、核准、執行
     * 三個時點皆須重新驗證，任一不符即拋 BusinessException（呼叫端負責
     * 寫 DESTROY_DENIED 審計，見 {@link #logDestructionDenied}）。
     *
     * <p>檢查順序與既有閘門一致：未了結 → 年限屆滿 → 實際完成日登記。
     * 未了結含：該年度未完成年結狀態、未過帳草稿傳票、任一月份期間
     * 未結帳（或該年度無期間紀錄）、指向該年度傳票的 DRAFT 紅字沖銷。
     * 年限以憑證 5 年計（附件／保管索引屬原始憑證，商業會計法第 38 條），
     * 自已登記實際決算完成日起算、翌日起合格；未登記者以預設次年
     * 6 月 30 日判斷是否屆滿，未屆滿先以年限拒絕，已屆滿則以未登記
     * 實際完成日拒絕（P0-05 拒絕制，不以預設值起算核准）。</p>
     *
     * <p>外部未了結事項（訴訟、稅務查核等）無系統內狀態可查，仍須由
     * 申請／核准 CHECKER 人工確認，本方法不宣稱能自動偵測。</p>
     */
    public void requireDestructionGateForYear(Connection conn, int fiscalYear, LocalDate asOf)
            throws SQLException {
        requireDestructionGateForYear(conn, fiscalYear, asOf, "VOUCHER");
    }

    /**
     * 帳冊本體銷毀閘門（AQ 批）：與 {@link #requireDestructionGateForYear}
     * 相同三要件（未了結、已登記實際決算完成日、屆滿），年限改以帳簿
     * BOOK 10 年計（商業會計法第 38 條）。未屆期／未登記結帳日一律
     * 拒絕（P0-05 拒絕制，不以預設次年 6 月 30 日起算核准）。
     */
    public void requireLedgerDestructionGateForYear(Connection conn, int fiscalYear,
                                                    LocalDate asOf) throws SQLException {
        requireDestructionGateForYear(conn, fiscalYear, asOf, "BOOK");
    }

    /**
     * 年度銷毀閘門（dataType 版）：VOUCHER 為憑證 5 年（J 批附件／保管），
     * BOOK 為帳簿 10 年（AQ 批帳冊本體）。檢查順序與拒絕模式相同：
     * 未了結 → 年限屆滿 → 實際完成日登記。
     */
    public void requireDestructionGateForYear(Connection conn, int fiscalYear, LocalDate asOf,
                                              String dataType) throws SQLException {
        if (asOf == null) {
            throw new BusinessException("asOf 不可為空");
        }
        retentionYears(dataType); // 未知類型先驗證並拋錯（fail-closed）
        ensureTables(conn);
        boolean unsettled = hasUnsettledMattersForYear(conn, fiscalYear)
                || isYearUnsettled(conn, fiscalYear)
                || hasDraftReversalForYear(conn, fiscalYear);
        if (unsettled) {
            throw new BusinessException("未了結事項不得銷毀（商業會計法第 38 條但書）："
                    + "會計年度 " + fiscalYear + " 尚有未了結事項"
                    + "（未結帳期間、未過帳草稿、未完成年結或沖銷未完成）");
        }
        LocalDate registered = getAnnualClosingCompletionDate(conn, fiscalYear);
        LocalDate closingForExpiry = registered != null
                ? registered
                : RetentionPolicy.closingCompletionDateDefault(fiscalYear);
        if (!RetentionPolicy.DEFAULT.isEligible(dataType, fiscalYear, closingForExpiry, asOf)) {
            LocalDate expiry = RetentionPolicy.DEFAULT.expiryDate(dataType, fiscalYear, closingForExpiry);
            throw new BusinessException("未達法定保存年限，不得銷毀（商業會計法第 38 條）："
                    + dataType + "／會計年度 " + fiscalYear + " 之保存期限至 "
                    + expiry + "，須於 " + expiry.plusDays(1) + "（含）之後方可銷毀");
        }
        if (registered == null) {
            throw new BusinessException("拒絕銷毀：會計年度 " + fiscalYear
                    + " 尚未登記實際決算完成日，須先登記實際決算完成日後再申請銷毀"
                    + "（商業會計法第 38 條：保存年限自年度決算程序辦理終了之日起算）");
        }
    }

    /** 指向該年度傳票的 DRAFT 紅字沖銷是否存在（沖銷未完成＝未了結）。 */
    private static boolean hasDraftReversalForYear(Connection conn, int fiscalYear) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM vouchers r JOIN vouchers o ON o.id = r.reversed_id "
                + "WHERE r.status = 'DRAFT' AND substr(o.voucher_date, 1, 4) = ? LIMIT 1")) {
            ps.setString(1, String.valueOf(fiscalYear));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * 銷毀拒絕審計（J 批公開入口）：盡力寫一筆 DESTROY_DENIED，
     * 寫入失敗不掩蓋原本的拒絕原因（與核心／批次 overload 一致）。
     */
    public void logDestructionDenied(String dataType, String targetRef,
                                     String operator, String errorMsg) {
        logDenied(dataType, targetRef, operator, errorMsg);
    }

    /**
     * 銷毀核准（核心 overload，呼叫端明確給定會計年度、基準日與未了結旗標）。
     * 四要件：CHECKER 核准、理由非空、通過 {@link #requireEligibleForDestruction}
     * （含該年度已登記實際決算完成日）。
     * 通過後在同一交易內寫入 destruction_log 與 audit_log（DESTROY_APPROVE）。
     * 注意：本方法僅記錄核准，不實際刪除資料。
     *
     * <p>P0-05：未登錄實際決算完成日之年度，{@link #requireEligibleForDestruction}
     * 直接拒絕核准；通過核准者必已登錄實際完成日，故 DESTROY_APPROVE 內文一律註記
     * {@code closingBasis=REGISTERED}。</p>
     */
    public void recordDestructionApproval(String dataType, String targetRef, String reason,
                                          String operator, int fiscalYear, LocalDate asOf, boolean unsettled) {
        String norm = OperatorRole.normalize(operator);
        try {
            requireCheckerAndReason(norm, reason);
            requireEligibleForDestruction(dataType, fiscalYear, asOf, unsettled);
        } catch (BusinessException e) {
            logDenied(dataType, targetRef, norm, e.getMessage());
            throw e;
        }
        int years = retentionYears(dataType);
        String reasonText = reason.trim();
        try (Connection conn = DbManager.get()) {
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                ensureTables(conn);
                assertNoDuplicateApproval(conn, dataType, targetRef);
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO destruction_log(data_type, target_ref, reason, approved_by, fiscal_year, retention_years) "
                        + "VALUES (?,?,?,?,?,?)")) {
                    ps.setString(1, dataType);
                    ps.setString(2, targetRef);
                    ps.setString(3, reasonText);
                    ps.setString(4, norm);
                    ps.setInt(5, fiscalYear);
                    ps.setInt(6, years);
                    ps.executeUpdate();
                }
                auditDao.log(conn, "DESTROY_APPROVE", dataType, null, norm, null,
                        targetRef + "; fiscalYear=" + fiscalYear + "; retainYears=" + years + "; " + reasonText
                                + "; closingBasis=REGISTERED");
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof BusinessException be) {
                    throw be;
                }
                throw new BusinessException("記錄銷毀核准失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (SQLException e) {
            throw new BusinessException("記錄銷毀核准失敗: " + e.getMessage(), e);
        }
    }

    /** 程式層重複核准 pre-check（與 UNIQUE 索引雙重防護；既有重複資料致索引缺失時仍可防護）。 */
    private static void assertNoDuplicateApproval(Connection conn, String dataType, String targetRef) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT batch_id FROM destruction_log WHERE data_type = ? AND target_ref = ?")) {
            ps.setString(1, dataType);
            ps.setString(2, targetRef);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    throw new BusinessException("禁止重複銷毀核准：目標 [" + dataType + "/" + targetRef
                            + "] 已於批次 [" + rs.getString(1) + "] 核准銷毀");
                }
            }
        }
    }

    /**
     * 核准銷毀會計檔案（批次 overload，port 自 r13）：綁定銷毀批次 batchId、
     * 檢核法定保存期間與未結事項、防止併發重複核准。
     * 資格判定採 main 的決算終了日模型（未登記者以次年 6 月 30 日為預設值，
     * asOf 須嚴格晚於終了日＋年數之「翌日」起）＋ r13 式草稿檢查
     * （紀錄日期之前尚有未過帳草稿者不可銷毀）；年限屆滿後另檢查該年度是否已登記
     * 實際決算完成日，未登錄者直接拒絕（P0-05 拒絕制）。
     * 本方法僅建立「核准待執行（APPROVED_PENDING_EXECUTION）」核准紀錄，
     * 並不代表已完成實體檔案銷毀。
     *
     * <p>P0-05：未登錄實際決算完成日之年度，本方法直接拒絕核准；通過核准者必已登錄
     * 實際完成日，故 DESTROY_APPROVE 內文一律註記 {@code closingBasis=REGISTERED}。</p>
     */
    public DestructionRecord recordDestructionApproval(String batchId, String dataType, String targetRef,
                                                       LocalDate recordDate, LocalDate asOfDate,
                                                       String reason, String operator) {
        try {
            return recordDestructionApprovalBatch(batchId, dataType, targetRef,
                    recordDate, asOfDate, reason, operator);
        } catch (BusinessException e) {
            // G4：批次 overload 拒絕時與核心 overload 一致寫 DESTROY_DENIED
            // （盡力而為，失敗不掩蓋原錯誤；內文含 batchId 供追溯）。
            logDenied(dataType, targetRef, operator,
                    "batchId=" + batchId + "; " + e.getMessage());
            throw e;
        }
    }

    private DestructionRecord recordDestructionApprovalBatch(String batchId, String dataType, String targetRef,
                                                       LocalDate recordDate, LocalDate asOfDate,
                                                       String reason, String operator) {
        String norm = SessionContext.resolveOperator(operator);
        if (OperatorRole.resolve(norm) != OperatorRole.CHECKER) {
            throw new BusinessException("權限不足：僅會計師（CHECKER）可核准會計檔案銷毀紀錄");
        }
        if (batchId == null || batchId.isBlank()) {
            throw new BusinessException("銷毀核准必須綁定明確的銷毀批次編號（batchId）");
        }
        if (dataType == null || dataType.isBlank() || targetRef == null || targetRef.isBlank()) {
            throw new BusinessException("資料類別與目標參照不可為空");
        }
        if (recordDate == null || asOfDate == null) {
            throw new BusinessException("憑證／帳簿日期與核准基準日不可為空");
        }
        if (reason == null || reason.isBlank()) {
            throw new BusinessException("銷毀必須填寫原因");
        }

        String normBatch = batchId.trim();
        String normType = dataType.trim().toUpperCase();
        String normTarget = targetRef.trim();

        synchronized (DESTRUCTION_LOCK) {
            try (Connection conn = DbManager.get()) {
                ensureTables(conn);

                // 驗證 dataType 是否合法，避免未知類型進到核准流程
                int years = retentionYears(normType);

                assertNoDuplicateApproval(conn, normType, normTarget);

                // 資格：main 決算終了日模型（嚴格翌日規則）＋草稿檢查
                LocalDate closingCompletion = getClosingCompletionDate(conn, recordDate.getYear());
                if (hasDraftVouchersOnOrBefore(conn, recordDate)) {
                    closingCompletion = null;
                }
                if (closingCompletion == null
                        || !asOfDate.isAfter(closingCompletion.plusYears(years))) {
                    throw new BusinessException("不符銷毀資格：資料 [" + normType + "/" + normTarget
                            + "]（年度 " + recordDate.getYear() + "）尚未達法定保存期限（應自年度決算完成日起算）、年度未完成決算或仍有未結會計事項");
                }

                // P0-05（2026-12-11 改為拒絕制）：該年度尚未登記實際決算完成日時，
                // 不得以預設次年 6 月 30 日起算核准銷毀，須先登記後再申請。
                // 檢查順序在年限屆滿之後：未屆滿者先以「不符銷毀資格」拒絕。
                if (getAnnualClosingCompletionDate(conn, recordDate.getYear()) == null) {
                    throw new BusinessException("拒絕銷毀：會計年度 " + recordDate.getYear()
                            + " 尚未登記實際決算完成日，須先登記實際決算完成日後再申請銷毀"
                            + "（商業會計法第 38 條：保存年限自年度決算程序辦理終了之日起算）");
                }

                boolean originAutoCommit = conn.getAutoCommit();
                conn.setAutoCommit(false);
                try {
                    long id;
                    String insertSql = "INSERT INTO destruction_log"
                            + "(batch_id, data_type, target_ref, fiscal_year, record_date, closing_completion_date, reason, approved_by, status, retention_years) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?)";
                    try (PreparedStatement ps = conn.prepareStatement(insertSql, Statement.RETURN_GENERATED_KEYS)) {
                        ps.setString(1, normBatch);
                        ps.setString(2, normType);
                        ps.setString(3, normTarget);
                        ps.setInt(4, recordDate.getYear());
                        ps.setString(5, recordDate.toString());
                        ps.setString(6, closingCompletion.toString());
                        ps.setString(7, reason.trim());
                        ps.setString(8, norm);
                        ps.setString(9, STATUS_APPROVED_PENDING_EXECUTION);
                        ps.setInt(10, years);
                        ps.executeUpdate();
                        try (ResultSet keys = ps.getGeneratedKeys()) {
                            id = keys.next() ? keys.getLong(1) : 0;
                        }
                    }

                    auditDao.log(conn, "DESTROY_APPROVE", normType, id, norm, null,
                            "batchId=" + normBatch + "; targetRef=" + normTarget + "; fiscalYear=" + recordDate.getYear()
                                    + "; closingCompletion=" + closingCompletion
                                    + "; status=" + STATUS_APPROVED_PENDING_EXECUTION
                                    + "; reason=" + reason.trim()
                                    + "; closingBasis=REGISTERED");
                    conn.commit();

                    return new DestructionRecord(id, normType, normTarget, reason.trim(), norm,
                            LocalDate.now().toString(), recordDate.getYear(), years,
                            normBatch, recordDate, closingCompletion, STATUS_APPROVED_PENDING_EXECUTION);
                } catch (SQLException ex) {
                    conn.rollback();
                    String msg = ex.getMessage() == null ? "" : ex.getMessage();
                    if (msg.contains("UNIQUE constraint failed") || msg.contains("SQLITE_CONSTRAINT")) {
                        throw new BusinessException("禁止重複銷毀核准：目標 [" + normType + "/" + normTarget + "] 已核准銷毀", ex);
                    }
                    throw ex;
                } finally {
                    conn.setAutoCommit(originAutoCommit);
                }
            } catch (BusinessException e) {
                throw e;
            } catch (SQLException e) {
                String msg = e.getMessage() == null ? "" : e.getMessage();
                if (msg.contains("UNIQUE constraint failed") || msg.contains("SQLITE_CONSTRAINT")) {
                    throw new BusinessException("禁止重複銷毀核准：目標 [" + normType + "/" + normTarget + "] 已核准銷毀", e);
                }
                throw new BusinessException("記錄銷毀核准失敗: " + e.getMessage(), e);
            }
        }
    }

    /**
     * 相容舊簽章：會計年度與未了結狀態由資料庫推導（VOUCHER 以傳票編號／id 查
     * 傳票日期年度；BOOK／REPORT／AUDIT_LOG 以 targetRef 開頭四位數年度），
     * 基準日為今日。無法推導年度時拒絕（fail-closed）。
     */
    public void recordDestructionApproval(String dataType, String targetRef, String reason, String operator) {
        String norm = OperatorRole.normalize(operator);
        try {
            requireCheckerAndReason(norm, reason);
        } catch (BusinessException e) {
            logDenied(dataType, targetRef, norm, e.getMessage());
            throw e;
        }
        int fiscalYear = resolveFiscalYear(dataType, targetRef);
        boolean unsettled = isUnsettled(dataType, targetRef);
        recordDestructionApproval(dataType, targetRef, reason, operator, fiscalYear, LocalDate.now(), unsettled);
    }

    private void requireCheckerAndReason(String normOperator, String reason) {
        if (OperatorRole.resolve(normOperator) != OperatorRole.CHECKER) {
            throw new BusinessException("銷毀核准僅限會計師（審核人，CHECKER）");
        }
        if (reason == null || reason.isBlank()) {
            throw new BusinessException("銷毀必須填寫原因");
        }
    }

    private int resolveFiscalYear(String dataType, String targetRef) {
        if (targetRef == null || targetRef.isBlank()) {
            throw new BusinessException("無法判定會計年度：targetRef 不可為空");
        }
        String ref = targetRef.trim();
        if ("VOUCHER".equals(dataType)) {
            try (Connection conn = DbManager.get()) {
                String sql = ref.matches("\\d+")
                        ? "SELECT voucher_date FROM vouchers WHERE id = ?"
                        : "SELECT voucher_date FROM vouchers WHERE voucher_no = ?";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    if (ref.matches("\\d+")) {
                        ps.setLong(1, Long.parseLong(ref));
                    } else {
                        ps.setString(1, ref);
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next() && rs.getString(1) != null && rs.getString(1).length() >= 4) {
                            return Integer.parseInt(rs.getString(1).substring(0, 4));
                        }
                    }
                }
            } catch (SQLException e) {
                throw new BusinessException("判定會計年度失敗: " + e.getMessage(), e);
            }
            throw new BusinessException("無法判定會計年度：查無傳票 " + ref);
        }
        Integer year = parseLeadingYear(ref);
        if (year == null) {
            throw new BusinessException("無法判定會計年度：targetRef 須以四位數年度開頭（例如 2025），實際為 " + ref);
        }
        return year;
    }

    /** 拒絕時盡力寫一筆 DESTROY_DENIED 審計日誌；寫入失敗不掩蓋原本的拒絕原因。 */
    private void logDenied(String dataType, String targetRef, String operator, String errorMsg) {
        try (Connection conn = DbManager.get()) {
            boolean auto = conn.getAutoCommit();
            conn.setAutoCommit(true);
            try {
                auditDao.log(conn, "DESTROY_DENIED", dataType, null, operator, null,
                        (targetRef == null ? "" : targetRef) + "; Reason: " + errorMsg);
            } finally {
                conn.setAutoCommit(auto);
            }
        } catch (Exception ignored) {
            // 審計日誌寫入失敗不得掩蓋銷毀拒絕本身。
        }
    }

    public List<DestructionRecord> listDestructionLog() {
        try (Connection conn = DbManager.get()) {
            ensureTables(conn);
            List<DestructionRecord> list = new ArrayList<>();
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT id, data_type, target_ref, reason, approved_by, created_at, fiscal_year, retention_years, "
                         + "batch_id, record_date, closing_completion_date, status "
                         + "FROM destruction_log ORDER BY id")) {
                while (rs.next()) {
                    int fy = rs.getInt("fiscal_year");
                    Integer fiscalYear = rs.wasNull() ? null : fy;
                    int ry = rs.getInt("retention_years");
                    Integer retentionYears = rs.wasNull() ? null : ry;
                    String recStr = rs.getString("record_date");
                    String compStr = rs.getString("closing_completion_date");
                    String stStr = rs.getString("status");
                    list.add(new DestructionRecord(
                            rs.getLong("id"), rs.getString("data_type"), rs.getString("target_ref"),
                            rs.getString("reason"), rs.getString("approved_by"), rs.getString("created_at"),
                            fiscalYear, retentionYears,
                            rs.getString("batch_id"),
                            (recStr != null && !recStr.isBlank()) ? LocalDate.parse(recStr) : null,
                            (compStr != null && !compStr.isBlank()) ? LocalDate.parse(compStr) : null,
                            (stStr != null && !stStr.isBlank()) ? stStr : STATUS_APPROVED_PENDING_EXECUTION));
                }
            }
            return list;
        } catch (SQLException e) {
            throw new BusinessException("查詢銷毀紀錄失敗: " + e.getMessage(), e);
        }
    }

    /** 與 {@link #listDestructionLog()} 相同（r13 命名相容）。 */
    public List<DestructionRecord> listDestructionApprovals() {
        return listDestructionLog();
    }
}
