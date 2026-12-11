package com.ledger.dao;

import com.ledger.config.DbManager;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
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
 */
public class ReportNoteDao {

    /** 附註類型（值與 schema v9 的 note_type 一致）。 */
    public enum NoteType {
        GENERAL("GENERAL", "財務報表附註"),
        ACCOUNTING_POLICY("ACCOUNTING_POLICY", "重大會計政策"),
        CONTINGENT_LIABILITY("CONTINGENT_LIABILITY", "重大或有負債"),
        SUBSEQUENT_EVENT("SUBSEQUENT_EVENT", "重大期後事項"),
        CLASSIFICATION_STANDARD("CLASSIFICATION_STANDARD", "流動與非流動分類標準"),
        PROFIT_DISTRIBUTION("PROFIT_DISTRIBUTION", "盈餘分配限制"),
        OTHER("OTHER", "其他必要揭露");

        private final String code;
        private final String label;

        NoteType(String code, String label) {
            this.code = code;
            this.label = label;
        }

        public String code() {
            return code;
        }

        public String label() {
            return label;
        }

        public static NoteType fromCode(String code) {
            if (code == null) return null;
            for (NoteType t : values()) {
                if (t.code.equalsIgnoreCase(code.trim())) return t;
            }
            return null;
        }
    }

    /** 單一版本附註。 */
    public record ReportNote(long id, int fiscalYear, String noteType, String title,
                             String content, int version, String createdBy, String updatedAt) {
        public String typeLabel() {
            NoteType t = NoteType.fromCode(noteType);
            return t == null ? noteType : t.label();
        }
    }

    /** 建表（與 schema v9／MIGRATION-v9 相同定義；舊庫升級時補建，冪等）。 */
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
    }

    /**
     * 新增一版附註（版本號＝該（年度、類型）現有最大版＋1；首次為 1）。
     * 呼叫端須已完成權限與內容驗證。
     */
    public ReportNote insertNewVersion(Connection conn, int fiscalYear, String noteType,
                                       String title, String content,
                                       String createdBy, String updatedAt) throws SQLException {
        ensureTable(conn);
        int nextVersion = 1;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COALESCE(MAX(version), 0) FROM report_notes WHERE fiscal_year = ? AND note_type = ?")) {
            ps.setInt(1, fiscalYear);
            ps.setString(2, noteType);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) nextVersion = rs.getInt(1) + 1;
            }
        }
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
                long id = keys.next() ? keys.getLong(1) : 0L;
                return new ReportNote(id, fiscalYear, noteType, title, content, nextVersion, createdBy, updatedAt);
            }
        }
    }

    public ReportNote insertNewVersion(int fiscalYear, String noteType, String title,
                                       String content, String createdBy, String updatedAt) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return insertNewVersion(conn, fiscalYear, noteType, title, content, createdBy, updatedAt);
        }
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
                return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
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
        return list;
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
        return list;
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
                return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
            }
        }
    }

    public Optional<ReportNote> findVersion(int fiscalYear, String noteType, int version) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return findVersion(conn, fiscalYear, noteType, version);
        }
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
