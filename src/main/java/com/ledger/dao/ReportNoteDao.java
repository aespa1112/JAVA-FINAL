package com.ledger.dao;

import com.ledger.config.DbManager;
import com.ledger.util.MoneyUtil;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 財務報表附註（report_notes）資料存取。
 *
 * <p>版本化設計：同一（年度、類型）每次編輯皆以新 {@code version} 插入一列，
 * 舊版保留可查，絕不 UPDATE／DELETE 舊版。UNIQUE(fiscal_year, note_type, version)
 * 由 schema v9 保證。</p>
 *
 * <p>附註內容一律人工輸入，本層不推導任何數字；附註類型與商會法第 28、29 條
 * 揭露項目對應（見 {@link NoteType}）。</p>
 *
 * <p>L 批（schema v15）結構化欄位：每類附註有欄位定義（{@link NoteFieldDef}：
 * 欄位名／型別／必填），非「說明」欄位的值存於子表 {@code report_note_fields}
 * （金額以 minor units 存 {@code value_minor}，其餘型別存正規化文字
 * {@code value_text}；列不可 UPDATE／DELETE，與附註版本同為不可變紀錄）。
 * 「說明」欄位（key={@value #DESCRIPTION_KEY}）不另存子表，其權威值即
 * {@code report_notes.content} 本身——v14 以前舊資料的自由文字因此零改寫
 * 直接對應「說明」欄位，讀取時合成 fields map；既有 content 語意
 * （分類標準揭露、匯出內容欄）完全不變。欄位定義為本系統欄位設計，
 * 參考 EAS 附註揭露常見項目，不宣稱為法規要求。</p>
 */
public class ReportNoteDao {

    /** 「說明」自由文字欄位的 key；其值即 report_notes.content（見類別說明）。 */
    public static final String DESCRIPTION_KEY = "description";

    /** OCI 附註「本期其他綜合損益金額」欄位的 key（M4 勾稽對象，選填金額）。 */
    public static final String OCI_AMOUNT_KEY = "oci_amount";

    /** 附註欄位型別（值與 schema v15 report_note_fields.field_type 一致）。 */
    public enum FieldType {
        /** 單行文字。 */
        TEXT,
        /** 多行自由文字（說明欄位）。 */
        LONG_TEXT,
        /** 金額（元輸入、minor units 儲存，經 MoneyUtil；可為負數）。 */
        AMOUNT,
        /** 日期（yyyy-MM-dd）。 */
        DATE,
        /** 比率（百分比數值 0–100，如 10 表示 10%）。 */
        RATIO,
        /** 正整數（如營業週期月數）。 */
        INTEGER
    }

    /**
     * 單一欄位定義（系統欄位設計，非法規要求）。
     *
     * @param key      欄位代號（儲存與 API 使用，英文 snake_case）
     * @param label    欄位名稱（UI／匯出顯示）
     * @param type     型別（決定格式驗證與儲存方式）
     * @param required 是否必填（目前每類僅「說明」必填，承接舊自由文字
     *                 API 與舊資料；其餘欄位選填，填寫時驗證格式）
     */
    public record NoteFieldDef(String key, String label, FieldType type, boolean required) {
        /** UI 輸入提示（依型別）。 */
        public String hint() {
            return switch (type) {
                case TEXT -> "文字";
                case LONG_TEXT -> "自由文字說明";
                case AMOUNT -> "金額（元，可為負數，如 1234.56）";
                case DATE -> "日期（yyyy-MM-dd）";
                case RATIO -> "百分比 0–100（如 10 表示 10%）";
                case INTEGER -> "正整數";
            };
        }
    }

    private static NoteFieldDef description() {
        return new NoteFieldDef(DESCRIPTION_KEY, "說明", FieldType.LONG_TEXT, true);
    }

    private static NoteFieldDef text(String key, String label) {
        return new NoteFieldDef(key, label, FieldType.TEXT, false);
    }

    private static NoteFieldDef amount(String key, String label) {
        return new NoteFieldDef(key, label, FieldType.AMOUNT, false);
    }

    /** 附註類型（值與資料庫 note_type 一致；OTHER_COMPREHENSIVE_INCOME 為 L 批新增）。 */
    public enum NoteType {
        GENERAL("GENERAL", "財務報表附註", List.of(
                text("basis_of_preparation", "編製基礎"),
                description())),
        ACCOUNTING_POLICY("ACCOUNTING_POLICY", "重大會計政策", List.of(
                text("policy_area", "政策項目"),
                text("method", "採用方法"),
                amount("change_effect_amount", "政策變更影響金額"),
                description())),
        CONTINGENT_LIABILITY("CONTINGENT_LIABILITY", "重大或有負債", List.of(
                text("contingency_type", "或有事項類別"),
                amount("estimated_amount", "估計金額"),
                new NoteFieldDef("probability", "發生可能性", FieldType.RATIO, false),
                new NoteFieldDef("expected_resolution_date", "預計解決日期", FieldType.DATE, false),
                description())),
        SUBSEQUENT_EVENT("SUBSEQUENT_EVENT", "重大期後事項", List.of(
                new NoteFieldDef("event_date", "事項發生日期", FieldType.DATE, false),
                text("event_type", "事項類別"),
                amount("financial_impact_amount", "財務影響金額"),
                description())),
        CLASSIFICATION_STANDARD("CLASSIFICATION_STANDARD", "流動與非流動分類標準", List.of(
                new NoteFieldDef("operating_cycle_months", "營業週期（月）", FieldType.INTEGER, false),
                text("current_asset_criteria", "流動資產分類標準"),
                text("current_liability_criteria", "流動負債分類標準"),
                description())),
        PROFIT_DISTRIBUTION("PROFIT_DISTRIBUTION", "盈餘分配限制", List.of(
                new NoteFieldDef("legal_reserve_ratio", "法定盈餘公積提列比率", FieldType.RATIO, false),
                amount("restricted_amount", "受限制金額"),
                text("restriction_source", "限制來源"),
                description())),
        OTHER_COMPREHENSIVE_INCOME("OTHER_COMPREHENSIVE_INCOME", "其他綜合損益", List.of(
                text("oci_component", "OCI 組成項目"),
                amount(OCI_AMOUNT_KEY, "本期其他綜合損益金額"),
                amount("tax_effect_amount", "所得稅影響金額"),
                amount("reclassification_amount", "重分類調整金額"),
                description())),
        OTHER("OTHER", "其他必要揭露", List.of(
                text("topic", "主題"),
                amount("related_amount", "相關金額"),
                description()));

        private final String code;
        private final String label;
        private final List<NoteFieldDef> fields;

        NoteType(String code, String label, List<NoteFieldDef> fields) {
            this.code = code;
            this.label = label;
            this.fields = fields;
        }

        public String code() {
            return code;
        }

        public String label() {
            return label;
        }

        /** 本類的結構化欄位定義（依顯示／匯出順序；末欄為必填「說明」）。 */
        public List<NoteFieldDef> fields() {
            return fields;
        }

        /** 依 key 查欄位定義；未知 key 回傳 null。 */
        public NoteFieldDef fieldDef(String key) {
            if (key == null) return null;
            for (NoteFieldDef def : fields) {
                if (def.key().equals(key)) return def;
            }
            return null;
        }

        public static NoteType fromCode(String code) {
            if (code == null) return null;
            for (NoteType t : values()) {
                if (t.code.equalsIgnoreCase(code.trim())) return t;
            }
            return null;
        }
    }

    /** 已驗證正規化的欄位值（非說明欄位；金額 valueMinor 有值、valueText 為 null）。 */
    public record FieldValue(String key, FieldType type, String valueText, Long valueMinor) {
    }

    /**
     * 單一版本附註。{@code content} 為「說明」欄位值（舊自由文字語意不變）；
     * {@code fields} 為全部欄位值（key→正規化文字值，金額為元字串），
     * 含 description=content；舊版（v14 以前）無子表列時僅含 description。
     */
    public record ReportNote(long id, int fiscalYear, String noteType, String title,
                             String content, int version, String createdBy, String updatedAt,
                             Map<String, String> fields) {
        public ReportNote {
            fields = fields == null ? Map.of() : Map.copyOf(fields);
        }

        /** 相容建構子：僅說明欄位（fields 合成為 description=content）。 */
        public ReportNote(long id, int fiscalYear, String noteType, String title,
                          String content, int version, String createdBy, String updatedAt) {
            this(id, fiscalYear, noteType, title, content, version, createdBy, updatedAt,
                    content == null ? Map.of() : Map.of(DESCRIPTION_KEY, content));
        }

        public String typeLabel() {
            NoteType t = NoteType.fromCode(noteType);
            return t == null ? noteType : t.label();
        }

        /** 某欄位值；未填寫時為 null。 */
        public String fieldValue(String key) {
            return fields.get(key);
        }

        /**
         * 非說明欄位的明細文字（依欄位定義順序，「標籤=值」以「；」連接；
         * 無其他欄位值時為空字串）。供匯出「欄位明細」欄使用。
         */
        public String fieldDetailText() {
            NoteType t = NoteType.fromCode(noteType);
            if (t == null) return "";
            List<String> parts = new ArrayList<>();
            for (NoteFieldDef def : t.fields()) {
                if (DESCRIPTION_KEY.equals(def.key())) continue;
                String value = fields.get(def.key());
                if (value != null && !value.isBlank()) {
                    parts.add(def.label() + "=" + value);
                }
            }
            return String.join("；", parts);
        }
    }

    /** 建表（與 schema v9／v15 相同定義；舊庫升級時補建，冪等）。 */
    public static void ensureTable(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "CREATE TABLE IF NOT EXISTS report_notes ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "fiscal_year INTEGER NOT NULL, "
                + "note_type TEXT NOT NULL, "
                + "title TEXT NOT NULL, "
                + "content TEXT NOT NULL, "
                + "version INTEGER NOT NULL DEFAULT 1, "
                + "created_by TEXT, "
                + "updated_at TEXT NOT NULL, "
                + "UNIQUE(fiscal_year, note_type, version))")) {
            ps.executeUpdate();
        }
        ensureFieldsTable(conn);
    }

    /** v15 欄位值子表（與 MIGRATION-v15／schema.sql 相同定義，冪等）。 */
    public static void ensureFieldsTable(Connection conn) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "CREATE TABLE IF NOT EXISTS report_note_fields ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "note_id INTEGER NOT NULL REFERENCES report_notes(id), "
                + "field_key TEXT NOT NULL, "
                + "field_type TEXT NOT NULL CHECK (field_type IN "
                + "('TEXT','LONG_TEXT','AMOUNT','DATE','RATIO','INTEGER')), "
                + "value_text TEXT, "
                + "value_minor INTEGER, "
                + "UNIQUE(note_id, field_key), "
                + "CHECK ((field_type = 'AMOUNT' AND value_minor IS NOT NULL AND value_text IS NULL) "
                + "OR (field_type <> 'AMOUNT' AND value_text IS NOT NULL AND value_minor IS NULL)))")) {
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "CREATE INDEX IF NOT EXISTS idx_report_note_fields_note "
                + "ON report_note_fields(note_id)")) {
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "CREATE TRIGGER IF NOT EXISTS trg_report_note_fields_no_update "
                + "BEFORE UPDATE ON report_note_fields BEGIN "
                + "SELECT RAISE(ABORT, '附註欄位值不可修改，編輯請儲存新版本'); END")) {
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "CREATE TRIGGER IF NOT EXISTS trg_report_note_fields_no_delete "
                + "BEFORE DELETE ON report_note_fields BEGIN "
                + "SELECT RAISE(ABORT, '附註欄位值不可刪除，舊版本須保留備查'); END")) {
            ps.executeUpdate();
        }
    }

    /**
     * 新增一版附註（版本號＝該（年度、類型）現有最大版＋1；首次為 1）。
     * 呼叫端須已完成權限與內容驗證。{@code content} 為說明欄位值；
     * {@code fieldValues} 為非說明欄位的已驗證正規化值（可為空）。
     * 附註列與欄位列於同一交易寫入（呼叫端已在交易內時加入該交易）。
     */
    public ReportNote insertNewVersion(Connection conn, int fiscalYear, String noteType,
                                       String title, String content,
                                       String createdBy, String updatedAt,
                                       List<FieldValue> fieldValues) throws SQLException {
        ensureTable(conn);
        boolean manageTransaction = conn.getAutoCommit();
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            int nextVersion = 1;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT COALESCE(MAX(version), 0) FROM report_notes WHERE fiscal_year = ? AND note_type = ?")) {
                ps.setInt(1, fiscalYear);
                ps.setString(2, noteType);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) nextVersion = rs.getInt(1) + 1;
                }
            }
            long id;
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO report_notes (fiscal_year, note_type, title, content, version, created_by, updated_at)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?)",
                    PreparedStatement.RETURN_GENERATED_KEYS)) {
                ps.setInt(1, fiscalYear);
                ps.setString(2, noteType);
                ps.setString(3, title);
                ps.setString(4, content);
                ps.setInt(5, nextVersion);
                ps.setString(6, createdBy);
                ps.setString(7, updatedAt);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    id = keys.next() ? keys.getLong(1) : 0L;
                }
            }
            Map<String, String> fields = new LinkedHashMap<>();
            if (fieldValues != null) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO report_note_fields (note_id, field_key, field_type, value_text, value_minor)"
                        + " VALUES (?, ?, ?, ?, ?)")) {
                    for (FieldValue fv : fieldValues) {
                        ps.setLong(1, id);
                        ps.setString(2, fv.key());
                        ps.setString(3, fv.type().name());
                        ps.setString(4, fv.valueText());
                        if (fv.valueMinor() == null) {
                            ps.setObject(5, null);
                        } else {
                            ps.setLong(5, fv.valueMinor());
                        }
                        ps.executeUpdate();
                        fields.put(fv.key(), displayValue(fv));
                    }
                }
            }
            fields.put(DESCRIPTION_KEY, content);
            if (manageTransaction) {
                conn.commit();
            }
            return new ReportNote(id, fiscalYear, noteType, title, content, nextVersion,
                    createdBy, updatedAt, fields);
        } catch (SQLException e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw e;
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(true);
            }
        }
    }

    public ReportNote insertNewVersion(Connection conn, int fiscalYear, String noteType,
                                       String title, String content,
                                       String createdBy, String updatedAt) throws SQLException {
        return insertNewVersion(conn, fiscalYear, noteType, title, content, createdBy, updatedAt, List.of());
    }

    public ReportNote insertNewVersion(int fiscalYear, String noteType, String title,
                                       String content, String createdBy, String updatedAt,
                                       List<FieldValue> fieldValues) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return insertNewVersion(conn, fiscalYear, noteType, title, content, createdBy, updatedAt, fieldValues);
        }
    }

    public ReportNote insertNewVersion(int fiscalYear, String noteType, String title,
                                       String content, String createdBy, String updatedAt) throws SQLException {
        return insertNewVersion(fiscalYear, noteType, title, content, createdBy, updatedAt, List.of());
    }

    /** 某（年度、類型）的最新一版；無資料時為空。 */
    public Optional<ReportNote> findLatest(Connection conn, int fiscalYear, String noteType) throws SQLException {
        ensureTable(conn);
        String sql = "SELECT id, fiscal_year, note_type, title, content, version, created_by, updated_at "
                + "FROM report_notes WHERE fiscal_year = ? AND note_type = ? ORDER BY version DESC LIMIT 1";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, fiscalYear);
            ps.setString(2, noteType);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                ReportNote base = mapRow(rs);
                return Optional.of(withFields(conn, List.of(base)).get(0));
            }
        }
    }

    public Optional<ReportNote> findLatest(int fiscalYear, String noteType) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return findLatest(conn, fiscalYear, noteType);
        }
    }

    /** 某年度各類型最新一版（依類型代號排序；無附註時為空集合）。 */
    public List<ReportNote> findLatestAll(Connection conn, int fiscalYear) throws SQLException {
        ensureTable(conn);
        String sql = "SELECT id, fiscal_year, note_type, title, content, version, created_by, updated_at "
                + "FROM report_notes n WHERE fiscal_year = ? "
                + "AND version = (SELECT MAX(version) FROM report_notes "
                + "WHERE fiscal_year = n.fiscal_year AND note_type = n.note_type) "
                + "ORDER BY note_type";
        List<ReportNote> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, fiscalYear);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) list.add(mapRow(rs));
            }
        }
        return withFields(conn, list);
    }

    public List<ReportNote> findLatestAll(int fiscalYear) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return findLatestAll(conn, fiscalYear);
        }
    }

    /** 某（年度、類型）的全部版本（版號由新到舊；舊版保留可查）。 */
    public List<ReportNote> findHistory(Connection conn, int fiscalYear, String noteType) throws SQLException {
        ensureTable(conn);
        String sql = "SELECT id, fiscal_year, note_type, title, content, version, created_by, updated_at "
                + "FROM report_notes WHERE fiscal_year = ? AND note_type = ? ORDER BY version DESC";
        List<ReportNote> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, fiscalYear);
            ps.setString(2, noteType);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) list.add(mapRow(rs));
            }
        }
        return withFields(conn, list);
    }

    public List<ReportNote> findHistory(int fiscalYear, String noteType) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return findHistory(conn, fiscalYear, noteType);
        }
    }

    /** 某（年度、類型、版號）的特定舊版；無資料時為空。 */
    public Optional<ReportNote> findVersion(Connection conn, int fiscalYear, String noteType, int version) throws SQLException {
        ensureTable(conn);
        String sql = "SELECT id, fiscal_year, note_type, title, content, version, created_by, updated_at "
                + "FROM report_notes WHERE fiscal_year = ? AND note_type = ? AND version = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, fiscalYear);
            ps.setString(2, noteType);
            ps.setInt(3, version);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                ReportNote base = mapRow(rs);
                return Optional.of(withFields(conn, List.of(base)).get(0));
            }
        }
    }

    public Optional<ReportNote> findVersion(int fiscalYear, String noteType, int version) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return findVersion(conn, fiscalYear, noteType, version);
        }
    }

    /**
     * 為附註列載入欄位值（批次查詢子表）：fields＝子表值＋description=content。
     * 舊版無子表列時 fields 僅含 description（舊自由文字對應說明欄位）。
     */
    private List<ReportNote> withFields(Connection conn, List<ReportNote> notes) throws SQLException {
        if (notes.isEmpty()) return notes;
        Map<Long, Map<String, String>> byNoteId = new LinkedHashMap<>();
        String placeholders = String.join(",", notes.stream().map(n -> "?").toList());
        String sql = "SELECT note_id, field_key, field_type, value_text, value_minor "
                + "FROM report_note_fields WHERE note_id IN (" + placeholders + ") ORDER BY id";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < notes.size(); i++) {
                ps.setLong(i + 1, notes.get(i).id());
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long noteId = rs.getLong("note_id");
                    String key = rs.getString("field_key");
                    String value;
                    if ("AMOUNT".equals(rs.getString("field_type"))) {
                        value = MoneyUtil.toMajor(rs.getLong("value_minor")).toPlainString();
                    } else {
                        value = rs.getString("value_text");
                    }
                    byNoteId.computeIfAbsent(noteId, k -> new LinkedHashMap<>()).put(key, value);
                }
            }
        }
        List<ReportNote> result = new ArrayList<>();
        for (ReportNote note : notes) {
            Map<String, String> fields = new LinkedHashMap<>(byNoteId.getOrDefault(note.id(), Map.of()));
            fields.put(DESCRIPTION_KEY, note.content());
            result.add(new ReportNote(note.id(), note.fiscalYear(), note.noteType(), note.title(),
                    note.content(), note.version(), note.createdBy(), note.updatedAt(), fields));
        }
        return result;
    }

    private static String displayValue(FieldValue fv) {
        if (fv.type() == FieldType.AMOUNT) {
            return MoneyUtil.toMajor(fv.valueMinor()).toPlainString();
        }
        return fv.valueText();
    }

    private static ReportNote mapRow(ResultSet rs) throws SQLException {
        return new ReportNote(
                rs.getLong("id"),
                rs.getInt("fiscal_year"),
                rs.getString("note_type"),
                rs.getString("title"),
                rs.getString("content"),
                rs.getInt("version"),
                rs.getString("created_by"),
                rs.getString("updated_at"));
    }
}
