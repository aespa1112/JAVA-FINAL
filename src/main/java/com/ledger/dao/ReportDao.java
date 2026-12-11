package com.ledger.dao;

import com.ledger.config.DbManager;
import com.ledger.exception.BusinessException;
import com.ledger.model.FinancialStatementItem;
import com.ledger.model.GeneralLedgerItem;
import com.ledger.model.TrialBalanceItem;
import java.sql.*;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class ReportDao {

    public List<TrialBalanceItem> getTrialBalance(String startDate, String endDate) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return getTrialBalance(conn, startDate, endDate);
        }
    }

    public List<TrialBalanceItem> getTrialBalance(Connection conn, String startDate, String endDate) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "SELECT a.code, a.name, a.type, a.normal_side, " +
                "       COALESCE(SUM(ve.debit_minor), 0) AS total_debit, " +
                "       COALESCE(SUM(ve.credit_minor), 0) AS total_credit " +
                "FROM accounts a " +
                "LEFT JOIN ( " +
                "    SELECT e.account_id, e.debit_minor, e.credit_minor " +
                "    FROM voucher_entries e " +
                "    JOIN vouchers v ON v.id = e.voucher_id " +
                "    WHERE v.status = 'POSTED' "
        );
        List<String> params = new ArrayList<>();
        if (startDate != null && !startDate.trim().isEmpty()) {
            sql.append(" AND v.voucher_date >= ? ");
            params.add(startDate.trim());
        }
        if (endDate != null && !endDate.trim().isEmpty()) {
            sql.append(" AND v.voucher_date <= ? ");
            params.add(endDate.trim());
        }
        sql.append(") ve ON a.id = ve.account_id GROUP BY a.id ORDER BY a.code");

        List<TrialBalanceItem> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setString(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String code = rs.getString("code");
                    String name = rs.getString("name");
                    String type = rs.getString("type");
                    String normalSide = rs.getString("normal_side");
                    long debit = rs.getLong("total_debit");
                    long credit = rs.getLong("total_credit");
                    long net;
                    if ("DEBIT".equalsIgnoreCase(normalSide)) {
                        net = debit - credit;
                    } else {
                        net = credit - debit;
                    }
                    list.add(new TrialBalanceItem(code, name, type, normalSide, debit, credit, net));
                }
            }
        }
        return list;
    }

    public List<GeneralLedgerItem> getGeneralLedger(long accountId, String startDate, String endDate) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return getGeneralLedger(conn, accountId, startDate, endDate);
        }
    }

    public List<GeneralLedgerItem> getGeneralLedger(Connection conn, long accountId, String startDate, String endDate) throws SQLException {
        String normalSide = "DEBIT";
        String accSql = "SELECT normal_side FROM accounts WHERE id = ?";
        try (PreparedStatement ps = conn.prepareStatement(accSql)) {
            ps.setLong(1, accountId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    normalSide = rs.getString("normal_side");
                }
            }
        }

        // ---------- 計算期初餘額（startDate 之前已過帳分錄的淨額）----------
        long openingBalance = 0;
        boolean hasStartDate = startDate != null && !startDate.trim().isEmpty();
        if (hasStartDate) {
            String openingSql =
                    "SELECT COALESCE(SUM(e.debit_minor), 0) AS total_debit, " +
                    "       COALESCE(SUM(e.credit_minor), 0) AS total_credit " +
                    "FROM voucher_entries e " +
                    "JOIN vouchers v ON v.id = e.voucher_id " +
                    "WHERE e.account_id = ? AND v.status = 'POSTED' AND v.voucher_date < ?";
            try (PreparedStatement ps = conn.prepareStatement(openingSql)) {
                ps.setLong(1, accountId);
                ps.setString(2, startDate.trim());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        long debit = rs.getLong("total_debit");
                        long credit = rs.getLong("total_credit");
                        if ("DEBIT".equalsIgnoreCase(normalSide)) {
                            openingBalance = debit - credit;
                        } else {
                            openingBalance = credit - debit;
                        }
                    }
                }
            }
        }

        // ---------- 查詢期間內明細 ----------
        StringBuilder sql = new StringBuilder(
                "SELECT v.voucher_date, v.voucher_no, v.summary, e.line_no, e.memo, e.debit_minor, e.credit_minor " +
                "FROM voucher_entries e " +
                "JOIN vouchers v ON v.id = e.voucher_id " +
                "WHERE e.account_id = ? AND v.status = 'POSTED' "
        );
        List<Object> params = new ArrayList<>();
        params.add(accountId);

        if (hasStartDate) {
            sql.append(" AND v.voucher_date >= ? ");
            params.add(startDate.trim());
        }
        if (endDate != null && !endDate.trim().isEmpty()) {
            sql.append(" AND v.voucher_date <= ? ");
            params.add(endDate.trim());
        }
        sql.append(" ORDER BY v.voucher_date ASC, v.voucher_no ASC, e.line_no ASC");

        List<GeneralLedgerItem> list = new ArrayList<>();
        long runningBalance = openingBalance;

        // 有期初餘額時，在最前方插入「期初餘額」列，方便閱讀與 CSV 匯出
        if (hasStartDate) {
            list.add(new GeneralLedgerItem(
                    startDate.trim(),
                    "—",
                    "期初餘額",
                    0,
                    "",
                    0L,
                    0L,
                    openingBalance
            ));
        }

        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long debit = rs.getLong("debit_minor");
                    long credit = rs.getLong("credit_minor");
                    if ("DEBIT".equalsIgnoreCase(normalSide)) {
                        runningBalance += (debit - credit);
                    } else {
                        runningBalance += (credit - debit);
                    }
                    list.add(new GeneralLedgerItem(
                            rs.getString("voucher_date"),
                            rs.getString("voucher_no"),
                            rs.getString("summary"),
                            rs.getInt("line_no"),
                            rs.getString("memo"),
                            debit,
                            credit,
                            runningBalance
                    ));
                }
            }
        }
        return list;
    }

    /**
     * 明細分類帳（依科目代碼前綴查詢各明細科目流水帳及期初/期末餘額）。
     * Port 自 r13。鍵為「科目代碼 科目名稱」，值為該科目之總分類帳明細。
     */
    public Map<String, List<GeneralLedgerItem>> getSubLedger(String accountCodePrefix, String startDate, String endDate) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return getSubLedger(conn, accountCodePrefix, startDate, endDate);
        }
    }

    public Map<String, List<GeneralLedgerItem>> getSubLedger(Connection conn, String accountCodePrefix, String startDate, String endDate) throws SQLException {
        String prefix = accountCodePrefix == null ? "" : accountCodePrefix.trim();
        Map<String, List<GeneralLedgerItem>> result = new LinkedHashMap<>();
        String sql = "SELECT id, code, name FROM accounts WHERE code LIKE ? ORDER BY code";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, prefix + "%");
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long id = rs.getLong("id");
                    String key = rs.getString("code") + " " + rs.getString("name");
                    result.put(key, getGeneralLedger(conn, id, startDate, endDate));
                }
            }
        }
        return result;
    }

    public List<FinancialStatementItem> getIncomeStatement(String startDate, String endDate) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return getIncomeStatement(conn, startDate, endDate);
        }
    }

    /**
     * 損益表（EAS 分層格式），並排除年結傳票。
     *
     * <p>分層：營業收入淨額 → 營業成本 → 營業毛利 → 營業費用 → 營業利益 →
     * 營業外收入／支出 → 稅前淨利 → 所得稅費用 → 本期淨利。
     * 科目歸類依代號：41xx／42xx 營業收入、51xx 營業成本、52xx／53xx 營業費用、
     * 59xx 所得稅費用、7xxx 營業外收支；未列舉者預設為營業項目。</p>
     *
     * <p>關鍵：年結傳票（voucher_type YEAR_END_CLOSE／YEAR_END_REVERSE）會把收入
     * 費用餘額沖銷為零；若納入計算，年結「後」的損益表將全數歸零。
     * 因此損益一律只計一般／調整傳票（voucher_type NULL／'NORMAL'／''），
     * 年結前後皆呈現同一年度的真實經營成果。</p>
     *
     * <p>向下相容：保留 TOTAL_REV（全部收入合計）、TOTAL_EXP（全部費用合計）、
     * NET_INCOME（本期淨利）三個代號，供既有測試與勾稽服務使用。</p>
     */
    public List<FinancialStatementItem> getIncomeStatement(Connection conn, String startDate, String endDate) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "SELECT a.type, a.code, a.name, " +
                "       COALESCE(SUM(ve.debit_minor), 0) AS total_debit, " +
                "       COALESCE(SUM(ve.credit_minor), 0) AS total_credit " +
                "FROM accounts a " +
                "LEFT JOIN ( " +
                "    SELECT e.account_id, e.debit_minor, e.credit_minor " +
                "    FROM voucher_entries e " +
                "    JOIN vouchers v ON v.id = e.voucher_id " +
                "    WHERE v.status = 'POSTED' "
        );
        if (hasVoucherTypeColumn(conn)) {
            sql.append(" AND (v.voucher_type IS NULL OR v.voucher_type NOT IN ('YEAR_END_CLOSE', 'YEAR_END_REVERSE')) ");
        }
        List<String> params = new ArrayList<>();
        if (startDate != null && !startDate.trim().isEmpty()) {
            sql.append(" AND v.voucher_date >= ? ");
            params.add(startDate.trim());
        }
        if (endDate != null && !endDate.trim().isEmpty()) {
            sql.append(" AND v.voucher_date <= ? ");
            params.add(endDate.trim());
        }
        sql.append(") ve ON a.id = ve.account_id " +
                   "WHERE a.type IN ('REVENUE', 'EXPENSE') " +
                   "GROUP BY a.id ORDER BY a.code");

        List<FinancialStatementItem> list = new ArrayList<>();
        long operatingRevenue = 0, costOfSales = 0, operatingExpense = 0;
        long nonOperatingIncome = 0, nonOperatingExpense = 0, incomeTax = 0;
        long totalRevenue = 0, totalExpense = 0;

        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setString(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String type = rs.getString("type");
                    String code = rs.getString("code");
                    String name = rs.getString("name");
                    long debit = rs.getLong("total_debit");
                    long credit = rs.getLong("total_credit");
                    if ("REVENUE".equalsIgnoreCase(type)) {
                        long amount = credit - debit;
                        totalRevenue += amount;
                        if (isNonOperatingCode(code)) {
                            nonOperatingIncome += amount;
                            list.add(new FinancialStatementItem("營業外收入", code, name, amount));
                        } else {
                            operatingRevenue += amount;
                            list.add(new FinancialStatementItem("營業收入", code, name, amount));
                        }
                    } else {
                        long amount = debit - credit;
                        totalExpense += amount;
                        if (isCostOfSalesCode(code)) {
                            costOfSales += amount;
                            list.add(new FinancialStatementItem("營業成本", code, name, amount));
                        } else if (isIncomeTaxCode(code)) {
                            incomeTax += amount;
                            list.add(new FinancialStatementItem("所得稅費用", code, name, amount));
                        } else if (isNonOperatingCode(code)) {
                            nonOperatingExpense += amount;
                            list.add(new FinancialStatementItem("營業外支出", code, name, amount));
                        } else {
                            operatingExpense += amount;
                            list.add(new FinancialStatementItem("營業費用", code, name, amount));
                        }
                    }
                }
            }
        }
        long grossProfit = operatingRevenue - costOfSales;
        long operatingProfit = grossProfit - operatingExpense;
        long pretaxProfit = operatingProfit + nonOperatingIncome - nonOperatingExpense;
        long netIncome = pretaxProfit - incomeTax;

        list.add(new FinancialStatementItem("合計", "OP_REV", "營業收入淨額", operatingRevenue));
        list.add(new FinancialStatementItem("合計", "COGS", "營業成本", costOfSales));
        list.add(new FinancialStatementItem("合計", "GROSS_PROFIT", "營業毛利（損）", grossProfit));
        list.add(new FinancialStatementItem("合計", "OPEX", "營業費用", operatingExpense));
        list.add(new FinancialStatementItem("合計", "OP_PROFIT", "營業利益（損）", operatingProfit));
        list.add(new FinancialStatementItem("合計", "NONOP_INC", "營業外收入", nonOperatingIncome));
        list.add(new FinancialStatementItem("合計", "NONOP_EXP", "營業外支出", nonOperatingExpense));
        list.add(new FinancialStatementItem("合計", "PRETAX_PROFIT", "稅前淨利（損）", pretaxProfit));
        list.add(new FinancialStatementItem("合計", "TAX", "所得稅費用", incomeTax));
        list.add(new FinancialStatementItem("合計", "TOTAL_REV", "營業收入合計", totalRevenue));
        list.add(new FinancialStatementItem("合計", "TOTAL_EXP", "營業費用合計", totalExpense));
        list.add(new FinancialStatementItem("結算", "NET_INCOME", "本期淨利（損）", netIncome));
        return list;
    }

    private static boolean isNonOperatingCode(String code) {
        return code != null && code.startsWith("7");
    }

    private static boolean isCostOfSalesCode(String code) {
        return code != null && code.startsWith("51");
    }

    private static boolean isIncomeTaxCode(String code) {
        return code != null && code.startsWith("59");
    }

    public List<FinancialStatementItem> getBalanceSheet(String asOfDate) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return getBalanceSheet(conn, asOfDate);
        }
    }

    /**
     * 資產負債表（含流動／非流動分類）。
     *
     * <h2>3301／3302 單一事實來源（Single Source of Truth）—— 本次修正（P0）</h2>
     * <p>舊版邏輯：跳過 3302 實際餘額、3301 取實際餘額再「加計」前期損益
     * （priorNetIncome），3302 取「當年度收入費用重算」。此重算與年結傳票
     * 沒有明確的狀態分界，只在「每年皆經 YearEndClosingService 結帳、且沒有
     * 任何一筆收支逃過結帳分錄」時才恰好正確；一旦有收支逃過結帳（例如未來
     * 以獨立 voucher_type 標記的調整分錄、直接借貸 3302 的更正），同一筆
     * 損益會同時出現在「3301 實際餘額（結帳轉入）」與「重算的 3302／前期
     * 滾入」之中，造成重複計數；且年結後損益表因結帳分錄沖銷而歸零，
     * 損益表淨利與資負表 3302 的勾稽在年結後形同虛設（0 = 0）。</p>
     * <p>新版邏輯（以 {@code year_end_closings} 最新狀態為準，逐年判定）：</p>
     * <ul>
     *   <li>某年度已結帳（最新結帳紀錄狀態為 POSTED）：該年度損益已由結帳傳票
     *       轉入 3301／3302——<b>直接採用已過帳傳票的實際餘額</b>，不再重算。
     *       3302 實際餘額在完整結帳後為 0，3301 實際餘額已含該年度淨利。</li>
     *   <li>某年度未結帳（無紀錄、DRAFT、或已反結 REVERSED）：該年度損益仍在
     *       收入／費用科目——3302 取該年度收入費用淨額（排除年結／反結傳票），
     *       3301 取實際餘額「加計」該年度以前「未結帳年度」的損益淨額。</li>
     *   <li>反結後（REVERSED）視為未結帳：反結傳票已把結帳轉入沖回，實際 3301
     *       不再含該年度淨利，收入／費用淨額重新成為事實來源，兩者自動銜接。</li>
     * </ul>
     * <p>分類：優先讀 {@code accounts.classification}（MIGRATION-v4 新增欄位）；
     * 欄位不存在或為空時，依代號區間推斷（11xx／12xx 流動資產、14xx／15xx
     * 非流動資產、21xx 流動負債、22xx 非流動負債），權益與損益類不分類。</p>
     */
    public List<FinancialStatementItem> getBalanceSheet(Connection conn, String asOfDate) throws SQLException {
        // 截止日期必填：空值一律視為系統當日，避免納入未來已過帳傳票
        String effectiveAsOf;
        if (asOfDate == null || asOfDate.trim().isEmpty()) {
            effectiveAsOf = LocalDate.now().toString();
        } else {
            try {
                effectiveAsOf = LocalDate.parse(asOfDate.trim()).toString();
            } catch (Exception e) {
                throw new BusinessException("資產負債表截止日期格式無效，請使用 YYYY-MM-DD 格式: " + asOfDate);
            }
        }
        int currentYear = LocalDate.parse(effectiveAsOf).getYear();
        String yearStart = String.format("%04d-01-01", currentYear);

        boolean hasClassification = hasColumn(conn, "accounts", "classification");
        java.util.Set<Integer> closedYears = postedClosedYears(conn);

        // 全科目實際餘額（已過帳、<= 截止日）
        StringBuilder sql = new StringBuilder(
                "SELECT a.type, a.code, a.name, "
                + (hasClassification ? "a.classification, " : "NULL AS classification, ")
                + "COALESCE(SUM(ve.debit_minor), 0) AS total_debit, "
                + "COALESCE(SUM(ve.credit_minor), 0) AS total_credit "
                + "FROM accounts a "
                + "LEFT JOIN ( "
                + "    SELECT e.account_id, e.debit_minor, e.credit_minor "
                + "    FROM voucher_entries e "
                + "    JOIN vouchers v ON v.id = e.voucher_id "
                + "    WHERE v.status = 'POSTED' AND v.voucher_date <= ? "
                + ") ve ON a.id = ve.account_id "
                + "WHERE a.type IN ('ASSET', 'LIABILITY', 'EQUITY') "
                + "GROUP BY a.id ORDER BY a.code");

        List<FinancialStatementItem> list = new ArrayList<>();
        long totalAssets = 0, totalCurrentAssets = 0, totalNonCurrentAssets = 0;
        long totalLiabilities = 0, totalCurrentLiabilities = 0, totalNonCurrentLiabilities = 0;
        long totalEquity = 0;
        long actual3301 = 0, actual3302 = 0;

        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setString(1, effectiveAsOf);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String type = rs.getString("type");
                    String code = rs.getString("code");
                    String name = rs.getString("name");
                    String classification = rs.getString("classification");
                    long debit = rs.getLong("total_debit");
                    long credit = rs.getLong("total_credit");

                    if ("3301".equals(code)) {
                        actual3301 = credit - debit;
                        continue;
                    }
                    if ("3302".equals(code)) {
                        actual3302 = credit - debit;
                        continue;
                    }

                    if ("ASSET".equalsIgnoreCase(type)) {
                        // 備抵科目（借方餘額為負之貸方正常科目，如累計折舊）以借-貸計入，
                        // 負值自動抵減資產總額。
                        long net = debit - credit;
                        totalAssets += net;
                        String bucket = classifyAccount(code, classification);
                        if ("NON_CURRENT".equals(bucket)) {
                            totalNonCurrentAssets += net;
                            list.add(new FinancialStatementItem("非流動資產", code, name, net));
                        } else {
                            totalCurrentAssets += net;
                            list.add(new FinancialStatementItem("流動資產", code, name, net));
                        }
                    } else if ("LIABILITY".equalsIgnoreCase(type)) {
                        long net = credit - debit;
                        totalLiabilities += net;
                        String bucket = classifyAccount(code, classification);
                        if ("NON_CURRENT".equals(bucket)) {
                            totalNonCurrentLiabilities += net;
                            list.add(new FinancialStatementItem("非流動負債", code, name, net));
                        } else {
                            totalCurrentLiabilities += net;
                            list.add(new FinancialStatementItem("流動負債", code, name, net));
                        }
                    } else if ("EQUITY".equalsIgnoreCase(type)) {
                        long net = credit - debit;
                        totalEquity += net;
                        list.add(new FinancialStatementItem("權益", code, name, net));
                    }
                }
            }
        }

        // ---- 3301 / 3302：依「逐年是否已結帳」決定事實來源 ----
        // (1) 截止日以前、未結帳年度的損益淨額（以一般／調整傳票計，不含年結／反結傳票）：
        //     全部前期非結帳損益 減掉 已結帳前期年度的損益（該部分已在 3301 實際餘額內）。
        long priorNonClosingNetIncome = periodNetIncomeExcludingClosing(conn, null, yearStartExclusiveEnd(yearStart));
        long closedPriorNetIncome = 0;
        for (int y : closedYears) {
            if (y < currentYear) {
                closedPriorNetIncome += yearNetIncome(conn, y);
            }
        }
        long priorUnclosedNetIncome = priorNonClosingNetIncome - closedPriorNetIncome;

        // (2) 本年度：已結帳取 3302 實際餘額；未結帳取當年度損益淨額（排除年結／反結傳票），
        //     且以截止日為上界（年中報表不得納入截止日之後的損益）。
        boolean currentYearClosed = closedYears.contains(currentYear);
        long reported3302 = currentYearClosed ? actual3302
                : periodNetIncomeExcludingClosing(conn, yearStart, effectiveAsOf);
        long reported3301 = actual3301 + priorUnclosedNetIncome;

        list.add(new FinancialStatementItem("權益", "3301", "保留盈餘", reported3301));
        totalEquity += reported3301;
        list.add(new FinancialStatementItem("權益", "3302",
                currentYearClosed ? "本期損益（已結帳：實際餘額）" : "本期損益（未結帳：當年度損益）",
                reported3302));
        totalEquity += reported3302;

        list.add(new FinancialStatementItem("合計", "TOTAL_CUR_ASSET", "流動資產合計", totalCurrentAssets));
        list.add(new FinancialStatementItem("合計", "TOTAL_NONCUR_ASSET", "非流動資產合計", totalNonCurrentAssets));
        list.add(new FinancialStatementItem("合計", "TOTAL_ASSET", "資產總額", totalAssets));
        list.add(new FinancialStatementItem("合計", "TOTAL_CUR_LIAB", "流動負債合計", totalCurrentLiabilities));
        list.add(new FinancialStatementItem("合計", "TOTAL_NONCUR_LIAB", "非流動負債合計", totalNonCurrentLiabilities));
        list.add(new FinancialStatementItem("合計", "TOTAL_LIAB", "負債總額", totalLiabilities));
        list.add(new FinancialStatementItem("合計", "TOTAL_EQUITY", "權益總額", totalEquity));
        list.add(new FinancialStatementItem("合計", "TOTAL_LIAB_EQUITY", "負債及權益總額", totalLiabilities + totalEquity));
        return list;
    }

    /** yearStart（YYYY-01-01）的「前一日」字串，作為前期區間的 endDate（<= 該日）。 */
    private static String yearStartExclusiveEnd(String yearStart) {
        return LocalDate.parse(yearStart).minusDays(1).toString();
    }

    // =========================================================================
    // 共用查詢（同 package 的 ReportDaoExtra 亦使用）
    // =========================================================================

    /** 資料表是否具有指定欄位（以 PRAGMA table_info 判定；舊庫可能尚未遷移）。 */
    static boolean hasColumn(Connection conn, String table, String column) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(" + table + ")")) {
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (column.equalsIgnoreCase(rs.getString("name"))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** vouchers 是否具有 voucher_type 欄位（無則表示尚未有任何年結傳票）。 */
    static boolean hasVoucherTypeColumn(Connection conn) throws SQLException {
        return hasColumn(conn, "vouchers", "voucher_type");
    }

    /** 年結／反結傳票的排除條件（voucher 別名為 v；無 voucher_type 欄位時為空字串）。 */
    static String nonClosingVoucherFilter(Connection conn, String voucherAlias) throws SQLException {
        if (!hasVoucherTypeColumn(conn)) {
            return "";
        }
        return " AND (" + voucherAlias + ".voucher_type IS NULL OR " + voucherAlias
                + ".voucher_type NOT IN ('YEAR_END_CLOSE', 'YEAR_END_REVERSE')) ";
    }

    /**
     * 已結帳年度集合：year_end_closings 中各年度最新一筆紀錄狀態為 POSTED 者。
     * 表不存在（尚未執行過年結）時回傳空集合，不拋錯。
     */
    static java.util.Set<Integer> postedClosedYears(Connection conn) throws SQLException {
        java.util.Set<Integer> closed = new java.util.HashSet<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='year_end_closings'")) {
            if (!rs.next() || rs.getInt(1) == 0) {
                return closed;
            }
        }
        String sql =
                "SELECT y.fiscal_year FROM year_end_closings y WHERE y.status = 'POSTED' "
                + "AND y.closing_sequence = (SELECT MAX(y2.closing_sequence) "
                + "FROM year_end_closings y2 WHERE y2.fiscal_year = y.fiscal_year)";
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                closed.add(rs.getInt(1));
            }
        }
        return closed;
    }

    /**
     * 某一年度的損益淨額（分）：收入貸方淨額減費用借方淨額，
     * 僅計一般／調整傳票（排除年結／反結傳票，否則年結後淨額歸零）。
     */
    static long yearNetIncome(Connection conn, int year) throws SQLException {
        String start = String.format("%04d-01-01", year);
        String end = String.format("%04d-12-31", year);
        return periodNetIncomeExcludingClosing(conn, start, end);
    }

    /**
     * 指定期間的損益淨額（分），排除年結／反結傳票。
     * start／end 可為 null（不限下界／上界）；日期以 voucher_date 比較。
     */
    static long periodNetIncomeExcludingClosing(Connection conn, String start, String end) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "SELECT a.type, COALESCE(SUM(e.debit_minor),0) d, COALESCE(SUM(e.credit_minor),0) c "
                + "FROM voucher_entries e JOIN vouchers v ON v.id=e.voucher_id "
                + "JOIN accounts a ON a.id=e.account_id "
                + "WHERE v.status='POSTED' AND a.type IN ('REVENUE','EXPENSE')");
        sql.append(nonClosingVoucherFilter(conn, "v"));
        List<String> params = new ArrayList<>();
        if (start != null && !start.isBlank()) { sql.append(" AND v.voucher_date >= ?"); params.add(start.trim()); }
        if (end != null && !end.isBlank()) { sql.append(" AND v.voucher_date <= ?"); params.add(end.trim()); }
        sql.append(" GROUP BY a.type");
        long rev = 0, exp = 0;
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) ps.setString(i + 1, params.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if ("REVENUE".equalsIgnoreCase(rs.getString(1))) rev += rs.getLong(3) - rs.getLong(2);
                    else exp += rs.getLong(2) - rs.getLong(3);
                }
            }
        }
        return rev - exp;
    }

    /**
     * 年結傳票轉入保留盈餘的金額（分）：該年度 YEAR_END_CLOSE 傳票在 3301 科目的
     * 貸方淨額（通常等於該年度淨利；虧損時為負值）。供權益變動表與勾稽服務使用。
     * 無 voucher_type 欄位或無結帳紀錄時回傳 0。
     */
    public long closingTransferToRetained(int year) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return closingTransferToRetained(conn, year);
        }
    }

    static long closingTransferToRetained(Connection conn, int year) throws SQLException {
        if (!hasVoucherTypeColumn(conn)) {
            return 0L;
        }
        String sql =
                "SELECT COALESCE(SUM(e.credit_minor - e.debit_minor), 0) "
                + "FROM voucher_entries e JOIN vouchers v ON v.id = e.voucher_id "
                + "JOIN accounts a ON a.id = e.account_id "
                + "WHERE v.status = 'POSTED' AND v.voucher_type = 'YEAR_END_CLOSE' "
                + "AND v.closing_year = ? AND a.code = '3301'";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, year);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            // 舊庫可能無 closing_year 欄位：退回日期區間判定
            return closingTransferInRange(conn,
                    String.format("%04d-01-01", year), String.format("%04d-12-31", year));
        }
    }

    /** 指定日期區間內，年結傳票轉入 3301 的貸方淨額（分）。 */
    static long closingTransferInRange(Connection conn, String start, String end) throws SQLException {
        if (!hasVoucherTypeColumn(conn)) {
            return 0L;
        }
        StringBuilder sql = new StringBuilder(
                "SELECT COALESCE(SUM(e.credit_minor - e.debit_minor), 0) "
                + "FROM voucher_entries e JOIN vouchers v ON v.id = e.voucher_id "
                + "JOIN accounts a ON a.id = e.account_id "
                + "WHERE v.status = 'POSTED' AND v.voucher_type = 'YEAR_END_CLOSE' AND a.code = '3301'");
        List<String> params = new ArrayList<>();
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
     * 科目流動／非流動分類。優先採用 accounts.classification 欄位值
     *（CURRENT／NON_CURRENT）；欄位缺失或為空時依代號區間推斷；
     * 權益／損益類回傳 "OTHER"（不分類）。
     */
    public static String classifyAccount(String code, String storedClassification) {
        if (storedClassification != null && !storedClassification.isBlank()) {
            String v = storedClassification.trim().toUpperCase();
            if ("CURRENT".equals(v) || "NON_CURRENT".equals(v)) {
                return v;
            }
        }
        if (code == null) {
            return "OTHER";
        }
        if (code.startsWith("11") || code.startsWith("12")) return "CURRENT";
        if (code.startsWith("14") || code.startsWith("15")
                || code.startsWith("16") || code.startsWith("17") || code.startsWith("18")) return "NON_CURRENT";
        if (code.startsWith("21")) return "CURRENT";
        if (code.startsWith("22") || code.startsWith("23") || code.startsWith("25")) return "NON_CURRENT";
        return "OTHER";
    }

    /**
     * 流動與非流動分類標準揭露預設文字（P1-03）。
     *
     * <p>文字內容以程式現有規則為準（{@link #classifyAccount}），未發明新規則：
     * 優先依 {@code accounts.classification} 欄位（CURRENT 為流動、NON_CURRENT 為
     * 非流動）；欄位缺失或為空時依代號區間推斷——11xx／12xx 為流動資產，
     * 14xx／15xx／16xx／17xx／18xx 為非流動資產，21xx 為流動負債，
     * 22xx／23xx／25xx 為非流動負債；其餘科目（含權益與損益類）不分類。
     * 當年度 report_notes 有人工登錄的 CLASSIFICATION_STANDARD 時，
     * 匯出改用該人工文字（見 {@code ReportNoteService#getClassificationDisclosure}）。</p>
     */
    public static String defaultClassificationStandardText() {
        return "流動與非流動分類標準：優先依會計科目檔 classification 欄位"
                + "（CURRENT 為流動、NON_CURRENT 為非流動）；欄位缺失或為空時，"
                + "依科目代號區間推斷：11xx、12xx 為流動資產，14xx、15xx、16xx、17xx、18xx"
                + " 為非流動資產，21xx 為流動負債，22xx、23xx、25xx 為非流動負債；"
                + "其餘科目（含權益與損益類）不分類。";
    }
}
