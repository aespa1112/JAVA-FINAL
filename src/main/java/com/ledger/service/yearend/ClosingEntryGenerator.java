package com.ledger.service.yearend;

import com.ledger.exception.BusinessException;
import com.ledger.model.VoucherEntry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * 結帳分錄產生器：彙總年度收支餘額、檢核異常餘額、產生結轉分錄
 *（收入／費用 → 3302 本期損益 → 3301 累積盈虧），並標記年結／反結傳票。
 *
 * <p>分錄產生邏輯與原實作逐字相同：只結轉已過帳 NORMAL 傳票的收支餘額，
 * 金額與科目（3301/3302）不變。所有方法皆接收 {@link Connection}，
 * 不管理交易。
 */
public class ClosingEntryGenerator {

    public static final String VOUCHER_TYPE_YEAR_END = "YEAR_END_CLOSE";
    public static final String VOUCHER_TYPE_YEAR_END_REVERSE = "YEAR_END_REVERSE";

    /** 科目餘額（net：收入為貸方淨額，費用為借方淨額）。 */
    public record AcctBal(long accountId, String code, String name, long net) {}

    public List<AcctBal> balancesByType(Connection conn, String start, String end, String type) throws SQLException {
        String sql =
            "SELECT a.id, a.code, a.name, COALESCE(agg.dr,0) AS dr, COALESCE(agg.cr,0) AS cr " +
            "FROM accounts a " +
            "LEFT JOIN ( " +
            "  SELECT e.account_id, SUM(e.debit_minor) AS dr, SUM(e.credit_minor) AS cr " +
            "  FROM voucher_entries e " +
            "  INNER JOIN vouchers v ON v.id = e.voucher_id " +
            "  WHERE v.status = 'POSTED' " +
            "    AND v.voucher_date >= ? AND v.voucher_date <= ? " +
            "    AND (v.voucher_type IS NULL OR v.voucher_type = 'NORMAL' OR v.voucher_type = '') " +
            "  GROUP BY e.account_id " +
            ") agg ON agg.account_id = a.id " +
            "WHERE a.type = ?";
        List<AcctBal> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, start);
            ps.setString(2, end);
            ps.setString(3, type);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long d = rs.getLong("dr"), c = rs.getLong("cr");
                    long net = "REVENUE".equals(type) ? (c - d) : (d - c);
                    list.add(new AcctBal(rs.getLong("id"), rs.getString("code"), rs.getString("name"), net));
                }
            }
        }
        return list;
    }

    public long findAccountId(Connection conn, String code) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM accounts WHERE code=?")) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /** 收入出現借方餘額、費用出現貸方餘額時中斷結帳，交人工查核。 */
    public void validateNoAbnormalSkipped(List<AcctBal> revenues, List<AcctBal> expenses) {
        List<String> problems = new ArrayList<>();
        for (AcctBal b : revenues) {
            if (b.net < 0) {
                problems.add(String.format("收入科目 %s (%s) 出現借方餘額 %d 分，請人工查核（退款？更正？）",
                        b.code, b.name, b.net));
            }
        }
        for (AcctBal b : expenses) {
            if (b.net < 0) {
                problems.add(String.format("費用科目 %s (%s) 出現貸方餘額 %d 分，請人工查核（折讓？沖回？）",
                        b.code, b.name, b.net));
            }
        }
        if (!problems.isEmpty()) {
            throw new BusinessException("年度結帳中斷，發現異常借貸餘額：\n" + String.join("\n", problems));
        }
    }

    /**
     * 產生結帳分錄：各收入科目結轉 3302、各費用科目由 3302 結轉、
     * 本期損益淨額再結轉 3301。金額與科目與原實作完全相同。
     */
    public List<VoucherEntry> buildClosingEntries(List<AcctBal> revenues, List<AcctBal> expenses,
                                                   long id3302, long id3301) {
        List<VoucherEntry> entries = new ArrayList<>();
        int line = 1;
        long totalRev = 0, totalExp = 0;
        for (AcctBal b : revenues) {
            if (b.net == 0) continue;
            entries.add(new VoucherEntry(line++, b.accountId, "結轉收入 " + b.code, b.net, 0));
            totalRev += b.net;
        }
        if (totalRev > 0) {
            entries.add(new VoucherEntry(line++, id3302, "收入結轉本期損益", 0, totalRev));
        }
        for (AcctBal b : expenses) {
            if (b.net == 0) continue;
            totalExp += b.net;
        }
        if (totalExp > 0) {
            entries.add(new VoucherEntry(line++, id3302, "費用結轉本期損益", totalExp, 0));
            for (AcctBal b : expenses) {
                if (b.net == 0) continue;
                entries.add(new VoucherEntry(line++, b.accountId, "結轉費用 " + b.code, 0, b.net));
            }
        }
        long netIncome = totalRev - totalExp;
        if (netIncome > 0) {
            entries.add(new VoucherEntry(line++, id3302, "本期損益結轉累積盈虧", netIncome, 0));
            entries.add(new VoucherEntry(line++, id3301, "本期純益轉入", 0, netIncome));
        } else if (netIncome < 0) {
            long loss = -netIncome;
            entries.add(new VoucherEntry(line++, id3301, "本期純損轉入", loss, 0));
            entries.add(new VoucherEntry(line++, id3302, "本期損益結轉累積盈虧", 0, loss));
        }
        return entries;
    }

    public void tagVoucherAsYearEnd(Connection conn, long voucherId, int year) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE vouchers SET voucher_type=?, closing_year=? WHERE id=?")) {
            ps.setString(1, VOUCHER_TYPE_YEAR_END);
            ps.setInt(2, year);
            ps.setLong(3, voucherId);
            ps.executeUpdate();
        }
    }

    public void tagVoucherAsYearEndReverse(Connection conn, long voucherId, int year) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE vouchers SET voucher_type=?, closing_year=? WHERE id=?")) {
            ps.setString(1, VOUCHER_TYPE_YEAR_END_REVERSE);
            ps.setInt(2, year);
            ps.setLong(3, voucherId);
            ps.executeUpdate();
        }
    }
}
