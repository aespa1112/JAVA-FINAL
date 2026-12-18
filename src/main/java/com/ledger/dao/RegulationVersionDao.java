package com.ledger.dao;

import com.ledger.config.DbManager;
import com.ledger.exception.BusinessException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * 法規版本登記資料存取（regulation_versions，schema v9）。
 *
 * <p>本表為「只新增、不覆寫、不刪除」的登記簿：同一法規的新版本以新列
 * 登記，舊版保留為歷史。UNIQUE(regulation_name, version) 由資料庫保證
 * 同一法規同一版本只登記一次。本 DAO 不提供任何 UPDATE／DELETE 方法。</p>
 *
 * <p>現行已查證規則登記為 v1（四部法規：商業會計法、商業會計處理準則、
 * 營業稅法、電子會計資料處理辦法）；商業會計處理準則另有 R 批
 * （schema v16）依官方本文登記之 v2——2026-07-03 修正（經濟部經商字第
 * 11568001020號令，修正第 15、25、26、33～35、45 條，2028-01-01 施行，
 * 得自願自 2026 會計年度提前適用；全國法規資料庫 pcode=J0080010）。
 * 法規版本標籤不驅動程式邏輯：{@link #findCurrent} 取生效日最晚者，
 * v2 登記後即為現行標籤（2028 施行前亦同），程式行為不因標籤自動
 * 切換。絕對不要憑空編造條文。</p>
 *
 * <p>P4 結構化過渡欄位（不升 schema）：新登記的異動類型、適用年度、
 * 官方來源（公告文號）以附註式前綴編碼存於 {@code transition_note}
 * 首行（{@code [[transition:v1;change_type=…;applicable_year=…;
 * source_ref=<Base64URL>]]}），其後為自由文字過渡說明；適用年度
 * 同步寫入既有 {@code applicable_year} 欄位。舊紀錄無前綴，解析為
 * 非結構化、原文完整保留可讀。異動類型列舉為<b>本系統設計</b>，
 * 非法規本身之列舉。</p>
 */
public class RegulationVersionDao {

    /**
     * 法規異動類型（P4）：本系統登記分類設計，<b>非法規本身之列舉</b>，
     * 僅供登記簿結構化查詢與揭露，不主張法規效力分類。
     */
    public enum RegulationChangeType {
        INITIAL_REGISTRATION("首次登記"),
        AMENDMENT("條文修正"),
        REPEAL("廢止"),
        INTERPRETATION("解釋／函釋"),
        CORRECTION("勘誤"),
        OTHER("其他");

        private final String label;

        RegulationChangeType(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }

        /** 依顯示標籤查列舉（UI 下拉選項）；未知或空白回傳 null。 */
        public static RegulationChangeType fromLabel(String label) {
            if (label == null || label.isBlank()) {
                return null;
            }
            for (RegulationChangeType type : values()) {
                if (type.label.equals(label.trim())) {
                    return type;
                }
            }
            return null;
        }
    }

    /** 一筆法規版本登記。transitionNote 為儲存原文（含 P4 結構化前綴）。 */
    public record RegulationVersion(long id, String regulationName, String version,
                                    LocalDate effectiveDate, Integer applicableYear,
                                    String policyVersion, String transitionNote) {

        /** 是否為 P4 結構化登記（transition_note 含可解析的結構化前綴）。 */
        public boolean structuredTransition() {
            return parseTransition(transitionNote) != null;
        }

        /** 異動類型（結構化登記者）；舊紀錄或解析失敗回傳 null。 */
        public RegulationChangeType changeType() {
            ParsedTransition parsed = parseTransition(transitionNote);
            return parsed == null ? null : parsed.changeType();
        }

        /** 官方來源／公告文號（結構化登記者）；舊紀錄回傳 null。 */
        public String sourceReference() {
            ParsedTransition parsed = parseTransition(transitionNote);
            return parsed == null ? null : parsed.sourceReference();
        }

        /**
         * 自由文字過渡說明：結構化登記者為前綴之後的原文；舊紀錄
         * 為 transition_note 全文（原文保留可讀，不改寫）。
         */
        public String transitionNoteText() {
            ParsedTransition parsed = parseTransition(transitionNote);
            return parsed == null ? transitionNote : parsed.noteText();
        }
    }

    private record ParsedTransition(RegulationChangeType changeType, Integer applicableYear,
                                    String sourceReference, String noteText) {}

    private static final String TRANSITION_PREFIX = "[[transition:v1;";

    /**
     * 編碼 P4 結構化過渡欄位＋自由文字說明為 transition_note 儲存值。
     * 官方來源以 Base64URL 編碼，避免分隔字元污染前綴格式。
     */
    public static String encodeTransitionNote(RegulationChangeType changeType,
                                              Integer applicableYear, String sourceReference,
                                              String noteText) {
        String source = Base64.getUrlEncoder().withoutPadding().encodeToString(
                sourceReference.trim().getBytes(StandardCharsets.UTF_8));
        return TRANSITION_PREFIX + "change_type=" + changeType.name()
                + ";applicable_year=" + applicableYear
                + ";source_ref=" + source + "]]\n" + noteText.trim();
    }

    /** 解析結構化前綴；無前綴或格式不符回傳 null（視為舊紀錄原文）。 */
    private static ParsedTransition parseTransition(String transitionNote) {
        if (transitionNote == null || !transitionNote.startsWith(TRANSITION_PREFIX)) {
            return null;
        }
        int end = transitionNote.indexOf("]]\n");
        if (end < 0) {
            return null;
        }
        String header = transitionNote.substring(TRANSITION_PREFIX.length(), end);
        RegulationChangeType changeType = null;
        Integer applicableYear = null;
        String sourceReference = null;
        try {
            for (String field : header.split(";")) {
                int eq = field.indexOf('=');
                if (eq <= 0) {
                    return null;
                }
                String key = field.substring(0, eq);
                String value = field.substring(eq + 1);
                switch (key) {
                    case "change_type" -> changeType = RegulationChangeType.valueOf(value);
                    case "applicable_year" -> applicableYear = Integer.valueOf(value);
                    case "source_ref" -> sourceReference = new String(
                            Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
                    default -> {
                        return null;
                    }
                }
            }
        } catch (RuntimeException e) {
            return null;
        }
        if (changeType == null || applicableYear == null
                || sourceReference == null || sourceReference.isBlank()) {
            return null;
        }
        return new ParsedTransition(changeType, applicableYear, sourceReference,
                transitionNote.substring(end + 3));
    }

    /** 依法規名稱取現行版本：生效日最晚者（同日則取最新登記，id 最大者）。 */
    public Optional<RegulationVersion> findCurrent(Connection conn, String regulationName) {
        if (regulationName == null || regulationName.isBlank()) {
            throw new BusinessException("法規名稱不可為空");
        }
        String sql = "SELECT id, regulation_name, version, effective_date, applicable_year, "
                + "policy_version, transition_note FROM regulation_versions "
                + "WHERE regulation_name = ? ORDER BY effective_date DESC, id DESC LIMIT 1";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, regulationName.trim());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new BusinessException("查詢法規現行版本失敗（" + regulationName + "）: " + e.getMessage(), e);
        }
    }

    /** 同上，自行取用資料庫連線。 */
    public Optional<RegulationVersion> findCurrent(String regulationName) {
        try (Connection conn = DbManager.get()) {
            return findCurrent(conn, regulationName);
        } catch (SQLException e) {
            throw new BusinessException("查詢法規現行版本失敗（" + regulationName + "）: " + e.getMessage(), e);
        }
    }

    /** 列出某法規全部歷史版本（生效日降冪，最新在前；舊版保留）。 */
    public List<RegulationVersion> findHistory(String regulationName) {
        if (regulationName == null || regulationName.isBlank()) {
            throw new BusinessException("法規名稱不可為空");
        }
        String sql = "SELECT id, regulation_name, version, effective_date, applicable_year, "
                + "policy_version, transition_note FROM regulation_versions "
                + "WHERE regulation_name = ? ORDER BY effective_date DESC, id DESC";
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, regulationName.trim());
            try (ResultSet rs = ps.executeQuery()) {
                List<RegulationVersion> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(mapRow(rs));
                }
                return List.copyOf(out);
            }
        } catch (SQLException e) {
            throw new BusinessException("查詢法規歷史版本失敗（" + regulationName + "）: " + e.getMessage(), e);
        }
    }

    /** 列出全部法規的現行版本（每法規一列，生效日降冪）。 */
    public List<RegulationVersion> findAllCurrent() {
        String sql = "SELECT id, regulation_name, version, effective_date, applicable_year, "
                + "policy_version, transition_note FROM regulation_versions r "
                + "WHERE r.id = (SELECT MAX(r2.id) FROM regulation_versions r2 "
                + "WHERE r2.regulation_name = r.regulation_name "
                + "AND r2.effective_date = (SELECT MAX(r3.effective_date) FROM regulation_versions r3 "
                + "WHERE r3.regulation_name = r.regulation_name)) "
                + "ORDER BY regulation_name ASC";
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            List<RegulationVersion> out = new ArrayList<>();
            while (rs.next()) {
                out.add(mapRow(rs));
            }
            return List.copyOf(out);
        } catch (SQLException e) {
            throw new BusinessException("查詢法規現行版本清單失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 登記新版本（只新增）。同一法規同一版本重複登記時由 UNIQUE 約束拒絕；
     * 舊版不受影響（仍保留為歷史）。
     */
    public RegulationVersion insert(String regulationName, String version, LocalDate effectiveDate,
                                    Integer applicableYear, String policyVersion, String transitionNote) {
        if (regulationName == null || regulationName.isBlank()) {
            throw new BusinessException("法規名稱不可為空");
        }
        if (version == null || version.isBlank()) {
            throw new BusinessException("法規版本不可為空");
        }
        if (effectiveDate == null) {
            throw new BusinessException("法規生效日不可為空");
        }
        String sql = "INSERT INTO regulation_versions "
                + "(regulation_name, version, effective_date, applicable_year, policy_version, transition_note) "
                + "VALUES (?, ?, ?, ?, ?, ?)";
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(sql, PreparedStatement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, regulationName.trim());
            ps.setString(2, version.trim());
            ps.setString(3, effectiveDate.toString());
            if (applicableYear == null) {
                ps.setNull(4, java.sql.Types.INTEGER);
            } else {
                ps.setInt(4, applicableYear);
            }
            ps.setString(5, policyVersion);
            ps.setString(6, transitionNote);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                long id = keys.next() ? keys.getLong(1) : -1L;
                return new RegulationVersion(id, regulationName.trim(), version.trim(),
                        effectiveDate, applicableYear, policyVersion, transitionNote);
            }
        } catch (SQLException e) {
            throw new BusinessException("登記法規新版本失敗（" + regulationName + " " + version + "）: "
                    + e.getMessage(), e);
        }
    }

    private static RegulationVersion mapRow(ResultSet rs) throws SQLException {
        int applicableYear = rs.getInt("applicable_year");
        boolean applicableYearNull = rs.wasNull();
        return new RegulationVersion(
                rs.getLong("id"),
                rs.getString("regulation_name"),
                rs.getString("version"),
                LocalDate.parse(rs.getString("effective_date")),
                applicableYearNull ? null : applicableYear,
                rs.getString("policy_version"),
                rs.getString("transition_note"));
    }
}
