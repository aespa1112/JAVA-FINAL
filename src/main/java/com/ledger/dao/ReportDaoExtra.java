package com.ledger.dao;

import com.ledger.config.DbManager;
import com.ledger.model.FinancialStatementItem;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/**
 * 補充報表：權益變動表、現金流量表（教學用簡化間接法）。
 */
public class ReportDaoExtra {

    public List<FinancialStatementItem> getEquityChanges(String startDate, String endDate) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return getEquityChanges(conn, startDate, endDate);
        }
    }

    /**
     * 權益變動表（EAS 格式）。
     *
     * <p>勾稽式：期末權益 = 期初權益 ＋ 本期淨利 ＋ 股本變動 ＋ 資本公積變動
     * ＋ 保留盈餘其他增加 － 股利分配 ＋ 其他綜合損益。
     * 「本期淨利結轉保留盈餘（結帳轉入）」僅為資訊列：結帳傳票把淨利轉入
     * 3301，若同時計入淨利與結轉將重複加計，故不列入加總。
     * 股利分配：本系統種子科目表無專用股利科目，直接借記 3301 者視為分配
     *（借方合計以負值列示）；其餘直接貸記 3301 者列入「保留盈餘其他增加」。</p>
     */
    public List<FinancialStatementItem> getEquityChanges(Connection conn, String startDate, String endDate) throws SQLException {
        List<FinancialStatementItem> list = new ArrayList<>();

        long beginEquity = equityBalanceBefore(conn, startDate);
        long periodNetIncome = periodNetIncome(conn, startDate, endDate);
        long capitalInject = accountNetChange(conn, startDate, endDate, "3101");
        long capitalSurplus = accountNetChange(conn, startDate, endDate, "3201");
        long[] retained3301 = accountDebitCreditChangeExcludingClosing(conn, startDate, endDate, "3301");
        long retainedOtherIncrease = retained3301[1]; // 非結帳傳票貸記 3301
        long dividends = -retained3301[0];            // 非結帳傳票借記 3301，列為負值
        long oci = 0; // 其他綜合損益：本系統尚無 OCI 科目，佔位為 0
        long closingTransfer = ReportDao.closingTransferInRange(conn, startDate, endDate);

        long endEquity = beginEquity + periodNetIncome + capitalInject + capitalSurplus
                + retainedOtherIncrease + dividends + oci;

        list.add(new FinancialStatementItem("權益變動", "BEG", "期初權益餘額", beginEquity));
        list.add(new FinancialStatementItem("權益變動", "NI", "本期淨利（損）", periodNetIncome));
        list.add(new FinancialStatementItem("權益變動", "3101", "普通股股本變動", capitalInject));
        list.add(new FinancialStatementItem("權益變動", "3201", "資本公積變動", capitalSurplus));
        list.add(new FinancialStatementItem("權益變動", "3301_INC", "保留盈餘其他增加", retainedOtherIncrease));
        list.add(new FinancialStatementItem("權益變動", "DIVIDENDS", "股利分配", dividends));
        list.add(new FinancialStatementItem("權益變動", "OCI", "其他綜合損益", oci));
        list.add(new FinancialStatementItem("權益變動", "CLOSE_TRANSFER",
                "本期淨利結轉保留盈餘（結帳轉入，已含於本期淨利，不重複加計）", closingTransfer));
        list.add(new FinancialStatementItem("合計", "END", "期末權益餘額", endEquity));
        return list;
    }

    public List<FinancialStatementItem> getCashFlow(String startDate, String endDate) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return getCashFlow(conn, startDate, endDate);
        }
    }

    /**
     * 現金流量表（間接法）。
     *
     * <p>營業活動現金流 = 本期淨利（排除年結傳票，否則年結後歸零）
     * ＋ 非現金項目加回（折舊、攤銷、呆帳費用——皆取期間內已過帳傳票的
     * 實際發生額，非硬編碼零值；科目不存在時該項為 0）
     * ＋ 營運資金變動。投資／籌資活動同舊版。</p>
     */
    public List<FinancialStatementItem> getCashFlow(Connection conn, String startDate, String endDate) throws SQLException {
        List<FinancialStatementItem> list = new ArrayList<>();

        long ni = periodNetIncome(conn, startDate, endDate);

        // 非現金項目加回：實際已過帳金額（折舊 5208；攤銷 5211／5209；呆帳 5210）
        long depreciation = postedExpenseTotal(conn, startDate, endDate, "5208");
        long amortisation = postedExpenseTotal(conn, startDate, endDate, "5211", "5209");
        long badDebt = postedExpenseTotal(conn, startDate, endDate, "5210");
        long nonCashAddBacks = depreciation + amortisation + badDebt;

        long dAr = -accountDebitNetChange(conn, startDate, endDate, "1122");
        long dPrepay = -accountDebitNetChange(conn, startDate, endDate, "1141");
        long dInv = -accountDebitNetChange(conn, startDate, endDate, "1201");
        long dAp = accountNetChange(conn, startDate, endDate, "2122");
        long dNp = accountNetChange(conn, startDate, endDate, "2121");
        long dSal = accountNetChange(conn, startDate, endDate, "2124");
        long dTax = accountNetChange(conn, startDate, endDate, "2125");

        long workingCapital = dAr + dPrepay + dInv + dAp + dNp + dSal + dTax;
        long operating = ni + nonCashAddBacks + workingCapital;

        long dPpe = -accountDebitNetChange(conn, startDate, endDate, "1401");
        long investing = dPpe;

        long dLoan = accountNetChange(conn, startDate, endDate, "2101");
        long dCap = accountNetChange(conn, startDate, endDate, "3101");
        long dSur = accountNetChange(conn, startDate, endDate, "3201");
        long financing = dLoan + dCap + dSur;

        long netChange = operating + investing + financing;
        long beginCash = cashBalanceBefore(conn, startDate);
        long endCash = beginCash + netChange;
        long actualEndCash = cashBalanceAsOf(conn, endDate);

        list.add(new FinancialStatementItem("營業活動", "NI", "本期淨利（損）", ni));
        list.add(new FinancialStatementItem("營業活動", "DEP_ADD", "加回：折舊費用", depreciation));
        list.add(new FinancialStatementItem("營業活動", "AMORT_ADD", "加回：攤銷費用", amortisation));
        list.add(new FinancialStatementItem("營業活動", "BADDEBT_ADD", "加回：呆帳費用", badDebt));
        list.add(new FinancialStatementItem("營業活動", "NONCASH_ADD", "非現金項目加回合計", nonCashAddBacks));
        list.add(new FinancialStatementItem("營業活動", "WC", "營運資金變動合計", workingCapital));
        list.add(new FinancialStatementItem("營業活動", "CFO", "營業活動之淨現金流", operating));
        list.add(new FinancialStatementItem("投資活動", "CFI", "投資活動之淨現金流", investing));
        list.add(new FinancialStatementItem("籌資活動", "CFF", "籌資活動之淨現金流", financing));
        list.add(new FinancialStatementItem("合計", "NET", "本期現金增（減）淨額", netChange));
        list.add(new FinancialStatementItem("合計", "BEG_CASH", "期初現金及約當現金", beginCash));
        list.add(new FinancialStatementItem("合計", "END_CASH", "期末現金及約當現金（推算）", endCash));
        list.add(new FinancialStatementItem("合計", "ACTUAL_CASH", "期末現金及約當現金（帳列）", actualEndCash));
        return list;
    }

    /**
     * 期間內指定費用科目的實際發生額（借方淨額，分），排除年結／反結傳票
     *（結帳分錄貸記費用沖銷，若納入會抵銷實際費用）。科目不存在時為 0。
     */
    private long postedExpenseTotal(Connection conn, String start, String end, String... codes) throws SQLException {
        if (codes == null || codes.length == 0) {
            return 0L;
        }
        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < codes.length; i++) {
            if (i > 0) placeholders.append(", ");
            placeholders.append("?");
        }
        StringBuilder sql = new StringBuilder(
                "SELECT COALESCE(SUM(e.debit_minor - e.credit_minor), 0) "
                + "FROM voucher_entries e JOIN vouchers v ON v.id = e.voucher_id "
                + "JOIN accounts a ON a.id = e.account_id "
                + "WHERE v.status = 'POSTED' AND a.type = 'EXPENSE' AND a.code IN (" + placeholders + ")");
        sql.append(ReportDao.nonClosingVoucherFilter(conn, "v"));
        List<String> params = new ArrayList<>();
        for (String c : codes) params.add(c);
        if (start != null && !start.isBlank()) { sql.append(" AND v.voucher_date >= ?"); params.add(start.trim()); }
        if (end != null && !end.isBlank()) { sql.append(" AND v.voucher_date <= ?"); params.add(end.trim()); }
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) ps.setString(i + 1, params.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    /**
     * 指定科目在期間內、排除年結／反結傳票的借／貸方合計 [debit, credit]。
     * 用於權益變動表拆解 3301 的直接增減（結帳轉入另列、不重複加計）。
     */
    private long[] accountDebitCreditChangeExcludingClosing(Connection conn, String start, String end, String code) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "SELECT COALESCE(SUM(e.debit_minor),0), COALESCE(SUM(e.credit_minor),0) "
                + "FROM voucher_entries e JOIN vouchers v ON v.id=e.voucher_id JOIN accounts a ON a.id=e.account_id "
                + "WHERE v.status='POSTED' AND a.code = ?");
        sql.append(ReportDao.nonClosingVoucherFilter(conn, "v"));
        List<String> params = new ArrayList<>();
        params.add(code);
        if (start != null && !start.isBlank()) { sql.append(" AND v.voucher_date >= ?"); params.add(start.trim()); }
        if (end != null && !end.isBlank()) { sql.append(" AND v.voucher_date <= ?"); params.add(end.trim()); }
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) ps.setString(i + 1, params.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return new long[]{rs.getLong(1), rs.getLong(2)};
            }
        }
        return new long[]{0, 0};
    }

    /**
     * 本期淨利（分）：僅計一般／調整傳票。舊版納入年結傳票，年結後收入費用
     * 皆被沖銷為零、淨利歸零；改為排除後，年結前後淨利一致。
     */
    private long periodNetIncome(Connection conn, String start, String end) throws SQLException {
        return ReportDao.periodNetIncomeExcludingClosing(conn, start, end);
    }

    private long equityBalanceBefore(Connection conn, String startDate) throws SQLException {
        String sql =
                "SELECT a.type, COALESCE(SUM(e.debit_minor),0) d, COALESCE(SUM(e.credit_minor),0) c " +
                "FROM accounts a LEFT JOIN (" +
                "  SELECT e.account_id, e.debit_minor, e.credit_minor FROM voucher_entries e " +
                "  JOIN vouchers v ON v.id=e.voucher_id WHERE v.status='POSTED'" +
                (startDate != null && !startDate.isBlank() ? " AND v.voucher_date < ?" : "") +
                ") e ON a.id=e.account_id WHERE a.type IN ('EQUITY','REVENUE','EXPENSE') GROUP BY a.type";
        long total = 0;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            if (startDate != null && !startDate.isBlank()) ps.setString(1, startDate.trim());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String t = rs.getString(1);
                    long d = rs.getLong(2), c = rs.getLong(3);
                    if ("EXPENSE".equalsIgnoreCase(t)) total += -(d - c);
                    else total += (c - d);
                }
            }
        }
        return total;
    }

    /** 負債／權益：credit - debit */
    private long accountNetChange(Connection conn, String start, String end, String code) throws SQLException {
        long[] dc = sumDebitCredit(conn, start, end, code);
        return dc[1] - dc[0];
    }

    /** 資產：debit - credit（期間淨增加） */
    private long accountDebitNetChange(Connection conn, String start, String end, String code) throws SQLException {
        long[] dc = sumDebitCredit(conn, start, end, code);
        return dc[0] - dc[1];
    }

    private long[] sumDebitCredit(Connection conn, String start, String end, String code) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "SELECT COALESCE(SUM(e.debit_minor),0), COALESCE(SUM(e.credit_minor),0) " +
                "FROM voucher_entries e JOIN vouchers v ON v.id=e.voucher_id JOIN accounts a ON a.id=e.account_id " +
                "WHERE v.status='POSTED' AND a.code = ?"
        );
        List<String> params = new ArrayList<>();
        params.add(code);
        if (start != null && !start.isBlank()) { sql.append(" AND v.voucher_date >= ?"); params.add(start.trim()); }
        if (end != null && !end.isBlank()) { sql.append(" AND v.voucher_date <= ?"); params.add(end.trim()); }

        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) ps.setString(i + 1, params.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return new long[]{rs.getLong(1), rs.getLong(2)};
            }
        }
        return new long[]{0, 0};
    }

    private long cashBalanceBefore(Connection conn, String start) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "SELECT COALESCE(SUM(e.debit_minor - e.credit_minor),0) " +
                "FROM voucher_entries e JOIN vouchers v ON v.id=e.voucher_id JOIN accounts a ON a.id=e.account_id " +
                "WHERE v.status='POSTED' AND a.code IN ('1101','1102')"
        );
        if (start != null && !start.isBlank()) {
            sql.append(" AND v.voucher_date < ?");
        }
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            if (start != null && !start.isBlank()) ps.setString(1, start.trim());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    private long cashBalanceAsOf(Connection conn, String asOf) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "SELECT COALESCE(SUM(e.debit_minor - e.credit_minor),0) " +
                "FROM voucher_entries e JOIN vouchers v ON v.id=e.voucher_id JOIN accounts a ON a.id=e.account_id " +
                "WHERE v.status='POSTED' AND a.code IN ('1101','1102')"
        );
        if (asOf != null && !asOf.isBlank()) {
            sql.append(" AND v.voucher_date <= ?");
        }
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            if (asOf != null && !asOf.isBlank()) ps.setString(1, asOf.trim());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }
}
