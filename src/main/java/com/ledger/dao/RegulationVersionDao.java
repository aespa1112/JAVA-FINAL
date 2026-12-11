package com.ledger.dao;

import com.ledger.config.DbManager;
import com.ledger.exception.BusinessException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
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
 * 營業稅法、電子會計資料處理辦法）。2026-07-03 商業會計處理準則修正的
 * 具體內容待取得官方公告本文後再登記，絕對不要憑空編造條文。</p>
 */
public class RegulationVersionDao {

    /** 一筆法規版本登記。 */
    public record RegulationVersion(long id, String regulationName, String version,
                                    LocalDate effectiveDate, Integer applicableYear,
                                    String policyVersion, String transitionNote) {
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
