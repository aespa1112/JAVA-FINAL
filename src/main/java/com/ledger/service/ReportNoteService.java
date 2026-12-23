package com.ledger.service;

import com.ledger.config.SessionContext;
import com.ledger.dao.ReportDao;
import com.ledger.dao.ReportDaoExtra;
import com.ledger.dao.ReportNoteDao;
import com.ledger.dao.ReportNoteDao.FieldType;
import com.ledger.dao.ReportNoteDao.FieldValue;
import com.ledger.dao.ReportNoteDao.NoteFieldDef;
import com.ledger.dao.ReportNoteDao.NoteType;
import com.ledger.dao.ReportNoteDao.ReportNote;
import com.ledger.exception.BusinessException;
import com.ledger.model.OperatorRole;
import com.ledger.util.MoneyUtil;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 財務報表附註服務（商會法第 28、29 條揭露；P1-03，L 批結構化欄位）。
 *
 * <p>機制重點——可輸入、可版本化、可匯出，不自動推導假數字：</p>
 * <ul>
 *   <li>附註內容一律人工輸入；本服務只做格式／權限驗證，不從傳票或科目餘額推導附註文字。</li>
 *   <li>每次編輯皆產生新版本（舊版保留可查），版本號由 {@link ReportNoteDao} 按
 *       （年度、類型）遞增。</li>
 *   <li>寫入限 MAKER／CHECKER（職責分離白名單；ADMIN 與 AUDITOR 不可寫入，
 *       AUDITOR 全系統唯讀）。操作人身分以 {@link SessionContext} 為準，
 *       正式環境未登入時拒絕。</li>
 *   <li>L 批：每類附註有結構化欄位定義（{@link NoteType#fields()}，系統
 *       欄位設計，參考 EAS 附註揭露常見項目，不宣稱為法規要求）。
 *       {@link #saveNoteFields} 依定義驗證必填與格式（金額經 MoneyUtil
 *       以 minor units 儲存、日期 yyyy-MM-dd、比率 0–100、正整數）；
 *       「說明」欄位必填且即 report_notes.content，舊自由文字 API
 *       {@link #saveNote} 等同僅填說明欄位，舊資料零改寫對應說明欄位。</li>
 *   <li>M4：OCI 附註「本期金額」（oci_amount）唯讀勾稽
 *       （{@link #checkOciReconciliation}）：與附註所屬年度 34xx 淨變動
 *       （報表同一計算來源 {@link ReportDaoExtra#ociChange}）比對，
 *       不一致僅警告、不阻擋儲存、不自動改寫任一邊；未填本期金額
 *       （選填欄位）不警告。</li>
 * </ul>
 */
public class ReportNoteService {

    private static final DateTimeFormatter UPDATED_AT_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 單行文字欄位長度上限。 */
    static final int MAX_TEXT_LENGTH = 500;
    /** 說明（多行自由文字）長度上限。 */
    static final int MAX_DESCRIPTION_LENGTH = 10_000;

    private final ReportNoteDao noteDao;
    private final ReportDaoExtra reportDaoExtra;

    public ReportNoteService() {
        this(new ReportNoteDao());
    }

    public ReportNoteService(ReportNoteDao noteDao) {
        this(noteDao, new ReportDaoExtra());
    }

    public ReportNoteService(ReportNoteDao noteDao, ReportDaoExtra reportDaoExtra) {
        this.noteDao = noteDao;
        this.reportDaoExtra = reportDaoExtra;
    }

    /** 某類附註的結構化欄位定義（供 UI 呈現與呼叫端組裝輸入）。 */
    public List<NoteFieldDef> fieldDefinitions(String noteType) {
        NoteType type = NoteType.fromCode(noteType);
        if (type == null) {
            throw new BusinessException("附註類型無效: " + noteType);
        }
        return type.fields();
    }

    /**
     * 儲存（新增一版）附註——舊自由文字 API：{@code content} 對應「說明」
     * 欄位，其餘結構化欄位不填。標題為空時以類型名稱補預設標題；內容不得為空。
     *
     * @return 新產生的版本
     */
    public ReportNote saveNote(int fiscalYear, String noteType, String title, String content, String operator) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put(ReportNoteDao.DESCRIPTION_KEY, content);
        return saveNoteFields(fiscalYear, noteType, title, fields, operator);
    }

    /**
     * 儲存（新增一版）結構化附註：依該類欄位定義驗證——未知欄位拒絕、
     * 必填（說明）不可空、選填欄位空白視為未填、填寫時依型別驗證格式
     * 並正規化（金額元字串→minor units、日期 yyyy-MM-dd、比率 0–100、
     * 正整數、文字長度上限）。標題為空時以類型名稱補預設標題。
     *
     * @param fields 欄位 key→輸入文字值（金額為元，如 "1234.56"）
     * @return 新產生的版本（含全部欄位值）
     */
    public ReportNote saveNoteFields(int fiscalYear, String noteType, String title,
                                     Map<String, String> fields, String operator) {
        NoteType type = NoteType.fromCode(noteType);
        if (type == null) {
            throw new BusinessException("附註類型無效: " + noteType);
        }
        if (fiscalYear < 1900 || fiscalYear > 2100) {
            throw new BusinessException("附註年度無效: " + fiscalYear + "（須為 1900–2100）");
        }
        if (fields == null) {
            throw new BusinessException("附註內容不可為空");
        }
        for (String key : fields.keySet()) {
            if (type.fieldDef(key) == null) {
                throw new BusinessException("附註類型 " + type.label() + " 無此欄位: " + key);
            }
        }
        String description = null;
        List<FieldValue> fieldValues = new ArrayList<>();
        for (NoteFieldDef def : type.fields()) {
            String raw = fields.get(def.key());
            if (raw == null || raw.isBlank()) {
                if (def.required()) {
                    throw new BusinessException("附註欄位「" + def.label() + "」不可為空");
                }
                continue;
            }
            FieldValue value = validateAndNormalize(def, raw.trim());
            if (ReportNoteDao.DESCRIPTION_KEY.equals(def.key())) {
                description = value.valueText();
            } else {
                fieldValues.add(value);
            }
        }
        String normOperator = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOperator, OperatorRole.MAKER, OperatorRole.CHECKER);
        String finalTitle = (title == null || title.isBlank()) ? type.label() : title.trim();
        String updatedAt = LocalDateTime.now().format(UPDATED_AT_FORMAT);
        try {
            return noteDao.insertNewVersion(fiscalYear, type.code(), finalTitle,
                    description, normOperator, updatedAt, fieldValues);
        } catch (SQLException e) {
            throw new BusinessException("儲存附註失敗: " + e.getMessage(), e);
        }
    }

    /** 依欄位型別驗證格式並正規化；不合格式時拋 BusinessException 指出欄位。 */
    private static FieldValue validateAndNormalize(NoteFieldDef def, String raw) {
        try {
            return switch (def.type()) {
                case TEXT -> {
                    if (raw.length() > MAX_TEXT_LENGTH) {
                        throw new BusinessException("附註欄位「" + def.label() + "」超過 "
                                + MAX_TEXT_LENGTH + " 字上限");
                    }
                    yield new FieldValue(def.key(), def.type(), raw, null);
                }
                case LONG_TEXT -> {
                    if (raw.length() > MAX_DESCRIPTION_LENGTH) {
                        throw new BusinessException("附註欄位「" + def.label() + "」超過 "
                                + MAX_DESCRIPTION_LENGTH + " 字上限");
                    }
                    yield new FieldValue(def.key(), def.type(), raw, null);
                }
                case AMOUNT -> {
                    // 金額：元輸入，經 MoneyUtil 轉 minor units 儲存（不用 double/float）。
                    // 嚴格格式：BigDecimal 可解析且小數位數不超過 2（分以下不捨入假裝精確）。
                    BigDecimal major = new BigDecimal(raw.replace(",", ""));
                    if (major.scale() > 2) {
                        throw new BusinessException("附註欄位「" + def.label()
                                + "」金額小數位數不可超過 2 位（分）: " + raw);
                    }
                    yield new FieldValue(def.key(), def.type(), null, MoneyUtil.toMinor(major));
                }
                case DATE -> {
                    LocalDate date = LocalDate.parse(raw);
                    yield new FieldValue(def.key(), def.type(), date.toString(), null);
                }
                case RATIO -> {
                    BigDecimal ratio = new BigDecimal(raw);
                    if (ratio.compareTo(BigDecimal.ZERO) < 0
                            || ratio.compareTo(new BigDecimal("100")) > 0
                            || ratio.scale() > 2) {
                        throw new BusinessException("附註欄位「" + def.label()
                                + "」比率須為 0–100 的百分比數值（小數至多 2 位）: " + raw);
                    }
                    yield new FieldValue(def.key(), def.type(),
                            ratio.stripTrailingZeros().toPlainString(), null);
                }
                case INTEGER -> {
                    long value = Long.parseLong(raw);
                    if (value <= 0 || value > Integer.MAX_VALUE) {
                        throw new BusinessException("附註欄位「" + def.label()
                                + "」須為正整數: " + raw);
                    }
                    yield new FieldValue(def.key(), def.type(), Long.toString(value), null);
                }
            };
        } catch (NumberFormatException | DateTimeParseException e) {
            throw new BusinessException("附註欄位「" + def.label() + "」格式無效（"
                    + def.hint() + "）: " + raw, e);
        }
    }

    /** 某（年度、類型）的最新一版；無資料時為空。 */
    public Optional<ReportNote> getLatest(int fiscalYear, String noteType) {
        try {
            return noteDao.findLatest(fiscalYear, noteType);
        } catch (SQLException e) {
            throw new BusinessException("查詢附註失敗: " + e.getMessage(), e);
        }
    }

    /** 某年度各類型最新一版（依類型代號排序）。 */
    public List<ReportNote> listLatest(int fiscalYear) {
        try {
            return noteDao.findLatestAll(fiscalYear);
        } catch (SQLException e) {
            throw new BusinessException("查詢附註失敗: " + e.getMessage(), e);
        }
    }

    /** 某（年度、類型）的全部版本（版號由新到舊）。 */
    public List<ReportNote> getHistory(int fiscalYear, String noteType) {
        try {
            return noteDao.findHistory(fiscalYear, noteType);
        } catch (SQLException e) {
            throw new BusinessException("查詢附註歷史失敗: " + e.getMessage(), e);
        }
    }

    /** 某（年度、類型、版號）的特定舊版。 */
    public Optional<ReportNote> getVersion(int fiscalYear, String noteType, int version) {
        try {
            return noteDao.findVersion(fiscalYear, noteType, version);
        } catch (SQLException e) {
            throw new BusinessException("查詢附註舊版失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 流動與非流動分類標準揭露文字：優先取當年度 report_notes 的
     * CLASSIFICATION_STANDARD 最新版「說明」欄位（content）；若無，取程式
     * 現有分類規則的預設文字（{@link ReportDao#defaultClassificationStandardText()}）。
     */
    public String getClassificationDisclosure(int fiscalYear) {
        Optional<ReportNote> saved = getLatest(fiscalYear, NoteType.CLASSIFICATION_STANDARD.code());
        if (saved.isPresent() && saved.get().content() != null && !saved.get().content().isBlank()) {
            return saved.get().content();
        }
        return ReportDao.defaultClassificationStandardText();
    }

    /**
     * OCI 附註勾稽結果（M4，金額皆 minor units）。
     * {@code differenceMinor} 定義為<b>附註金額 − 34xx 淨變動</b>
     * （正值表示附註金額大於帳上 34xx 淨變動，負值反之）。
     */
    public record OciNoteReconciliation(int fiscalYear, long noteAmountMinor,
                                        long ledgerOciMinor, long differenceMinor) {
        /** 附註金額與 34xx 淨變動是否一致（差異為 0）。 */
        public boolean matches() {
            return differenceMinor == 0L;
        }

        /** 帶正負號的差異金額（元字串，如 +299,500.00／-500.00）。 */
        public String signedDifferenceText() {
            return (differenceMinor > 0 ? "+" : "") + MoneyUtil.format(differenceMinor);
        }

        /** 不一致時的警告文字（一致時亦可產生，內容明示差異方向定義）。 */
        public String warningText() {
            return "OCI 附註勾稽警告（" + fiscalYear + " 年度）：附註本期金額 "
                    + MoneyUtil.format(noteAmountMinor) + " 元與該年度 34xx 淨變動 "
                    + MoneyUtil.format(ledgerOciMinor) + " 元不一致，差異（附註金額 − 34xx 淨變動）= "
                    + signedDifferenceText() + " 元。僅警告，不阻擋儲存、不自動改寫任一邊，請人工核對。";
        }

        /** 匯出附註欄位明細的差異加註（M4）。 */
        public String exportAnnotation() {
            return "OCI勾稽警告：差異（附註金額−34xx淨變動）=" + signedDifferenceText()
                    + "元（附註金額=" + MoneyUtil.format(noteAmountMinor)
                    + "元；34xx淨變動=" + MoneyUtil.format(ledgerOciMinor) + "元）";
        }
    }

    /**
     * OCI 附註唯讀勾稽（M4）：比對附註「本期其他綜合損益金額」
     * （{@code oci_amount}，人工登錄）與附註所屬年度的 34xx 淨變動。
     * 34xx 淨變動採報表同一計算來源
     * {@link ReportDaoExtra#ociChange}（期間為該年度 1 月 1 日至
     * 12 月 31 日、已過帳非年結傳票、34xx EQUITY 貸方淨額變動），
     * 不另寫一套口徑。金額以 minor units 比較，差異定義為
     * 附註金額 − 34xx 淨變動。
     *
     * <p>非 OCI 附註、或未填本期金額（選填欄位）時回傳空（不警告）；
     * 本方法唯讀，不修改附註或帳務資料。</p>
     */
    public Optional<OciNoteReconciliation> checkOciReconciliation(ReportNote note) {
        if (note == null
                || !NoteType.OTHER_COMPREHENSIVE_INCOME.code().equals(note.noteType())) {
            return Optional.empty();
        }
        String rawAmount = note.fieldValue(ReportNoteDao.OCI_AMOUNT_KEY);
        if (rawAmount == null || rawAmount.isBlank()) {
            return Optional.empty();
        }
        long noteAmountMinor;
        try {
            noteAmountMinor = MoneyUtil.toMinor(rawAmount.trim());
        } catch (RuntimeException e) {
            throw new BusinessException("OCI 附註本期金額格式無效: " + rawAmount, e);
        }
        int year = note.fiscalYear();
        long ledgerOciMinor;
        try {
            ledgerOciMinor = reportDaoExtra.ociChange(year + "-01-01", year + "-12-31");
        } catch (SQLException e) {
            throw new BusinessException("OCI 附註勾稽查詢 34xx 淨變動失敗: " + e.getMessage(), e);
        }
        long differenceMinor;
        try {
            differenceMinor = Math.subtractExact(noteAmountMinor, ledgerOciMinor);
        } catch (ArithmeticException e) {
            throw new BusinessException("OCI 附註勾稽差異金額溢位", e);
        }
        return Optional.of(new OciNoteReconciliation(
                year, noteAmountMinor, ledgerOciMinor, differenceMinor));
    }

    /**
     * OCI 附註勾稽警告文字（M4）：不一致時回傳警告，一致／未填本期
     * 金額／非 OCI 附註時回傳空。供儲存與匯出時顯示，不阻擋任何操作。
     */
    public Optional<String> ociReconciliationWarning(ReportNote note) {
        return checkOciReconciliation(note)
                .filter(r -> !r.matches())
                .map(OciNoteReconciliation::warningText);
    }

    /** 當年度是否有人工登錄的分類標準附註（供匯出時標示來源用）。 */
    public boolean hasSavedClassificationStandard(int fiscalYear) {
        return getLatest(fiscalYear, NoteType.CLASSIFICATION_STANDARD.code()).isPresent();
    }

    // ---- 附註缺漏警告（AF 批：年結／報表匯出前警告、不阻擋） ----

    /**
     * 必填附註類型集合（系統設計，AF 批）：每年度應有最新版的四類——
     * 財務報表附註、重大會計政策、流動與非流動分類標準、盈餘分配限制。
     * 其餘四類（重大或有負債、重大期後事項、其他綜合損益、其他必要
     * 揭露）屬事項發生才揭露，不列必填。此集合為系統設計，
     * 不宣稱為法規逐項要求；缺漏僅警告、不阻擋年結或匯出。
     */
    public static final List<NoteType> REQUIRED_NOTE_TYPES = List.of(
            NoteType.GENERAL,
            NoteType.ACCOUNTING_POLICY,
            NoteType.CLASSIFICATION_STANDARD,
            NoteType.PROFIT_DISTRIBUTION);

    /** 某年度缺少最新版的必填附註類型（依 {@link #REQUIRED_NOTE_TYPES} 順序）。 */
    public List<NoteType> missingRequiredNoteTypes(int fiscalYear) {
        List<NoteType> missing = new ArrayList<>();
        for (NoteType type : REQUIRED_NOTE_TYPES) {
            if (getLatest(fiscalYear, type.code()).isEmpty()) {
                missing.add(type);
            }
        }
        return missing;
    }

    /**
     * 附註缺漏警告文字（AF 批）：必填類型有缺漏時回傳明示缺漏清單的
     * 警告，齊全時回傳空。比照公司名稱警告模式：只警告、不阻擋。
     */
    public Optional<String> missingNoteWarning(int fiscalYear) {
        List<NoteType> missing = missingRequiredNoteTypes(fiscalYear);
        if (missing.isEmpty()) {
            return Optional.empty();
        }
        StringBuilder sb = new StringBuilder();
        sb.append(fiscalYear).append(" 年度必填附註缺漏（系統設計必填集合）：");
        for (int i = 0; i < missing.size(); i++) {
            if (i > 0) {
                sb.append("、");
            }
            sb.append(missing.get(i).label());
        }
        sb.append("。附註可全缺為已知取捨，本警告不阻擋年結或匯出，")
                .append("請於報表分頁補齊附註後再對外提供。");
        return Optional.of(sb.toString());
    }

    /**
     * 附註缺漏警告寫入審計（AF 批，比照 COMPANY_NAME_MISSING_WARNING）：
     * 有缺漏時以 NOTE_MISSING_WARNING 記錄年度、情境與缺漏清單並回傳
     * 警告文字；齊全時不寫審計、回傳空。不阻擋呼叫端操作。
     *
     * @param context 情境標籤（如「年結」「報表匯出」），僅入審計與訊息
     */
    public Optional<String> recordMissingNoteWarning(int fiscalYear, String operator, String context) {
        Optional<String> warning = missingNoteWarning(fiscalYear);
        if (warning.isEmpty()) {
            return warning;
        }
        try (java.sql.Connection conn = com.ledger.config.DbManager.get()) {
            new com.ledger.dao.AuditDao().log(conn, "NOTE_MISSING_WARNING", "report_notes", null,
                    operator, null,
                    (context == null || context.isBlank() ? "" : context + "：") + warning.get());
        } catch (SQLException e) {
            throw new BusinessException("附註缺漏警告審計寫入失敗: " + e.getMessage(), e);
        }
        return warning;
    }
}
