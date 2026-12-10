package com.ledger.service.yearend;

import com.ledger.exception.BusinessException;
import com.ledger.policy.ClosingPolicy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 年結前置驗證與一致性檢查：十二個月關帳、12 月狀態、年度內草稿／
 * 未完成沖銷檢查，以及結帳紀錄與傳票／期間狀態的一致性檢查與修復。
 *
 * <p>所有方法皆接收一個已開啟的 {@link Connection}，只執行 SQL，不管理交易
 *（不呼叫 {@code setAutoCommit / commit / rollback}）；交易邊界由門面
 * {@code YearEndClosingService} 擁有。月數與狀態規則值由
 * {@link ClosingPolicy} 承載，本類別僅委派取用。</p>
 */
public class YearEndValidation {

    public void assertTwelveMonthsClosed(Connection conn, int year) throws SQLException {
        ClosingPolicy policy = ClosingPolicy.DEFAULT;
        for (int m = 1; m <= policy.requiredMonths(); m++) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT status FROM fiscal_periods WHERE year=? AND month=?")) {
                ps.setInt(1, year);
                ps.setInt(2, m);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new BusinessException(String.format(
                                "年度結帳前須具備完整十二個月期間：%d年%02d月不存在", year, m));
                    }
                    String st = rs.getString("status");
                    if (policy.monthRequiresPriorClose(m) && !policy.closedStatus().equals(st)) {
                        throw new BusinessException(String.format(
                                "年度結帳前須先完成各月份關帳：%d年%02d月尚未結帳鎖定", year, m));
                    }
                }
            }
        }
    }

    public boolean isMonth12Closed(Connection conn, int year) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT status FROM fiscal_periods WHERE year=? AND month=12")) {
            ps.setInt(1, year);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && ClosingPolicy.DEFAULT.closedStatus().equals(rs.getString("status"));
            }
        }
    }

    public void setMonth12Status(Connection conn, int year, String status) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE fiscal_periods SET status=? WHERE year=? AND month=12")) {
            ps.setString(1, status);
            ps.setInt(2, year);
            ps.executeUpdate();
        }
    }

    public void assertNoDrafts(Connection conn, String start, String end) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM vouchers WHERE status='" + ClosingPolicy.DEFAULT.draftStatus()
                        + "' AND voucher_date >= ? AND voucher_date <= ?")) {
            ps.setString(1, start);
            ps.setString(2, end);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getInt(1) > 0) {
                    throw new BusinessException("該年度尚有未過帳草稿傳票，請先處理後再結帳");
                }
            }
        }
    }

    public void assertNoIncompleteReversals(Connection conn, String start, String end) throws SQLException {
        ClosingPolicy policy = ClosingPolicy.DEFAULT;
        String sql =
            "SELECT COUNT(*) FROM vouchers origin " +
            "WHERE origin.status='" + policy.postedStatus() + "' AND origin.voucher_date >= ? AND origin.voucher_date <= ? " +
            "AND EXISTS (SELECT 1 FROM vouchers r WHERE r.reversed_id = origin.id AND r.status='" + policy.draftStatus() + "')";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, start);
            ps.setString(2, end);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getInt(1) > 0) {
                    throw new BusinessException("該年度尚有未完成之沖銷更正分錄，請先過帳或刪除後再結帳");
                }
            }
        }
    }

    /**
     * 一致性檢查：結帳主傳票／反結沖銷傳票狀態、孤立年結傳票、
     * POSTED 年度期間是否全數鎖定。資料庫異常時回傳一筆 issue，不拋出。
     */
    public List<String> checkConsistency(Connection conn) {
        List<String> issues = new ArrayList<>();
        try {
            // 1. 檢查結帳主傳票狀態與 year_end_closings 一致性（涵蓋歷史所有版本）
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT y.fiscal_year, y.closing_sequence, y.status, y.voucher_id, v.status AS v_status " +
                         "FROM year_end_closings y " +
                         "LEFT JOIN vouchers v ON v.id = y.voucher_id " +
                         "WHERE y.voucher_id IS NOT NULL")) {
                while (rs.next()) {
                    int yr = rs.getInt("fiscal_year");
                    int seq = rs.getInt("closing_sequence");
                    String yStatus = rs.getString("status");
                    long vId = rs.getLong("voucher_id");
                    String vStatus = rs.getString("v_status");
                    if (vStatus == null) {
                        issues.add(String.format("年度 %d (序號 %d, 狀態 %s) 關聯之結帳傳票 ID %d 不存在", yr, seq, yStatus, vId));
                    } else if (("POSTED".equals(yStatus) || "REVERSED".equals(yStatus) || "REOPENED".equals(yStatus)) && !"POSTED".equals(vStatus)) {
                        issues.add(String.format("年度 %d (序號 %d) 結帳狀態為 %s，但傳票 ID %d 狀態為 %s", yr, seq, yStatus, vId, vStatus));
                    } else if ("DRAFT".equals(yStatus) && !"DRAFT".equals(vStatus)) {
                        issues.add(String.format("年度 %d (序號 %d) 結帳狀態為 DRAFT，但傳票 ID %d 狀態為 %s", yr, seq, vId, vStatus));
                    }
                }
            }

            // 2. 檢查反結沖銷傳票一致性
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT y.fiscal_year, y.closing_sequence, y.status, y.reverse_voucher_id, v.status AS rv_status " +
                         "FROM year_end_closings y " +
                         "LEFT JOIN vouchers v ON v.id = y.reverse_voucher_id " +
                         "WHERE y.reverse_voucher_id IS NOT NULL")) {
                while (rs.next()) {
                    int yr = rs.getInt("fiscal_year");
                    int seq = rs.getInt("closing_sequence");
                    String yStatus = rs.getString("status");
                    long rvId = rs.getLong("reverse_voucher_id");
                    String rvStatus = rs.getString("rv_status");
                    if (rvStatus == null) {
                        issues.add(String.format("年度 %d (序號 %d) 反結沖銷傳票 ID %d 不存在", yr, seq, rvId));
                    } else if (("REVERSED".equals(yStatus) || "REOPENED".equals(yStatus)) && !"POSTED".equals(rvStatus)) {
                        issues.add(String.format("年度 %d (序號 %d) 已標記 %s，但反結傳票 ID %d 狀態非 POSTED（當前: %s）", yr, seq, yStatus, rvId, rvStatus));
                    } else if ("REOPEN_DRAFT".equals(yStatus) && !"DRAFT".equals(rvStatus) && !"POSTED".equals(rvStatus)) {
                        issues.add(String.format("年度 %d (序號 %d) 狀態為 REOPEN_DRAFT，但反結傳票 ID %d 狀態異常: %s", yr, seq, rvId, rvStatus));
                    }
                }
            }

            // 3. 檢查孤立年結傳票（有憑證卻無任何 year_end_closings 紀錄關聯）
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT v.id, v.voucher_no, v.closing_year FROM vouchers v " +
                         "WHERE v.voucher_type IN ('YEAR_END_CLOSE','YEAR_END_REVERSE') " +
                         "AND NOT EXISTS (SELECT 1 FROM year_end_closings y WHERE y.voucher_id = v.id OR y.reverse_voucher_id = v.id)")) {
                while (rs.next()) {
                    issues.add(String.format("孤立年結傳票 ID %d (%s, 年度 %d) 缺少 year_end_closings 紀錄",
                            rs.getLong("id"), rs.getString("voucher_no"), rs.getInt("closing_year")));
                }
            }

            // 4. 檢查當前有效 POSTED 年度之期間狀態：12 個月必須全為 CLOSED
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT y.fiscal_year, COUNT(p.month) AS unclosed_count " +
                         "FROM year_end_closings y " +
                         "JOIN fiscal_periods p ON p.year = y.fiscal_year AND p.status <> 'CLOSED' " +
                         "WHERE y.status = 'POSTED' " +
                         "  AND y.closing_sequence = (SELECT MAX(y2.closing_sequence) FROM year_end_closings y2 WHERE y2.fiscal_year = y.fiscal_year) " +
                         "GROUP BY y.fiscal_year")) {
                while (rs.next()) {
                    issues.add(String.format("年度 %d 已結帳（POSTED），但仍有 %d 個月份期間未鎖定（非 CLOSED）",
                            rs.getInt("fiscal_year"), rs.getInt("unclosed_count")));
                }
            }
        } catch (SQLException e) {
            issues.add("檢查一致性資料庫異常: " + e.getMessage());
        }
        return issues;
    }

    /** 修正 POSTED 年度未鎖定的月份；回傳修復筆數。資料庫異常時記 WARN，不拋出。 */
    public int repairConsistency(Connection conn) {
        int repaired = 0;
        try {
            // 修正 POSTED 年度若有未鎖定的月份
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT DISTINCT y.fiscal_year FROM year_end_closings y WHERE y.status='POSTED' "
                         + "AND y.closing_sequence = (SELECT MAX(y2.closing_sequence) FROM year_end_closings y2 WHERE y2.fiscal_year = y.fiscal_year)")) {
                List<Integer> years = new ArrayList<>();
                while (rs.next()) years.add(rs.getInt(1));
                for (int y : years) {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE fiscal_periods SET status='CLOSED' WHERE year=? AND status<>'CLOSED'")) {
                        ps.setInt(1, y);
                        repaired += ps.executeUpdate();
                    }
                }
            }
        } catch (SQLException e) {
            System.err.println("WARN: 一致性修復異常: " + e.getMessage());
        }
        return repaired;
    }
}
