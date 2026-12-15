package com.ledger.dao;

import com.ledger.config.DbManager;
import com.ledger.exception.BusinessException;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 版本化稅率資料存取（tax_rate_versions，schema v9）。
 *
 * <p>查詢語意：依 {@code tax_type} 與交易日期取「最近生效且生效日 ≤ 交易日」
 * 的版本（ORDER BY effective_date DESC LIMIT 1）。舊版本紀錄只新增、
 * 不刪除、不覆寫；本 DAO 不提供任何 UPDATE／DELETE 方法。</p>
 *
 * <p>稅率代碼：{@code VAT} 營業稅、{@code CIT} 營利事業所得稅、
 * {@code DIV_NONRES} 非居住者股利扣繳、{@code WH_<所得類別>_RES／
 * _NONRES} 各類所得扣繳（L4，schema v15 區段 2 種子，值沿用改版前
 * 程式寫死值）。種子版本見 schema.sql／MIGRATION-v9-acceptance.sql／
 * MIGRATION-v15-batch-l.sql 區段 2。</p>
 */
public class TaxRateVersionDao {

    /** 一筆稅率版本紀錄。rate 為小數稅率（如 0.05 表示 5%）。 */
    public record TaxRateVersion(long id, String taxType, BigDecimal rate,
                                 LocalDate effectiveDate, Integer fiscalYear, String note) {
    }

    /**
     * 依稅別與交易日期取適用版本：最近生效且生效日 ≤ 交易日的版本。
     * 無適用版本時回傳空（呼叫端以預設／fallback 稅率處理，不得自行猜稅率）。
     */
    public Optional<TaxRateVersion> findApplicable(Connection conn, String taxType, LocalDate date) {
        if (taxType == null || taxType.isBlank()) {
            throw new BusinessException("稅率類別不可為空");
        }
        if (date == null) {
            throw new BusinessException("交易日期不可為空");
        }
        String sql = "SELECT id, tax_type, rate, effective_date, fiscal_year, note "
                + "FROM tax_rate_versions WHERE tax_type = ? AND effective_date <= ? "
                + "ORDER BY effective_date DESC, id DESC LIMIT 1";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, taxType.trim());
            ps.setString(2, date.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new BusinessException("查詢適用稅率版本失敗（" + taxType + "）: " + e.getMessage(), e);
        }
    }

    /** 同上，自行取用資料庫連線。 */
    public Optional<TaxRateVersion> findApplicable(String taxType, LocalDate date) {
        try (Connection conn = DbManager.get()) {
            return findApplicable(conn, taxType, date);
        } catch (SQLException e) {
            throw new BusinessException("查詢適用稅率版本失敗（" + taxType + "）: " + e.getMessage(), e);
        }
    }

    /** 列出某稅別全部版本（生效日升冪，含已生效與未來生效者；舊版保留）。 */
    public List<TaxRateVersion> findByType(String taxType) {
        String sql = "SELECT id, tax_type, rate, effective_date, fiscal_year, note "
                + "FROM tax_rate_versions WHERE tax_type = ? ORDER BY effective_date ASC, id ASC";
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, taxType);
            try (ResultSet rs = ps.executeQuery()) {
                List<TaxRateVersion> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(mapRow(rs));
                }
                return List.copyOf(out);
            }
        } catch (SQLException e) {
            throw new BusinessException("查詢稅率版本清單失敗（" + taxType + "）: " + e.getMessage(), e);
        }
    }

    /** 列出全部稅率版本（稅別、生效日升冪）。 */
    public List<TaxRateVersion> findAll() {
        String sql = "SELECT id, tax_type, rate, effective_date, fiscal_year, note "
                + "FROM tax_rate_versions ORDER BY tax_type ASC, effective_date ASC, id ASC";
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            List<TaxRateVersion> out = new ArrayList<>();
            while (rs.next()) {
                out.add(mapRow(rs));
            }
            return List.copyOf(out);
        } catch (SQLException e) {
            throw new BusinessException("查詢稅率版本清單失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 新增一筆稅率版本（只新增）。生效日＋稅率與既有紀錄完全相同者視為
     * 重複登記而拒絕，避免同一版本被登記兩次；舊版本絕不覆寫或刪除。
     */
    public TaxRateVersion insert(String taxType, BigDecimal rate, LocalDate effectiveDate,
                                 Integer fiscalYear, String note) {
        try (Connection conn = DbManager.get()) {
            return insert(conn, taxType, rate, effectiveDate, fiscalYear, note);
        } catch (SQLException e) {
            throw new BusinessException("新增稅率版本失敗（" + taxType + "）: " + e.getMessage(), e);
        }
    }

    /**
     * 同上，共用呼叫端交易連線（L4：登記與審計紀錄同一交易由
     * TaxRateVersionService 包覆，本方法不自行 commit／rollback）。
     */
    public TaxRateVersion insert(Connection conn, String taxType, BigDecimal rate, LocalDate effectiveDate,
                                 Integer fiscalYear, String note) {
        if (taxType == null || taxType.isBlank()) {
            throw new BusinessException("稅率類別不可為空");
        }
        if (rate == null || rate.compareTo(BigDecimal.ZERO) <= 0 || rate.compareTo(BigDecimal.ONE) >= 0) {
            throw new BusinessException("稅率必須介於 0 與 1 之間");
        }
        if (effectiveDate == null) {
            throw new BusinessException("稅率生效日不可為空");
        }
        String check = "SELECT COUNT(*) FROM tax_rate_versions "
                + "WHERE tax_type = ? AND rate = ? AND effective_date = ?";
        String sql = "INSERT INTO tax_rate_versions (tax_type, rate, effective_date, fiscal_year, note) "
                + "VALUES (?, ?, ?, ?, ?)";
        try (PreparedStatement psCheck = conn.prepareStatement(check)) {
            psCheck.setString(1, taxType.trim());
            psCheck.setDouble(2, rate.doubleValue());
            psCheck.setString(3, effectiveDate.toString());
            try (ResultSet rs = psCheck.executeQuery()) {
                if (rs.next() && rs.getInt(1) > 0) {
                    throw new BusinessException("稅率版本已存在（" + taxType + " " + rate
                            + " 自 " + effectiveDate + " 生效），不得重複登記");
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(sql, PreparedStatement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, taxType.trim());
                ps.setDouble(2, rate.doubleValue());
                ps.setString(3, effectiveDate.toString());
                if (fiscalYear == null) {
                    ps.setNull(4, java.sql.Types.INTEGER);
                } else {
                    ps.setInt(4, fiscalYear);
                }
                ps.setString(5, note);
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    long id = keys.next() ? keys.getLong(1) : -1L;
                    return new TaxRateVersion(id, taxType.trim(), rate, effectiveDate, fiscalYear, note);
                }
            }
        } catch (SQLException e) {
            throw new BusinessException("新增稅率版本失敗（" + taxType + "）: " + e.getMessage(), e);
        }
    }

    private static TaxRateVersion mapRow(ResultSet rs) throws SQLException {
        int fiscalYear = rs.getInt("fiscal_year");
        boolean fiscalYearNull = rs.wasNull();
        return new TaxRateVersion(
                rs.getLong("id"),
                rs.getString("tax_type"),
                BigDecimal.valueOf(rs.getDouble("rate")),
                LocalDate.parse(rs.getString("effective_date")),
                fiscalYearNull ? null : fiscalYear,
                rs.getString("note"));
    }
}
