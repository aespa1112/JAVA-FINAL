package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AccountQueryService;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.FiscalPeriod;
import com.ledger.model.OperatorRole;
import com.ledger.model.Voucher;
import com.ledger.model.Voucher.VoucherKind;
import com.ledger.model.VoucherEntry;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public class VoucherService implements VoucherCommandService {

    private final VoucherDao voucherDao;
    private final FiscalPeriodDao periodDao;
    private final AuditDao auditDao;
    private final AccountQueryService accountDao;

    private static final DateTimeFormatter SIGNED_AT_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 傳票簽核紀錄（voucher_signatures 表一列；role 為 PREPARER／REVIEWER／APPROVER）。 */
    public record Signature(long id, long voucherId, String signerName, String role, String signedAt) {}

    /** 必要附件規則（system_meta：attachment_rule_mode／types／threshold_minor）。 */
    public record AttachmentRule(String mode, List<String> types, long thresholdMinor) {}

    // ---- system_meta 通用讀寫（company_name、attachment_rule_* 共用） ----

    private static String getMetaValue(Connection conn, String key, String defaultValue) throws SQLException {
        DbManager.ensureSystemTables(conn);
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT meta_value FROM system_meta WHERE meta_key = ?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString(1);
                }
            }
        }
        return defaultValue;
    }

    private static void setMetaValue(Connection conn, String key, String value) throws SQLException {
        DbManager.ensureSystemTables(conn);
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO system_meta (meta_key, meta_value) VALUES (?, ?) " +
                "ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value")) {
            ps.setString(1, key);
            ps.setString(2, value == null ? "" : value);
            ps.executeUpdate();
        }
    }

    // ---- 公司名稱（商業會計處理準則第 6 條：記帳憑證應載明商業名稱） ----

    /** 商業名稱（system_meta 鍵 company_name；未設定時為空字串）。 */
    public String getCompanyName() {
        try (Connection conn = DbManager.get()) {
            return getMetaValue(conn, "company_name", "");
        } catch (SQLException e) {
            throw new BusinessException("讀取公司名稱設定失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 設定商業名稱。僅 CHECKER 可改；其餘角色唯讀（UI 亦將欄位設為唯讀）。
     * 空字串表示清除設定。
     */
    public void setCompanyName(String companyName, String operator) {
        String normOp = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOp, OperatorRole.CHECKER);
        String norm = companyName == null ? "" : companyName.trim();
        try (Connection conn = DbManager.get()) {
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                setMetaValue(conn, "company_name", norm);
                auditDao.log(conn, "COMPANY_NAME_SET", "system_meta", null, normOp,
                        null, "company_name=" + norm);
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof BusinessException be) {
                    throw be;
                }
                throw new BusinessException("設定公司名稱失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (SQLException e) {
            throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
        }
    }

    /**
     * 公司名稱未設定警告文字（AJ 批改為強制敘述）。已設定回傳空；
     * 未設定回傳供 UI 顯示的警告（建立傳票與系統分頁共用）：
     * 建立草稿仍只警告並寫審計，但過帳一律拒絕（見
     * {@link #post(Connection, long, String, String)}），須由 CHECKER
     * 補設定後才能過帳。
     */
    public Optional<String> companyNameWarning() {
        if (getCompanyName().isBlank()) {
            return Optional.of("公司名稱尚未設定：新傳票的公司名稱快照將為空，"
                    + "且未設定前不得過帳；請由會計師（CHECKER）於系統設定"
                    + "填寫商業名稱後再過帳。");
        }
        return Optional.empty();
    }

    /**
     * 開新帳套時初始化公司名稱（AJ 批）：僅在 {@code company_name}
     * 目前空白時寫入，已設定不覆寫（回傳 false、不寫審計）。
     * 供帳套選擇畫面於進入新帳套後呼叫；寫入與審計
     * （{@code COMPANY_NAME_SET}）同一交易。
     *
     * <p>權限：僅 MAKER／CHECKER（非 ADMIN 的會計角色）可初始化；
     * ADMIN 僅做人員管理、AUDITOR 唯讀，皆拒絕。日後改名仍僅
     * CHECKER（{@link #setCompanyName}），本方法不放寬改名權限。</p>
     *
     * @return true 表示本次寫入；false 表示已有設定、未覆寫
     */
    public boolean initializeCompanyNameIfBlank(String companyName, String operator) {
        String norm = companyName == null ? "" : companyName.trim();
        if (norm.isEmpty()) {
            throw new BusinessException("公司名稱不可為空");
        }
        String normOp = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOp,
                "僅記帳員（MAKER）或會計師（CHECKER）可初始化公司名稱"
                        + "（ADMIN 僅做人員管理、AUDITOR 唯讀）",
                OperatorRole.MAKER, OperatorRole.CHECKER);
        try (Connection conn = DbManager.get()) {
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                String current = getMetaValue(conn, "company_name", "");
                if (current != null && !current.isBlank()) {
                    conn.rollback();
                    return false;
                }
                setMetaValue(conn, "company_name", norm);
                auditDao.log(conn, "COMPANY_NAME_SET", "system_meta", null, normOp,
                        null, "company_name=" + norm + "; initialized=true");
                conn.commit();
                return true;
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof BusinessException be) {
                    throw be;
                }
                throw new BusinessException("初始化公司名稱失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (SQLException e) {
            throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
        }
    }

    // ---- 統一編號（N1：system_meta 鍵 company_tax_id，比照公司名稱） ----

    /** 統一編號設定（system_meta 鍵 company_tax_id；未設定時為空字串）。 */
    public String getCompanyTaxId() {
        try (Connection conn = DbManager.get()) {
            String value = getMetaValue(conn, "company_tax_id", "");
            return value == null ? "" : value.trim();
        } catch (SQLException e) {
            throw new BusinessException("讀取統一編號設定失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 設定統一編號（N1）。僅 CHECKER 可改（比照公司名稱，服務層強制）；
     * 非空時須通過 8 碼格式與檢查碼驗證（
     * {@link TaiwanTaxComplianceService#isValidGuiNumber}），未通過拒絕
     * 並指出該統編；空字串表示清除設定（稅務匯出維持人工輸入）。
     * 設定與審計（COMPANY_TAX_ID_SET）同一交易寫入。本系統不發明、
     * 不預填任何統編值，未設定即為空。
     */
    public void setCompanyTaxId(String companyTaxId, String operator) {
        String normOp = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOp, OperatorRole.CHECKER);
        String norm = companyTaxId == null ? "" : companyTaxId.trim();
        if (!norm.isEmpty() && !new TaiwanTaxComplianceService().isValidGuiNumber(norm)) {
            throw new BusinessException("統一編號未通過檢查碼驗證（須為 8 碼數字且檢查碼正確）: " + norm);
        }
        try (Connection conn = DbManager.get()) {
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                setMetaValue(conn, "company_tax_id", norm);
                auditDao.log(conn, "COMPANY_TAX_ID_SET", "system_meta", null, normOp,
                        null, "company_tax_id=" + norm);
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof BusinessException be) {
                    throw be;
                }
                throw new BusinessException("設定統一編號失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (SQLException e) {
            throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
        }
    }

    /**
     * 統一編號未設定警告文字（N1：只警告、不阻擋）。已設定回傳空；
     * 未設定回傳供 UI 顯示的警告（稅務匯出維持人工輸入）。
     */
    public Optional<String> companyTaxIdWarning() {
        if (getCompanyTaxId().isBlank()) {
            return Optional.of("統一編號尚未設定：稅務匯出統一編號欄位將維持人工輸入，"
                    + "請由會計師（CHECKER）於系統設定填寫統一編號。");
        }
        return Optional.empty();
    }

    // ---- 必要附件規則（商業會計處理準則第 7 條；設定見 docs/voucher-fields-note.md） ----

    /**
     * 讀取目前附件規則。AG 批起全新帳套初始化即寫入 WARN＋收款／付款
     * 傳票＋門檻 0 分（規則啟用）；既有帳套未設定時維持舊預設回傳
     * （WARN、適用種類為空＝規則未啟用、門檻 0 分），須由 CHECKER
     * 以 {@link #setAttachmentRule} 自行啟用，不自動改變既有帳套。
     */
    public AttachmentRule getAttachmentRule() {
        try (Connection conn = DbManager.get()) {
            return getAttachmentRule(conn);
        } catch (SQLException e) {
            throw new BusinessException("讀取附件規則失敗: " + e.getMessage(), e);
        }
    }

    public AttachmentRule getAttachmentRule(Connection conn) throws SQLException {
        String mode = getMetaValue(conn, "attachment_rule_mode", "WARN");
        if (!"WARN".equalsIgnoreCase(mode) && !"ENFORCE".equalsIgnoreCase(mode)) {
            mode = "WARN";
        }
        String typesRaw = getMetaValue(conn, "attachment_rule_types", "");
        List<String> types = new ArrayList<>();
        if (typesRaw != null && !typesRaw.isBlank()) {
            for (String t : typesRaw.split(",")) {
                String trimmed = t.trim();
                if (!trimmed.isEmpty()) {
                    types.add(VoucherKind.fromName(trimmed).displayName());
                }
            }
        }
        long threshold = 0;
        try {
            threshold = Long.parseLong(getMetaValue(conn, "attachment_rule_threshold_minor", "0").trim());
        } catch (NumberFormatException ignored) {
            threshold = 0;
        }
        if (threshold < 0) {
            threshold = 0;
        }
        return new AttachmentRule(mode.toUpperCase(), List.copyOf(types), threshold);
    }

    /**
     * 設定必要附件規則。僅 CHECKER 可改。
     * @param mode WARN（警告＋例外理由可過帳）或 ENFORCE（無附件一律拒絕過帳）
     * @param types 適用傳票名稱清單（須為轉帳／收款／付款傳票之一；空清單表示規則未啟用）
     * @param thresholdMinor 金額門檻（分；傳票借方總額達門檻才適用，預設 0）
     */
    public void setAttachmentRule(String mode, List<String> types, long thresholdMinor, String operator) {
        String normOp = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOp, OperatorRole.CHECKER);
        String normMode = (mode == null ? "WARN" : mode.trim().toUpperCase());
        if (!"WARN".equals(normMode) && !"ENFORCE".equals(normMode)) {
            throw new BusinessException("附件規則模式須為 WARN 或 ENFORCE: " + mode);
        }
        if (thresholdMinor < 0) {
            throw new BusinessException("附件規則金額門檻不可為負數");
        }
        List<String> normTypes = new ArrayList<>();
        if (types != null) {
            for (String t : types) {
                if (t == null || t.isBlank()) {
                    continue;
                }
                VoucherKind kind = VoucherKind.fromName(t.trim());
                // 拒絕無法對應三種法定種類的名稱，避免規則寫入後永遠比對不到。
                if (!kind.displayName().equals(t.trim())) {
                    throw new BusinessException("附件規則適用種類須為轉帳傳票、收款傳票或付款傳票之一: " + t);
                }
                if (!normTypes.contains(kind.displayName())) {
                    normTypes.add(kind.displayName());
                }
            }
        }
        try (Connection conn = DbManager.get()) {
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                setMetaValue(conn, "attachment_rule_mode", normMode);
                setMetaValue(conn, "attachment_rule_types", String.join(",", normTypes));
                setMetaValue(conn, "attachment_rule_threshold_minor", String.valueOf(thresholdMinor));
                auditDao.log(conn, "ATTACH_RULE_SET", "system_meta", null, normOp,
                        null, "mode=" + normMode + "; types=" + String.join(",", normTypes)
                                + "; thresholdMinor=" + thresholdMinor);
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof BusinessException be) {
                    throw be;
                }
                throw new BusinessException("設定附件規則失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (SQLException e) {
            throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
        }
    }

    // ---- 登帳期限（商業會計法第 34 條：逐日登帳，最遲不得超過兩個月） ----

    /**
     * 登帳期限檢查適用起始日：2026 年 1 月 1 日（本期期初）。
     * 此日之前的傳票日期視為歷史資料移轉，不溯及適用期限檢查——
     * 否則 2026 年以前的歷史傳票（例如測試與移轉資料的 2020 年傳票）
     * 將永遠無法過帳。2026 年 1 月 1 日之後的傳票一律受兩個月期限約束。
     */
    public static final LocalDate POSTING_DEADLINE_EFFECTIVE_DATE = LocalDate.of(2026, 1, 1);

    /**
     * 測試專用「今天」覆寫（登帳期限判定基準日）。僅在測試模式
     * （{@link SessionContext#isTestMode()}，即 ledger.test／LEDGER_ENV=TEST）
     * 下生效，正式環境一律忽略、永遠以 {@code LocalDate.now()} 判定，
     * 不得用來繞過期限檢查。用途：年結／反結傳票日期固定為該年度 12 月 31 日，
     * 「結帳作業延遲至次年逾兩個月才過帳」的逾期情境在真實日期到達前
     * 無法以公開 API 構造，測試以此模擬時間經過。與
     * {@code YearEndClosingService.simulateFailure*} 故障注入標記同一慣例；
     * 測試用畢必須還原為 {@code null}，避免污染同 JVM 後續測試。
     */
    public static volatile LocalDate todayOverrideForTest = null;

    /** 登帳期限判定的基準日「今天」；測試模式下可被 {@link #todayOverrideForTest} 覆寫。 */
    static LocalDate today() {
        LocalDate override = todayOverrideForTest;
        if (override != null && SessionContext.isTestMode()) {
            return override;
        }
        return LocalDate.now();
    }

    /**
     * 傳票日期是否已逾兩個月登帳期限（僅計「過去」逾期的情形）。
     * 判定：voucherDate 早於 asOf 往前推兩個月之日（嚴格小於 asOf.minusMonths(2)）。
     * 未來日期不視為逾期（法條針對「遲延登帳」，非未來日期）；恰滿兩個月當日不逾期。
     * 生效日（2026-01-01）之前的傳票日期不溯及檢查。
     */
    public static boolean isOverdueForPosting(String voucherDate, LocalDate asOf) {
        if (voucherDate == null || voucherDate.isBlank() || asOf == null) {
            return false;
        }
        LocalDate date = LocalDate.parse(voucherDate.trim());
        if (date.isBefore(POSTING_DEADLINE_EFFECTIVE_DATE)) {
            return false;
        }
        return date.isBefore(asOf.minusMonths(2));
    }

    /** 以今天為基準日的逾期警告訊息；未逾期時回傳空 Optional。 */
    public static Optional<String> postingDeadlineWarning(String voucherDate) {
        return postingDeadlineWarning(voucherDate, today());
    }

    /** 供測試指定基準日的逾期警告訊息；未逾期時回傳空 Optional。 */
    public static Optional<String> postingDeadlineWarning(String voucherDate, LocalDate asOf) {
        if (!isOverdueForPosting(voucherDate, asOf)) {
            return Optional.empty();
        }
        LocalDate date = LocalDate.parse(voucherDate.trim());
        return Optional.of(String.format(
                "傳票日期 %s 距今已超過兩個月（商會法第 34 條：最遲兩個月內登帳；期限 %s），"
                        + "過帳時須由 CHECKER 填寫例外理由。",
                voucherDate.trim(), date.plusMonths(2)));
    }

    // ---- 逾期草稿清單（AF 批：逐日登帳提醒，唯讀、不阻擋） ----

    /**
     * 逾期草稿門檻（天）：草稿建立超過此天數仍未過帳者列入提醒清單。
     * 系統設計常數（AF 批定為 7 天），不做設定 UI；僅供提醒，
     * 不自動作廢、不阻擋任何操作。未來日期傳票維持不限制（揭露：
     * 登帳期限僅針對遲延登帳，見 {@link #isOverdueForPosting}）。
     */
    public static final int OVERDUE_DRAFT_DAYS = 7;

    /** 一筆逾期草稿與其建立至今的天數。 */
    public record OverdueDraft(Voucher voucher, long ageDays) {
    }

    /** 以今天為基準日的逾期草稿清單（建立超過 {@link #OVERDUE_DRAFT_DAYS} 天）。 */
    public List<OverdueDraft> listOverdueDrafts() {
        return listOverdueDrafts(today());
    }

    /**
     * 逾期草稿清單（供測試指定基準日）：狀態為 DRAFT 且建立日期
     * （created_at 日期部分）距基準日超過 {@link #OVERDUE_DRAFT_DAYS} 天者，
     * 依建立日期由舊到新排序。唯讀查詢，不改變任何狀態。
     */
    public List<OverdueDraft> listOverdueDrafts(LocalDate asOf) {
        List<OverdueDraft> result = new ArrayList<>();
        try (Connection conn = DbManager.get()) {
            for (Voucher v : voucherDao.findAll(conn, "DRAFT", null, null, null)) {
                if (v.createdAt() == null || v.createdAt().length() < 10) {
                    continue;
                }
                LocalDate created = LocalDate.parse(v.createdAt().substring(0, 10));
                long ageDays = java.time.temporal.ChronoUnit.DAYS.between(created, asOf);
                if (ageDays > OVERDUE_DRAFT_DAYS) {
                    result.add(new OverdueDraft(v, ageDays));
                }
            }
        } catch (SQLException e) {
            throw new BusinessException("查詢逾期草稿失敗: " + e.getMessage(), e);
        }
        result.sort(java.util.Comparator.comparing(o -> o.voucher().createdAt()));
        return result;
    }

    // ---- 簽核紀錄（voucher_signatures 文字歷程；簽名圖檔見 SignatureImageService） ----

    private void ensureSignatureTable(Connection conn) throws SQLException {
        try (java.sql.Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS voucher_signatures (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "voucher_id INTEGER NOT NULL REFERENCES vouchers(id), " +
                    "signer_name TEXT NOT NULL, " +
                    "role TEXT NOT NULL, " +
                    "signed_at TEXT NOT NULL, " +
                    "UNIQUE(voucher_id, role))");
        }
    }

    private void recordSignature(Connection conn, long voucherId, String signerName, String role) throws SQLException {
        ensureSignatureTable(conn);
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT OR IGNORE INTO voucher_signatures (voucher_id, signer_name, role, signed_at) " +
                "VALUES (?, ?, ?, ?)")) {
            ps.setLong(1, voucherId);
            ps.setString(2, signerName);
            ps.setString(3, role);
            ps.setString(4, LocalDateTime.now().format(SIGNED_AT_FMT));
            ps.executeUpdate();
        }
    }

    /** 查詢一張傳票的簽核歷程（依簽核順序：制單 PREPARER、審核 REVIEWER、核准 APPROVER）。 */
    public List<Signature> listSignatures(long voucherId) {
        try (Connection conn = DbManager.get()) {
            ensureSignatureTable(conn);
            List<Signature> list = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, voucher_id, signer_name, role, signed_at FROM voucher_signatures " +
                    "WHERE voucher_id = ? ORDER BY id")) {
                ps.setLong(1, voucherId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        list.add(new Signature(
                                rs.getLong("id"), rs.getLong("voucher_id"),
                                rs.getString("signer_name"), rs.getString("role"),
                                rs.getString("signed_at")));
                    }
                }
            }
            return list;
        } catch (SQLException e) {
            throw new BusinessException("查詢簽核歷程失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 由 CHECKER 記錄第三簽核人（APPROVER）。僅已過帳傳票可核准；
     * 核准人不得為制單人或審核人（職責分離），每張傳票每種角色僅一筆簽核。
     */
    public void recordApproval(long voucherId, String approverName, String operator) {
        if (approverName == null || approverName.isBlank()) {
            throw new BusinessException("核准人姓名不可為空");
        }
        String normOp = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOp, OperatorRole.CHECKER);
        String normApprover = approverName.trim();
        try (Connection conn = DbManager.get()) {
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                ensureSignatureTable(conn);
                Voucher voucher = voucherDao.findById(conn, voucherId)
                        .orElseThrow(() -> new BusinessException("傳票不存在: ID " + voucherId));
                if (!voucher.isPosted()) {
                    throw new BusinessException("僅已過帳傳票可記錄核准人，目前狀態: " + voucher.status());
                }
                if (normApprover.equalsIgnoreCase(voucher.preparer())) {
                    throw new BusinessException("職責分離原則：核准人不得為制單人（" + voucher.preparer() + "）");
                }
                if (voucher.reviewer() != null && normApprover.equalsIgnoreCase(voucher.reviewer())) {
                    throw new BusinessException("職責分離原則：核准人不得為審核人（" + voucher.reviewer() + "）");
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO voucher_signatures (voucher_id, signer_name, role, signed_at) " +
                        "VALUES (?, ?, 'APPROVER', ?)")) {
                    ps.setLong(1, voucherId);
                    ps.setString(2, normApprover);
                    ps.setString(3, LocalDateTime.now().format(SIGNED_AT_FMT));
                    ps.executeUpdate();
                } catch (SQLException e) {
                    if (e.getMessage() != null && e.getMessage().contains("UNIQUE")) {
                        throw new BusinessException("此傳票已記錄核准人，不可重複核准");
                    }
                    throw e;
                }
                auditDao.log(conn, "APPROVAL_RECORDED", "vouchers", voucherId, normOp,
                        null, "APPROVER=" + normApprover);
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof BusinessException be) {
                    throw be;
                }
                throw new BusinessException("記錄核准人失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (SQLException e) {
            throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
        }
    }

    /** 該傳票是否有狀態為 ACTIVE 的原始憑證附件（VOID 附件不計）。附件表缺失時視為無附件。 */
    private boolean hasActiveAttachment(Connection conn, long voucherId) {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM voucher_attachments WHERE voucher_id = ? AND status = 'ACTIVE'")) {
            ps.setLong(1, voucherId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getLong(1) > 0;
            }
        } catch (SQLException e) {
            return false;
        }
    }

    public VoucherService() {
        this(new VoucherDao(), new FiscalPeriodDao(), new AuditDao(), new AccountDao());
    }

    public VoucherService(VoucherDao voucherDao, FiscalPeriodDao periodDao, AuditDao auditDao) {
        this(voucherDao, periodDao, auditDao, new AccountDao());
    }

    public VoucherService(VoucherDao voucherDao, FiscalPeriodDao periodDao, AuditDao auditDao, AccountQueryService accountDao) {
        this.voucherDao = voucherDao;
        this.periodDao = periodDao;
        this.auditDao = auditDao;
        this.accountDao = accountDao;
    }

    public void validateBalance(List<VoucherEntry> entries) {
        if (entries == null || entries.size() < 2) {
            throw new BusinessException("複式簿記至少需兩筆分錄");
        }

        BigDecimal debit = entries.stream()
                .map(VoucherEntry::debit)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal credit = entries.stream()
                .map(VoucherEntry::credit)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        if (debit.compareTo(credit) != 0) {
            throw new BusinessException(
                    String.format("借貸不平衡：借方 %s，貸方 %s，差額 %s",
                            debit, credit, debit.subtract(credit)));
        }

        if (debit.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException("分錄金額總計必須大於零");
        }
    }

    private void validateAccountsUsable(Connection conn, List<VoucherEntry> entries) throws SQLException {
        for (VoucherEntry e : entries) {
            Account acc = accountDao.findById(conn, e.accountId())
                    .orElseThrow(() -> new BusinessException("分錄指定之會計科目不存在: ID " + e.accountId()));
            if (!acc.enabled()) {
                throw new BusinessException(String.format("科目 %s (%s) 已停用，不得錄入分錄", acc.code(), acc.name()));
            }
            if (!acc.isLeaf()) {
                throw new BusinessException(String.format("科目 %s (%s) 為非明細/非末級統制科目，不得直接記帳", acc.code(), acc.name()));
            }
        }
    }

    public Voucher createDraft(String voucherDate, String summary, String preparer, List<VoucherEntry> entries) {
        return createDraft(voucherDate, summary, (Long) null, preparer, entries);
    }

    /** 指定傳票種類（轉帳／收款／付款傳票；未指定時預設轉帳傳票）。 */
    public Voucher createDraft(String voucherDate, String summary, VoucherKind kind, String preparer, List<VoucherEntry> entries) {
        return createDraft(voucherDate, summary, null, kind, preparer, entries);
    }

    public Voucher createDraft(String voucherDate, String summary, Long reversedId, String preparer, List<VoucherEntry> entries) {
        return createDraft(voucherDate, summary, reversedId, VoucherKind.TRANSFER, preparer, entries);
    }

    public Voucher createDraft(String voucherDate, String summary, Long reversedId, VoucherKind kind, String preparer, List<VoucherEntry> entries) {
        try (Connection conn = DbManager.get()) {
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Voucher created = createDraft(conn, voucherDate, summary, reversedId, kind, preparer, entries);
                conn.commit();
                return created;
            } catch (Exception e) {
                conn.rollback();
                logDeniedAttempt(conn, "CREATE_DRAFT", null, preparer, e.getMessage());
                if (e instanceof BusinessException be) {
                    throw be;
                }
                throw new BusinessException("建立傳票草稿失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (SQLException e) {
            throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
        }
    }

    public Voucher createDraft(Connection conn, String voucherDate, String summary, String preparer, List<VoucherEntry> entries) {
        return createDraft(conn, voucherDate, summary, (Long) null, preparer, entries);
    }

    public Voucher createDraft(Connection conn, String voucherDate, String summary, VoucherKind kind, String preparer, List<VoucherEntry> entries) {
        return createDraft(conn, voucherDate, summary, null, kind, preparer, entries);
    }

    public Voucher createDraft(Connection conn, String voucherDate, String summary, Long reversedId, String preparer, List<VoucherEntry> entries) {
        return createDraft(conn, voucherDate, summary, reversedId, VoucherKind.TRANSFER, preparer, entries);
    }

    public Voucher createDraft(Connection conn, String voucherDate, String summary, Long reversedId, VoucherKind kind, String preparer, List<VoucherEntry> entries) {
        // 職責分離白名單：僅 MAKER（記帳員）可建立傳票草稿。ADMIN（僅人員管理）、
        // CHECKER（審核人不得兼任制單）與 AUDITOR（唯讀）一律拒絕。
        // 紅字沖銷草稿不經此公開方法，改由 reverse() 直接呼叫 createDraftInternal，
        // 故此處不再保留「CHECKER 可建沖銷草稿」的例外。
        String normPreparer = SessionContext.resolveOperator(preparer);
        SessionContext.requireOperatorRole(normPreparer, OperatorRole.MAKER);

        try {
            return createDraftInternal(conn, voucherDate, summary, reversedId, kind, normPreparer, entries, null, null);
        } catch (SQLException e) {
            throw new BusinessException("建立傳票草稿資料庫異常: " + e.getMessage(), e);
        }
    }

    /**
     * 內部建立草稿（支援共用 Connection 交易）。
     * @param kind 傳票種類（未指定時預設轉帳傳票）
     * @param reverseInitiator 若為紅字沖銷，傳入發起人標準名稱，會在同一交易中寫入 REVERSE_INITIATED 日誌。
     * @param originVoucherNo  原傳票編號（僅用於審計日誌說明）。
     */
    private Voucher createDraftInternal(Connection conn, String voucherDate, String summary, Long reversedId,
                                        VoucherKind kind, String preparer, List<VoucherEntry> entries,
                                        String reverseInitiator, String originVoucherNo) throws SQLException {
        if (preparer == null || preparer.trim().isEmpty()) {
            throw new BusinessException("制單人不可為空");
        }
        if (summary == null || summary.trim().isEmpty()) {
            throw new BusinessException("傳票摘要不可為空");
        }
        if (voucherDate == null || voucherDate.trim().isEmpty()) {
            throw new BusinessException("傳票日期不可為空");
        }

        validateBalance(entries);

        LocalDate date = LocalDate.parse(voucherDate.trim());
        int year = date.getYear();
        int month = date.getMonthValue();

        FiscalPeriod period = periodDao.getOrCreate(conn, year, month);
        if (period.isClosed()) {
            throw new BusinessException("該會計期間 (" + period.getPeriodName() + ") 已結帳鎖定，不得新增憑證");
        }

        validateAccountsUsable(conn, entries);

        String voucherNo = voucherDao.generateNextVoucherNo(conn, period.id(), year, month);
        // E1：公司名稱快照——建立當下自 system_meta.company_name 寫入本張傳票，
        // 公司日後改名不影響舊傳票（已過帳後受觸發器全面保護）。
        String companyNameSnapshot = getMetaValue(conn, "company_name", "");
        if (companyNameSnapshot == null) {
            companyNameSnapshot = "";
        }
        companyNameSnapshot = companyNameSnapshot.trim();
        // K 批：制單者簽名圖檔快照——建立草稿當下（同一交易內）快照
        // 制單者目前簽名版本識別＋SHA-256；未設定簽名時留空、不阻斷
        // 建立。所有建立路徑（一般／調整／年結／期初／沖銷草稿）皆經
        // 本方法，快照行為一致；沖銷草稿制單人為原傳票制單人，快照其
        // 目前簽名（比照一般傳票）。審核者快照於過帳時寫入（見 post）。
        SignatureImageService.SignatureSnapshot preparerSignature =
                SignatureImageService.currentSnapshot(conn, preparer.trim());
        Voucher draft = new Voucher(
                null,
                period.id(),
                voucherNo,
                voucherDate.trim(),
                summary.trim(),
                kind == null ? VoucherKind.TRANSFER.displayName() : kind.displayName(),
                companyNameSnapshot,
                "NORMAL",
                "DRAFT",
                preparer.trim(),
                null,
                preparerSignature.signatureId(),
                preparerSignature.version(),
                preparerSignature.sha256Hex(),
                null,
                null,
                null,
                reversedId,
                null,
                null,
                entries
        );

        Voucher created = voucherDao.create(conn, draft, entries);
        auditDao.log(conn, "CREATE_DRAFT", "vouchers", created.id(), preparer, null, "VoucherNo: " + voucherNo);

        // E2／AJ 批：公司名稱未設定只警告、不阻擋建立（商業名稱為記帳
        // 憑證應載明欄位；警告寫入審計供追蹤，UI 另有提示），但 AJ 批
        // 起過帳強制拒絕（見 post），須 CHECKER 補設定後才能過帳；
        // 本張草稿快照仍為建立當下值，不因事後補設定回填。
        if (companyNameSnapshot.isBlank()) {
            auditDao.log(conn, "COMPANY_NAME_MISSING_WARNING", "vouchers", created.id(), preparer,
                    null, "公司名稱未設定，本張傳票公司名稱快照為空；請由 CHECKER 於系統設定填寫商業名稱");
        }

        // P1-04 登帳期限：建草稿時只警告、不阻擋（阻擋只發生在過帳當下）。
        Optional<String> deadlineWarning = postingDeadlineWarning(voucherDate.trim());
        if (deadlineWarning.isPresent()) {
            auditDao.log(conn, "POSTING_DEADLINE_WARNING", "vouchers", created.id(), preparer,
                    null, deadlineWarning.get());
        }

        // 紅字沖銷：在同一交易中寫入發起紀錄，確保草稿與審計日誌原子性
        if (reversedId != null && reverseInitiator != null && !reverseInitiator.isBlank()) {
            String detail = "Created Draft: " + voucherNo;
            if (originVoucherNo != null && !originVoucherNo.isBlank()) {
                detail = "Origin: " + originVoucherNo + " | " + detail;
            }
            auditDao.log(conn, "REVERSE_INITIATED", "vouchers", created.id(),
                    reverseInitiator, originVoucherNo, detail);
        }

        return created;
    }

    public void post(long voucherId, String reviewer) {
        post(voucherId, reviewer, null);
    }

    /**
     * 過帳（含例外理由）。
     * @param exceptionReason CHECKER 例外核准理由：傳票逾兩個月登帳期限，或
     *                        觸發必要附件規則（WARN 模式）而無附件時必填；理由寫入審計紀錄。
     *                        ENFORCE 模式下即使有理由亦拒絕過帳。
     */
    public void post(long voucherId, String reviewer, String exceptionReason) {
        if (reviewer == null || reviewer.trim().isEmpty()) {
            throw new BusinessException("審核人不可為空");
        }

        try (Connection conn = DbManager.get()) {
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                post(conn, voucherId, reviewer, exceptionReason);
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                logDeniedAttempt(conn, "POST", voucherId, reviewer, e.getMessage());
                if (e instanceof BusinessException be) {
                    throw be;
                }
                throw new BusinessException("過帳失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (SQLException e) {
            throw new BusinessException("資料庫連線失敗: " + e.getMessage(), e);
        }
    }

    public void post(Connection conn, long voucherId, String reviewer) {
        post(conn, voucherId, reviewer, null);
    }

    public void post(Connection conn, long voucherId, String reviewer, String exceptionReason) {
        if (reviewer == null || reviewer.trim().isEmpty()) {
            throw new BusinessException("審核人不可為空");
        }

        String normReviewer = SessionContext.resolveOperator(reviewer);
        // 職責分離白名單：僅 CHECKER 可審核過帳；MAKER、ADMIN、AUDITOR 一律拒絕。
        // 拒絕訊息維持舊版措辭「僅會計師（審核人）有權審核過帳」，既有測試與 UI 依賴此措辭。
        SessionContext.requireOperatorRole(normReviewer, "僅會計師（審核人）有權審核過帳（職責分離原則：制單人不得自行過帳）", OperatorRole.CHECKER);

        try {
            Voucher voucher = voucherDao.findById(conn, voucherId)
                    .orElseThrow(() -> new BusinessException("傳票不存在: ID " + voucherId));

            if (!voucher.isDraft()) {
                throw new BusinessException("僅草稿狀態憑證可進行過帳，目前狀態: " + voucher.status());
            }

            if (voucher.preparer().equalsIgnoreCase(normReviewer)) {
                throw new BusinessException(
                        String.format("職責分離原則：制單人與審核人不得為同一人（制單人：%s，審核人：%s）",
                                voucher.preparer(), normReviewer));
            }

            // AJ 批公司名稱強制：system_meta.company_name 空白時拒絕過帳
            // （商業名稱為記帳憑證應載明欄位）。落位服務層 post()，
            // 本機 UI 與 socket 路徑（Operations 委派本方法）行為一致；
            // 建立草稿維持只警告＋審計（createDraftInternal），不阻擋制單。
            // 檢查對象為目前設定值，非本張草稿建立時快照：補設定後即可
            // 過帳，快照不回填（匯出如實顯示未設定，見文件揭露）。
            String currentCompanyName = getMetaValue(conn, "company_name", "");
            if (currentCompanyName == null || currentCompanyName.isBlank()) {
                throw new BusinessException(
                        "拒絕過帳：公司名稱（商業名稱）尚未設定，記帳憑證應載明商業名稱；"
                                + "請由會計師（CHECKER）於系統設定補填公司名稱後再過帳。");
            }

            // 針對紅字沖銷傳票執行雙人審核控制（Fail-Closed）
            if (voucher.reversedId() != null) {
                String checkInitiatorSql =
                        "SELECT operator FROM audit_log " +
                        "WHERE action = 'REVERSE_INITIATED' AND (record_id = ? OR record_id = ?) " +
                        "ORDER BY id DESC LIMIT 1";
                String initiator = null;
                try (PreparedStatement ps = conn.prepareStatement(checkInitiatorSql)) {
                    ps.setLong(1, voucherId);
                    ps.setLong(2, voucher.reversedId());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            initiator = rs.getString(1);
                        }
                    }
                }

                // Fail-Closed：缺少發起紀錄時拒絕過帳，防止雙人審核被繞過
                if (initiator == null || initiator.isBlank()) {
                    throw new BusinessException(
                            "紅字沖銷傳票缺少 REVERSE_INITIATED 發起紀錄，無法過帳。請重新發起沖銷以確保雙人審核可追蹤！");
                }

                if (initiator.equalsIgnoreCase(normReviewer)) {
                    throw new BusinessException(
                            String.format("職責分離原則：紅字沖銷發起人（%s）不得自行審核過帳該沖銷傳票，必須由第二位會計師審核！",
                                    initiator));
                }
            }

            // 每月折舊重複提列防線（過帳時點的權威檢查）：同一資產同一月份已有
            // 已過帳折舊時拒絕過帳，補上「先建兩張草稿、再逐張過帳」的缺口（草稿建立
            // 時另一張尚未過帳，草稿檢查看不到它）。折舊專屬邏輯委派
            // AdjustmentService.assertNoDuplicateMonthlyDepreciation，本方法本身
            // 保持通用（非每月折舊分錄、未登記資產、追補／迴轉／處分分錄皆直接放行；
            // 作廢或已被已過帳沖銷沖銷的原分錄不計入）。
            AdjustmentService.assertNoDuplicateMonthlyDepreciation(conn, voucher);

            validateBalance(voucher.entries());
            validateAccountsUsable(conn, voucher.entries());

            String normExceptionReason = exceptionReason == null ? null : exceptionReason.trim();

            // P0-02 必要附件規則（準則第 7 條）：種類在清單內且金額達門檻、又無有效附件時，
            // WARN 模式須由 CHECKER 填寫例外理由方可過帳（理由寫入審計紀錄）；
            // ENFORCE 模式一律拒絕過帳。規則未設定（種類清單為空）時不啟用。
            AttachmentRule rule = getAttachmentRule(conn);
            if (!rule.types().isEmpty()
                    && rule.types().contains(voucher.voucherKind().displayName())
                    && voucher.totalDebitMinor() >= rule.thresholdMinor()
                    && !hasActiveAttachment(conn, voucherId)) {
                if ("ENFORCE".equals(rule.mode())) {
                    throw new BusinessException(
                            "拒絕過帳：傳票 " + voucher.voucherNo() + "（" + voucher.voucherKind().displayName()
                            + "）依必要附件規則須附原始憑證（金額 "
                            + voucher.totalDebitMinor() + " 分達門檻 " + rule.thresholdMinor()
                            + " 分），目前無有效附件；ENFORCE 模式不接受例外過帳。");
                }
                if (normExceptionReason == null || normExceptionReason.isEmpty()) {
                    throw new BusinessException(
                            "傳票 " + voucher.voucherNo() + "（" + voucher.voucherKind().displayName()
                            + "）依必要附件規則須附原始憑證，目前無有效附件；"
                            + "WARN 模式下請由 CHECKER 填寫例外理由後再過帳。");
                }
                auditDao.log(conn, "ATTACH_RULE_WARN_EXCEPTION", "vouchers", voucherId, normReviewer,
                        null, "ruleMode=WARN; reason=" + normExceptionReason);
            }

            // P1-04 登帳期限（商會法第 34 條）：傳票日期距今天超過兩個月者阻擋過帳；
            // CHECKER 填寫例外理由可核准（理由寫入審計紀錄）。不回溯既有已過帳傳票。
            if (isOverdueForPosting(voucher.voucherDate(), today())) {
                if (normExceptionReason == null || normExceptionReason.isEmpty()) {
                    throw new BusinessException(
                            "拒絕過帳：傳票 " + voucher.voucherNo() + " 日期 " + voucher.voucherDate()
                            + " 已超過兩個月登帳期限（商會法第 34 條，最遲兩個月內登帳）；"
                            + "請由 CHECKER 填寫例外理由後再過帳。");
                }
                auditDao.log(conn, "POST_DEADLINE_EXCEPTION", "vouchers", voucherId, normReviewer,
                        null, "voucherDate=" + voucher.voucherDate() + "; reason=" + normExceptionReason);
            }

            // AJ 批手工折舊警告（不阻擋）：借記折舊費用科目（5208 或科目
            // 名稱含「折舊費用」，查科目表判定）且摘要非折舊調整專屬標籤
            // （【調整】折舊費用…，每月／用量提列路徑）者，寫審計
            // MANUAL_DEPRECIATION_WARNING 供追蹤重複提列風險，過帳照常。
            // 處分／報廢補提、耐用年限追補等系統路徑摘要非該標籤，借記
            // 折舊費用時亦會觸發本警告（僅審計、不阻擋，文件揭露）。
            warnIfManualDepreciation(conn, voucher, normReviewer);

            voucherDao.lockAndCheckDraft(conn, voucherId);
            // K 批：審核者簽名圖檔快照——過帳當下（同一交易內）快照
            // 審核者目前簽名版本識別＋SHA-256，與狀態轉 POSTED 同一
            // UPDATE 寫入，不事後改已過帳傳票；未設定簽名時留空、
            // 不阻斷過帳。所有過帳路徑（一般／調整／年結／反結／期初／
            // 沖銷）皆經本方法，快照行為一致。第三簽維持文字歷程。
            SignatureImageService.SignatureSnapshot reviewerSignature =
                    SignatureImageService.currentSnapshot(conn, normReviewer);
            voucherDao.markPosted(conn, voucherId, normReviewer,
                    reviewerSignature.signatureId(), reviewerSignature.version(),
                    reviewerSignature.sha256Hex());
            auditDao.log(conn, "POST", "vouchers", voucherId, normReviewer, "DRAFT", "POSTED");

            // P0-01 簽核紀錄：過帳時自動記錄制單人（PREPARER）與審核人（REVIEWER）。
            recordSignature(conn, voucherId, voucher.preparer(), "PREPARER");
            recordSignature(conn, voucherId, normReviewer, "REVIEWER");
        } catch (SQLException e) {
            throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
        }
    }

    /** 折舊調整專屬摘要標籤（每月／用量提列路徑，見 AdjustmentService）。 */
    private static final String DEPRECIATION_ADJUSTMENT_LABEL = "【調整】折舊費用";

    /**
     * AJ 批：手工折舊警告審計（不阻擋過帳）。傳票任一分錄借記折舊
     * 費用科目（科目代號 5208 或科目名稱含「折舊費用」，以科目表
     * 現行代號／名稱判定）且摘要不以折舊調整專屬標籤
     * {@link #DEPRECIATION_ADJUSTMENT_LABEL} 開頭時，於同一交易寫入
     * {@code MANUAL_DEPRECIATION_WARNING} 審計（列科目代號與借記
     * 金額分），提醒可能與登記簿每月提列重複；未登記資產的手工
     * 分錄不在重複提列防護範圍（文件揭露維持），本警告為其追蹤手段。
     */
    private void warnIfManualDepreciation(Connection conn, Voucher voucher, String reviewer)
            throws SQLException {
        String summary = voucher.summary() == null ? "" : voucher.summary().trim();
        if (summary.startsWith(DEPRECIATION_ADJUSTMENT_LABEL)) {
            return;
        }
        StringBuilder hits = new StringBuilder();
        for (VoucherEntry e : voucher.entries()) {
            if (e.debitMinor() <= 0) {
                continue;
            }
            Account acc = accountDao.findById(conn, e.accountId()).orElse(null);
            if (acc == null) {
                continue;
            }
            if ("5208".equals(acc.code())
                    || (acc.name() != null && acc.name().contains("折舊費用"))) {
                if (hits.length() > 0) {
                    hits.append(", ");
                }
                hits.append(acc.code()).append(' ').append(acc.name())
                        .append(" 借記 ").append(e.debitMinor()).append(" 分");
            }
        }
        if (hits.length() > 0) {
            auditDao.log(conn, "MANUAL_DEPRECIATION_WARNING", "vouchers", voucher.id(),
                    reviewer, null,
                    "手工折舊分錄（非【調整】折舊費用標籤）: " + hits
                            + "；請確認未與固定資產每月提列重複（警告不阻擋過帳）");
        }
    }

    public Voucher reverse(long originId, String reason, String operator) {
        return reverse(originId, null, reason, operator);
    }

    public Voucher reverse(long originId, String targetDate, String reason, String operator) {
        try (Connection conn = DbManager.get()) {
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Voucher rev = reverse(conn, originId, targetDate, reason, operator);
                conn.commit();
                return rev;
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof BusinessException be) {
                    throw be;
                }
                throw new BusinessException("沖銷失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (SQLException e) {
            throw new BusinessException("資料庫連線失敗: " + e.getMessage(), e);
        }
    }

    public Voucher reverse(Connection conn, long originId, String reason, String operator) {
        return reverse(conn, originId, null, reason, operator);
    }

    public Voucher reverse(Connection conn, long originId, String targetDate, String reason, String operator) {
        if (operator == null || operator.trim().isEmpty()) {
            throw new BusinessException("沖銷操作人不可為空");
        }
        if (reason == null || reason.trim().isEmpty()) {
            throw new BusinessException("請填寫沖銷原因");
        }

        String normOp = SessionContext.resolveOperator(operator);
        // 職責分離白名單：紅字沖銷為重大更正分錄，僅 CHECKER 可發起；
        // MAKER、ADMIN、AUDITOR 一律拒絕。
        SessionContext.requireOperatorRole(normOp, OperatorRole.CHECKER);

        try {
            Voucher origin = voucherDao.findById(conn, originId)
                    .orElseThrow(() -> new BusinessException("找不到指定原憑證 ID: " + originId));

            if (!origin.isPosted()) {
                throw new BusinessException("僅已過帳憑證可進行紅字沖銷，當前狀態為: " + origin.status());
            }

            String checkReversedSql = "SELECT COUNT(*) FROM vouchers WHERE reversed_id = ? AND status <> 'VOID'";
            try (PreparedStatement ps = conn.prepareStatement(checkReversedSql)) {
                ps.setLong(1, originId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getInt(1) > 0) {
                        throw new BusinessException("傳票 " + origin.voucherNo() + " 已經沖銷過，不可重複沖銷！");
                    }
                }
            }

            List<VoucherEntry> reversedEntries = new ArrayList<>();
            int lineNo = 1;
            for (VoucherEntry e : origin.entries()) {
                reversedEntries.add(new VoucherEntry(
                        lineNo++,
                        e.accountId(),
                        "沖銷: " + (e.memo() == null ? "" : e.memo()),
                        e.creditMinor(),
                        e.debitMinor()
                ));
            }

            String summary = "【沖銷】" + reason.trim();
            // 沖銷傳票預設沿用原憑證日期（同一會計期間），而非今天日期：
            // 更正分錄必須與原分錄落在同一期間，試算表／報表才能正確對沖歸零。
            // 以前預設用今天日期時，若原憑證是上個月、今天已跨月，沖銷會落在
            // 下一個月，導致原月份試算表看不到沖銷、餘額歸不了零（T07/T26 失敗原因）。
            // 若原期間已結帳，createDraftInternal 會以「已結帳鎖定」拒絕，
            // 此時須由呼叫端明確傳入 targetDate（未結帳期間）再沖銷。
            String draftDate = (targetDate != null && !targetDate.isBlank())
                    ? targetDate.trim()
                    : origin.voucherDate();

            // 沖銷傳票之制單人保留原傳票制單人（MAKER），以符合會計內控職責分離原則；
            // 審核時必須由另一位會計師審核，杜絕一人沖銷加過帳的風險
            String preparer = (origin.preparer() != null && !origin.preparer().trim().isEmpty())
                    ? OperatorRole.normalize(origin.preparer())
                    : "Amy";

            // 在同一交易中建立草稿並寫入 REVERSE_INITIATED，確保原子性。
            // 沖銷傳票沿用原傳票種類（傳票名稱不因沖銷而改變）。
            return createDraftInternal(conn, draftDate, summary, originId, origin.voucherKind(), preparer, reversedEntries,
                    normOp, origin.voucherNo());
        } catch (SQLException e) {
            throw new BusinessException("沖銷操作異常: " + e.getMessage(), e);
        }
    }

    public void updateDraft(long voucherId, String voucherDate, String summary, String operator, List<VoucherEntry> entries) {
        String normOp = SessionContext.resolveOperator(operator);
        // 職責分離白名單：僅 MAKER 可修改草稿；CHECKER、ADMIN、AUDITOR 一律拒絕。
        SessionContext.requireOperatorRole(normOp, OperatorRole.MAKER);

        validateBalance(entries);

        LocalDate date = LocalDate.parse(voucherDate.trim());
        int year = date.getYear();
        int month = date.getMonthValue();

        try (Connection conn = DbManager.get()) {
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Voucher origin = voucherDao.findById(conn, voucherId)
                        .orElseThrow(() -> new BusinessException("傳票不存在: ID " + voucherId));
                if (!origin.isDraft()) {
                    throw new BusinessException("非草稿憑證不得修改，違反審計軌跡原則");
                }

                FiscalPeriod targetPeriod = periodDao.getOrCreate(conn, year, month);
                if (targetPeriod.isClosed()) {
                    throw new BusinessException(String.format("目標日期所屬期間 %d年%02d月 已結帳鎖定，禁止將草稿調整至此期間", year, month));
                }

                validateAccountsUsable(conn, entries);

                // 檢查是否跨月：若修改後的日期所屬年月與原傳票編號月份不符，需重新生成該期間的傳票編號
                String expectedPrefix = String.format("%04d-%02d-", year, month);
                String updatedVoucherNo = origin.voucherNo();
                if (!updatedVoucherNo.startsWith(expectedPrefix)) {
                    updatedVoucherNo = voucherDao.generateNextVoucherNo(conn, targetPeriod.id(), year, month);
                }

                // 草稿修改保留建立時公司名稱快照與制單者簽名快照
                // （快照時點為建立草稿當下，修改不重新快照）。
                Voucher updated = new Voucher(
                        voucherId,
                        targetPeriod.id(),
                        updatedVoucherNo,
                        voucherDate.trim(),
                        summary.trim(),
                        origin.voucherName(),
                        origin.companyName(),
                        origin.voucherType(),
                        "DRAFT",
                        origin.preparer(),
                        null,
                        origin.preparerSignatureId(),
                        origin.preparerSignatureVersion(),
                        origin.preparerSignatureSha256(),
                        null,
                        null,
                        null,
                        origin.reversedId(),
                        origin.createdAt(),
                        null,
                        entries
                );

                voucherDao.updateDraft(conn, updated, entries);
                String auditDetail = origin.voucherNo().equals(updatedVoucherNo)
                        ? "Summary: " + summary.trim()
                        : String.format("Summary: %s | VoucherNo changed: %s -> %s", summary.trim(), origin.voucherNo(), updatedVoucherNo);
                auditDao.log(conn, "UPDATE_DRAFT", "vouchers", voucherId, normOp, origin.summary(), auditDetail);

                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                logDeniedAttempt(conn, "UPDATE_DRAFT", voucherId, normOp, e.getMessage());
                if (e instanceof BusinessException be) {
                    throw be;
                }
                throw new BusinessException("更新草稿失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (SQLException e) {
            throw new BusinessException("資料庫連線失敗: " + e.getMessage(), e);
        }
    }

    public void deleteDraft(long voucherId, String operator) {
        String normOp = SessionContext.resolveOperator(operator);
        // 職責分離白名單：僅 MAKER 可刪除草稿（已是白名單寫法，改用中央 helper 以求一致）。
        SessionContext.requireOperatorRole(normOp, OperatorRole.MAKER);

        try (Connection conn = DbManager.get()) {
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                Voucher origin = voucherDao.findById(conn, voucherId)
                        .orElseThrow(() -> new BusinessException("傳票不存在: ID " + voucherId));
                if (!origin.isDraft()) {
                    throw new BusinessException("已過帳憑證不得刪除，請使用紅字沖銷");
                }

                voucherDao.deleteDraft(conn, voucherId);
                auditDao.log(conn, "DELETE_DRAFT", "vouchers", voucherId, normOp, origin.summary(), null);

                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                logDeniedAttempt(conn, "DELETE_DRAFT", voucherId, normOp, e.getMessage());
                if (e instanceof BusinessException be) {
                    throw be;
                }
                throw new BusinessException("刪除草稿失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (SQLException e) {
            throw new BusinessException("資料庫連線失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 作廢（VOID）傳票草稿。
     *
     * <p>VOID 規則（以 schema.sql 觸發器為準）：
     * <ul>
     *   <li>僅 DRAFT 可作廢為 VOID：觸發器 trg_voucher_status_lock 僅禁止
     *       POSTED -&gt; 非 POSTED 與 VOID -&gt; 非 VOID，DRAFT -&gt; VOID 不受阻。</li>
     *   <li>POSTED 傳票絕對不得直接作廢：觸發器 trg_voucher_no_update /
     *       trg_voucher_status_lock 禁止已過帳憑證任何修改，必須以紅字沖銷
     *       {@link #reverse(long, String, String)} 更正，保留完整審計軌跡。</li>
     *   <li>VOID 為終態，不可復原（VOID -&gt; 任何狀態皆被觸發器禁止）。</li>
     *   <li>作廢須由 CHECKER 執行（審核權），理由必填，並寫入 VOID 審計日誌；
     *       與物理刪除草稿（deleteDraft，MAKER 執行、整列刪除）不同，作廢保留
     *       傳票列與分錄供日後查核。</li>
     *   <li>AJ 批：作廢處分／報廢草稿時，同一交易回復資產狀態為 ACTIVE
     *       （清除處分欄位、寫 ASSET_STATUS_RESTORED 審計）；資產狀態已被
     *       覆蓋者不改動、寫 ASSET_STATUS_RESTORE_SKIPPED 警告人工處理。
     *       物理刪除處分草稿（deleteDraft）不回復資產狀態（已知限制）。</li>
     * </ul>
     */
    public void voidDraft(long voucherId, String reason, String operator) {
        try (Connection conn = DbManager.get()) {
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                voidDraft(conn, voucherId, reason, operator);
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                logDeniedAttempt(conn, "VOID_DRAFT", voucherId, operator, e.getMessage());
                if (e instanceof BusinessException be) {
                    throw be;
                }
                throw new BusinessException("作廢草稿失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (SQLException e) {
            throw new BusinessException("資料庫連線失敗: " + e.getMessage(), e);
        }
    }

    public void voidDraft(Connection conn, long voucherId, String reason, String operator) {
        if (operator == null || operator.trim().isEmpty()) {
            throw new BusinessException("作廢操作人不可為空");
        }
        if (reason == null || reason.trim().isEmpty()) {
            throw new BusinessException("作廢必須填寫原因，以利事後稽核");
        }
        String normOp = SessionContext.resolveOperator(operator);
        // 職責分離白名單：僅 CHECKER 可作廢草稿；MAKER、ADMIN、AUDITOR 一律拒絕。
        SessionContext.requireOperatorRole(normOp, OperatorRole.CHECKER);

        try {
            Voucher voucher = voucherDao.findById(conn, voucherId)
                    .orElseThrow(() -> new BusinessException("傳票不存在: ID " + voucherId));
            if (voucher.isVoid()) {
                throw new BusinessException("傳票 " + voucher.voucherNo() + " 已經作廢（VOID 為終態，不可重複作廢或復原）");
            }
            if (voucher.isPosted()) {
                throw new BusinessException("已過帳傳票不得直接作廢（POSTED 為不可變狀態），請使用紅字沖銷更正");
            }
            if (!voucher.isDraft()) {
                throw new BusinessException("僅草稿狀態傳票可作廢，目前狀態: " + voucher.status());
            }

            voucherDao.markVoid(conn, voucherId, normOp);
            auditDao.log(conn, "VOID", "vouchers", voucherId, normOp, "DRAFT", "VOID; reason=" + reason.trim());

            // AJ 批處分／報廢草稿作廢回復：資產於建立處分／報廢草稿時即
            // 標記 DISPOSED／RETIRED（disposal_voucher_id 指向該草稿）；
            // 草稿作廢時同一交易回復 ACTIVE 並清除處分欄位，資產可重新
            // 處分／提列，寫 ASSET_STATUS_RESTORED 審計。若該傳票仍被
            // 資產參照但狀態已非 DISPOSED／RETIRED（已被其他流程覆蓋），
            // 不擅自改動，寫 ASSET_STATUS_RESTORE_SKIPPED 警告人工處理。
            restoreDisposedAssetsOnVoid(conn, voucherId, normOp);
        } catch (SQLException e) {
            throw new BusinessException("資料庫操作異常: " + e.getMessage(), e);
        }
    }

    /**
     * AJ 批：作廢處分／報廢草稿時回復資產狀態（與作廢同一交易）。
     * 回復條件：{@code fixed_assets.disposal_voucher_id} 指向本傳票且
     * 狀態為 DISPOSED／RETIRED；回復為 ACTIVE 並清除 disposal_date／
     * retired_date／disposal_proceeds_minor／disposal_voucher_id。
     * 參照存在但狀態不符者不改動、寫警告審計。fixed_assets 表不存在
     * 的舊帳套直接略過（作廢本身不受影響）。
     */
    private void restoreDisposedAssetsOnVoid(Connection conn, long voucherId, String operator)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'fixed_assets'");
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next() || rs.getLong(1) == 0) {
                return;
            }
        }
        List<String[]> referencing = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT asset_code, status FROM fixed_assets WHERE disposal_voucher_id = ?")) {
            ps.setLong(1, voucherId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    referencing.add(new String[]{rs.getString(1), rs.getString(2)});
                }
            }
        }
        if (referencing.isEmpty()) {
            return;
        }
        int restored;
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE fixed_assets SET status = 'ACTIVE', disposal_date = NULL, "
                        + "retired_date = NULL, disposal_proceeds_minor = 0, "
                        + "disposal_voucher_id = NULL "
                        + "WHERE disposal_voucher_id = ? AND status IN ('DISPOSED', 'RETIRED')")) {
            ps.setLong(1, voucherId);
            restored = ps.executeUpdate();
        }
        for (String[] asset : referencing) {
            String assetCode = asset[0];
            String status = asset[1];
            if ("DISPOSED".equals(status) || "RETIRED".equals(status)) {
                auditDao.log(conn, "ASSET_STATUS_RESTORED", "fixed_assets", voucherId,
                        operator, status,
                        "ACTIVE; asset_code=" + assetCode
                                + "; 處分／報廢草稿作廢，資產狀態回復 ACTIVE");
            } else {
                auditDao.log(conn, "ASSET_STATUS_RESTORE_SKIPPED", "fixed_assets", voucherId,
                        operator, status,
                        "asset_code=" + assetCode + "; 狀態 " + status
                                + " 非 DISPOSED／RETIRED（已被覆蓋），未回復，請人工確認資產狀態");
            }
        }
        if (restored == 0 && referencing.stream()
                .anyMatch(a -> "DISPOSED".equals(a[1]) || "RETIRED".equals(a[1]))) {
            // 理論上不可達（同一交易內先查後改）；保留防禦，避免靜默不一致。
            throw new BusinessException("資產狀態回復失敗，請人工確認固定資產登記簿");
        }
    }

    private void logDeniedAttempt(Connection conn, String action, Long voucherId, String operator, String errorMsg) {
        try {
            boolean auto = conn.getAutoCommit();
            conn.setAutoCommit(true);
            auditDao.log(conn, "DENIED_" + action, "vouchers", voucherId, operator, null, "Reason: " + errorMsg);
            conn.setAutoCommit(auto);
        } catch (Exception err) {
            System.err.println("WARN: 審計日誌寫入失敗: " + err.getMessage());
        }
    }
}
