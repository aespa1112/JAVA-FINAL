package com.ledger.dao;

import com.ledger.config.DbManager;
import com.ledger.model.FinancialStatementItem;
import java.sql.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 補充報表：權益變動表、現金流量表（完整間接法，port 自 r10–r13 鏈，依 main 科目表調整）。
 *
 * <p>涵蓋：營業活動（本期淨利、折舊／攤銷／呆帳加回、處分損益調整、營運資金變動）、
 * 投資活動（依交易現金流辨識不動產廠房設備 14xx 及無形資產 17xx 價款，排除累計折舊／攤銷
 * 與非現金交易）、籌資活動（借款 21xx／22xx、股本 31xx、資本公積 32xx、保留盈餘 3301／3302）、
 * 非現金投資及籌資活動揭露（NON_CASH）。</p>
 *
 * <p>與 r13 的差異（main 科目表）：折舊費用 5208、攤銷費用 5211（5209 在 main 為所得稅費用，
 * 不列入攤銷加回）；處分損益 7201／7202（非 4202／5302）；累計折舊 1511／1512、累計攤銷 1711；
 * 無形資產 1701（17xx 亦屬投資活動）；年結傳票排除改用
 * {@link ReportDao#nonClosingVoucherFilter}（main 的 vouchers 表無 voucher_type 欄位時
 * 該過濾為空字串，與 main 的 3301／3302 年結設計一致）。</p>
 */
public class ReportDaoExtra {

    public enum CashFlowCategory {
        CASH,
        OPERATING_WC,
        ACCUM_DEPR_AMORT,
        INVESTING,
        FINANCING,
        OCI,
        DEPR_AMORT_EXPENSE,
        BAD_DEBT_EXPENSE,
        DISPOSAL_GAIN_LOSS,
        REVENUE,
        EXPENSE
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, CashFlowCategory> CUSTOM_CLASSIFICATIONS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 註冊可設定的會計科目現金流量分類覆寫規則。
     */
    public static void registerAccountClassification(String accountCode, CashFlowCategory category) {
        if (accountCode == null || accountCode.isBlank() || category == null) {
            throw new IllegalArgumentException("科目代碼與現金流量分類不可為空");
        }
        CUSTOM_CLASSIFICATIONS.put(accountCode.trim(), category);
    }

    /**
     * 清除所有自訂現金流量分類覆寫規則。
     */
    public static void clearCustomClassifications() {
        CUSTOM_CLASSIFICATIONS.clear();
    }

    public static CashFlowCategory classifyAccount(String code, String type) {
        return classifyAccount(code, null, type);
    }

    public static CashFlowCategory classifyAccount(String code, String name, String type) {
        if (code == null) return CashFlowCategory.OPERATING_WC;
        String c = code.trim();
        CashFlowCategory custom = CUSTOM_CLASSIFICATIONS.get(c);
        if (custom != null) {
            return custom;
        }
        String n = name != null ? name.trim() : "";
        if (c.startsWith("110") || c.startsWith("111")
                || ("ASSET".equalsIgnoreCase(type) && (n.contains("現金") || n.contains("銀行存款") || n.contains("零用金") || n.contains("約當現金")))) {
            return CashFlowCategory.CASH;
        }
        // 累計折舊（main：1511／1512；r13：1402）與累計攤銷（main：1711；r13：1502）為資產減項評價科目，不得併入投資活動現金流
        if ("1402".equals(c) || "1502".equals(c) || "1511".equals(c) || "1512".equals(c) || "1711".equals(c)
                || ("ASSET".equalsIgnoreCase(type) && (n.contains("累計折舊") || n.contains("累計攤銷")))) {
            return CashFlowCategory.ACCUM_DEPR_AMORT;
        }
        if ("5208".equals(c) || "5211".equals(c)) {
            return CashFlowCategory.DEPR_AMORT_EXPENSE;
        }
        if ("5210".equals(c)) {
            return CashFlowCategory.BAD_DEBT_EXPENSE;
        }
        // 處分損益（main：7201／7202；r13：4202／5302）
        if ("4202".equals(c) || "5302".equals(c) || "7201".equals(c) || "7202".equals(c)) {
            return CashFlowCategory.DISPOSAL_GAIN_LOSS;
        }
        if ("REVENUE".equalsIgnoreCase(type)) {
            return CashFlowCategory.REVENUE;
        }
        if ("EXPENSE".equalsIgnoreCase(type)) {
            return CashFlowCategory.EXPENSE;
        }
        if (c.startsWith("14") || c.startsWith("15") || c.startsWith("17")) {
            return CashFlowCategory.INVESTING;
        }
        // 其他綜合損益 34xx（EQUITY）：不歸籌資，單獨分類揭露（G1）。
        // 有現金對價者列「其他綜合損益相關之現金變動」，不扭曲營業／投資／籌資三類；
        // 無現金者列非現金 OCI 變動揭露。現金勾稽由 OCI 現金變動併入淨變動維持。
        if (c.startsWith(OCI_CODE_PREFIX) && "EQUITY".equalsIgnoreCase(type)) {
            return CashFlowCategory.OCI;
        }
        if ("2101".equals(c) || c.startsWith("22") || c.startsWith("31") || c.startsWith("32")
                || "3301".equals(c) || "3302".equals(c) || "EQUITY".equalsIgnoreCase(type)) {
            return CashFlowCategory.FINANCING;
        }
        return CashFlowCategory.OPERATING_WC;
    }

    /**
     * 依完整科目表動態解析所有啟用中之「現金及約當現金」科目代碼（不再僅硬編碼 1101/1102）。
     */
    public static Set<String> resolveCashAccountCodes(Connection conn) throws SQLException {
        Set<String> codes = new LinkedHashSet<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT code, name, type FROM accounts WHERE enabled = 1")) {
            while (rs.next()) {
                String code = rs.getString(1);
                String name = rs.getString(2);
                String type = rs.getString(3);
                if (classifyAccount(code, name, type) == CashFlowCategory.CASH) {
                    codes.add(code);
                }
            }
        }
        if (codes.isEmpty()) {
            codes.add("1101");
            codes.add("1102");
        }
        return codes;
    }

    private record EntryRow(String code, String name, String type, long debitMinor, long creditMinor) {}

    public List<FinancialStatementItem> getEquityChanges(String startDate, String endDate) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return getEquityChanges(conn, startDate, endDate);
        }
    }

    /**
     * 其他綜合損益（OCI）科目：代號 34xx、type EQUITY（schema v9 種入
     * 3401 未實現評價損益、3402 國外營運機構財務報表換算之兌換差額、
     * 3403 確定福利計畫再衡量數；未來新增 34xx 權益科目亦自動納入）。
     * OCI 以「期間內 34xx 科目貸方淨額變動（貸－借）」計；年結傳票
     * 不觸及 34xx（結帳只結轉收入／費用科目，見 ClosingEntryGenerator），
     * 此處仍排除年結／反結傳票，與本期淨利口徑一致。
     */
    public static final String OCI_CODE_PREFIX = "34";

    /** 本期其他綜合損益（分）：期間內 34xx 權益科目貸方淨額變動合計。 */
    public long ociChange(String startDate, String endDate) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return ociChange(conn, startDate, endDate);
        }
    }

    public long ociChange(Connection conn, String startDate, String endDate) throws SQLException {
        long total = 0;
        for (FinancialStatementItem d : getOciDetails(conn, startDate, endDate)) {
            total += d.amountMinor();
        }
        return total;
    }

    /**
     * 本期其他綜合損益明細（分）：逐一列示有變動的 34xx 科目
     *（貸方淨額變動；無變動科目不列示）。section 為「其他綜合損益」。
     */
    public List<FinancialStatementItem> getOciDetails(String startDate, String endDate) throws SQLException {
        try (Connection conn = DbManager.get()) {
            return getOciDetails(conn, startDate, endDate);
        }
    }

    public List<FinancialStatementItem> getOciDetails(Connection conn, String startDate, String endDate) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "SELECT a.code, a.name, COALESCE(SUM(ve.credit_minor - ve.debit_minor), 0) AS oci "
                + "FROM accounts a LEFT JOIN ( "
                + "    SELECT e.account_id, e.debit_minor, e.credit_minor "
                + "    FROM voucher_entries e "
                + "    JOIN vouchers v ON v.id = e.voucher_id "
                + "    WHERE v.status = 'POSTED' ");
        sql.append(ReportDao.nonClosingVoucherFilter(conn, "v"));
        List<String> params = new ArrayList<>();
        if (startDate != null && !startDate.isBlank()) { sql.append(" AND v.voucher_date >= ?"); params.add(startDate.trim()); }
        if (endDate != null && !endDate.isBlank()) { sql.append(" AND v.voucher_date <= ?"); params.add(endDate.trim()); }
        sql.append(") ve ON a.id = ve.account_id "
                + "WHERE a.code LIKE '34%' AND a.type = 'EQUITY' "
                + "GROUP BY a.id ORDER BY a.code");
        List<FinancialStatementItem> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) ps.setString(i + 1, params.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long amount = rs.getLong("oci");
                    if (amount != 0) {
                        list.add(new FinancialStatementItem("其他綜合損益",
                                rs.getString("code"), rs.getString("name"), amount));
                    }
                }
            }
        }
        return list;
    }

    /**
     * 權益變動表（EAS 格式）。
     *
     * <p>勾稽式：期末權益 = 期初權益 ＋ 本期淨利 ＋ 股本變動 ＋ 資本公積變動
     * ＋ 保留盈餘其他增加 － 股利分配 ＋ 其他綜合損益。
     * 「本期淨利結轉保留盈餘（結帳轉入）」僅為資訊列：結帳傳票把淨利轉入
     * 3301，若同時計入淨利與結轉將重複加計，故不列入加總。
     * 股利分配：本系統種子科目表無專用股利科目，直接借記 3301 者視為分配
     *（借方合計以負值列示）；其餘直接貸記 3301 者列入「保留盈餘其他增加」。
     * 其他綜合損益：期間內 34xx 科目貸方淨額變動合計（見 {@link #ociChange}），
     * 並逐科目列示明細；34xx 為權益科目，年結不結轉，餘額累積於 34xx，
     * 期初權益（{@code equityBalanceBefore} 含 EQUITY 全體）與期末權益勾稽一致。</p>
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
        long oci = ociChange(conn, startDate, endDate); // 34xx 科目期間貸方淨額變動合計
        long closingTransfer = ReportDao.closingTransferInRange(conn, startDate, endDate);

        long endEquity = beginEquity + periodNetIncome + capitalInject + capitalSurplus
                + retainedOtherIncrease + dividends + oci;

        list.add(new FinancialStatementItem("權益變動", "BEG", "期初權益餘額", beginEquity));
        list.add(new FinancialStatementItem("權益變動", "NI", "本期淨利（損）", periodNetIncome));
        list.add(new FinancialStatementItem("權益變動", "3101", "普通股股本變動", capitalInject));
        list.add(new FinancialStatementItem("權益變動", "3201", "資本公積變動", capitalSurplus));
        list.add(new FinancialStatementItem("權益變動", "3301_INC", "保留盈餘其他增加", retainedOtherIncrease));
        list.add(new FinancialStatementItem("權益變動", "DIVIDENDS", "股利分配", dividends));
        for (FinancialStatementItem detail : getOciDetails(conn, startDate, endDate)) {
            list.add(detail);
        }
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
     * 現金流量表（完整間接法，port 自 r13 之傳票層級引擎，依 main 科目表調整）。
     *
     * <p>逐張傳票分類：情況 A 購置長期資產（含全額付現、全額賒購、部分現金＋部分賒購混合交易；
     * 未付部分列入非現金投資及籌資活動，嗣後付款時由營運資金轉回投資現金流）、情況 B
     * 處分長期資產（含全額收現、應收款未收現、部分收現及累計折舊／處分損益沖轉）、
     * 情況 C 其餘（純折舊提列、非現金籌資、分期償付設備款、收回處分應收款或一般營運／籌資）。
     * 年結／反結傳票以 {@link ReportDao#nonClosingVoucherFilter} 排除，年結前後淨利一致。</p>
     */
    public List<FinancialStatementItem> getCashFlow(Connection conn, String startDate, String endDate) throws SQLException {
        Map<Long, List<EntryRow>> vouchers = new LinkedHashMap<>();
        StringBuilder sql = new StringBuilder(
                "SELECT v.id, a.code, a.name, a.type, e.debit_minor, e.credit_minor " +
                "FROM voucher_entries e " +
                "JOIN vouchers v ON v.id = e.voucher_id " +
                "JOIN accounts a ON a.id = e.account_id " +
                "WHERE v.status = 'POSTED' "
        );
        sql.append(ReportDao.nonClosingVoucherFilter(conn, "v"));
        List<String> params = new ArrayList<>();
        if (startDate != null && !startDate.isBlank()) {
            sql.append(" AND v.voucher_date >= ?");
            params.add(startDate.trim());
        }
        if (endDate != null && !endDate.isBlank()) {
            sql.append(" AND v.voucher_date <= ?");
            params.add(endDate.trim());
        }
        sql.append(" ORDER BY v.voucher_date, v.id, e.line_no");

        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setString(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long vid = rs.getLong(1);
                    vouchers.computeIfAbsent(vid, k -> new ArrayList<>())
                            .add(new EntryRow(rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5), rs.getLong(6)));
                }
            }
        }

        long revNet = 0;
        long expNet = 0;
        long depr = 0;
        long amort = 0;
        long badDebt = 0;
        long disposalGain = 0;
        long disposalLoss = 0;
        long wcNet = 0;
        long invCashNet = 0;
        long finCashNet = 0;
        long ociCashNet = 0;
        long ociNonCashNet = 0;
        long nonCashInvFinTotal = 0;

        Map<String, Long> unpaidInvestingPayables = new HashMap<>();
        Map<String, Long> uncollectedInvestingReceivables = new HashMap<>();

        for (List<EntryRow> rows : vouchers.values()) {
            boolean hasCash = false;
            boolean hasDeprOrAmort = false;
            boolean hasDisposal = false;
            boolean touchesInvesting = false;
            boolean touchesFinancing = false;
            boolean touchesOci = false;
            long ociDr = 0;
            long ociCr = 0;
            long voucherCashDrMinusCr = 0;
            long invDrMinusCr = 0;
            long invCrMinusDrTotal = 0;
            long disposalGainLossCrMinusDr = 0;
            long financingDr = 0;
            long financingCr = 0;

            for (EntryRow r : rows) {
                CashFlowCategory cat = classifyAccount(r.code(), r.name(), r.type());
                long crMinusDr = r.creditMinor() - r.debitMinor();
                long drMinusCr = r.debitMinor() - r.creditMinor();
                switch (cat) {
                    case CASH -> {
                        hasCash = true;
                        voucherCashDrMinusCr += drMinusCr;
                    }
                    case DEPR_AMORT_EXPENSE, BAD_DEBT_EXPENSE -> hasDeprOrAmort = true;
                    case DISPOSAL_GAIN_LOSS -> {
                        hasDisposal = true;
                        disposalGainLossCrMinusDr += crMinusDr;
                    }
                    case INVESTING -> {
                        touchesInvesting = true;
                        invDrMinusCr += drMinusCr;
                        invCrMinusDrTotal += crMinusDr;
                    }
                    case ACCUM_DEPR_AMORT -> invCrMinusDrTotal += crMinusDr;
                    case FINANCING -> {
                        touchesFinancing = true;
                        financingDr += r.debitMinor();
                        financingCr += r.creditMinor();
                    }
                    case OCI -> {
                        touchesOci = true;
                        ociDr += r.debitMinor();
                        ociCr += r.creditMinor();
                    }
                    default -> {
                        // Checked in second pass
                    }
                }
            }

            // 情況 A：購置長期資產（含全額付現、全額賒購、及「部分現金＋部分賒購/負債」混合交易）
            if (touchesInvesting && invDrMinusCr > 0 && !hasDisposal) {
                long cashPaidForInv = hasCash ? Math.min(invDrMinusCr, Math.max(0L, -voucherCashDrMinusCr)) : 0L;
                long nonCashInv = invDrMinusCr - cashPaidForInv;
                invCashNet -= cashPaidForInv;
                nonCashInvFinTotal += nonCashInv;

                long remainingNonCashToMatch = nonCashInv;
                for (EntryRow r : rows) {
                    CashFlowCategory cat = classifyAccount(r.code(), r.name(), r.type());
                    long crMinusDr = r.creditMinor() - r.debitMinor();
                    long drMinusCr = r.debitMinor() - r.creditMinor();
                    switch (cat) {
                        case REVENUE -> revNet += crMinusDr;
                        case EXPENSE -> expNet += drMinusCr;
                        case DEPR_AMORT_EXPENSE -> {
                            expNet += drMinusCr;
                            if ("5208".equals(r.code())) depr += drMinusCr;
                            else amort += drMinusCr;
                        }
                        case BAD_DEBT_EXPENSE -> {
                            expNet += drMinusCr;
                            badDebt += drMinusCr;
                        }
                        case OPERATING_WC -> {
                            if (crMinusDr > 0 && remainingNonCashToMatch > 0) {
                                long absorbed = Math.min(crMinusDr, remainingNonCashToMatch);
                                unpaidInvestingPayables.merge(r.code(), absorbed, Long::sum);
                                remainingNonCashToMatch -= absorbed;
                                wcNet += (crMinusDr - absorbed);
                            } else {
                                wcNet += crMinusDr;
                            }
                        }
                        case FINANCING -> {
                            if (crMinusDr > 0 && remainingNonCashToMatch > 0) {
                                long absorbed = Math.min(crMinusDr, remainingNonCashToMatch);
                                remainingNonCashToMatch -= absorbed;
                                finCashNet += (crMinusDr - absorbed);
                            } else {
                                finCashNet += crMinusDr;
                            }
                        }
                        case OCI -> {
                            if (crMinusDr > 0 && remainingNonCashToMatch > 0) {
                                long absorbed = Math.min(crMinusDr, remainingNonCashToMatch);
                                remainingNonCashToMatch -= absorbed;
                                ociNonCashNet += absorbed;
                                long excess = crMinusDr - absorbed;
                                if (hasCash) ociCashNet += excess; else ociNonCashNet += excess;
                            } else if (hasCash) {
                                ociCashNet += crMinusDr;
                            } else {
                                ociNonCashNet += crMinusDr;
                            }
                        }
                        case CASH, INVESTING, ACCUM_DEPR_AMORT, DISPOSAL_GAIN_LOSS -> {
                            // Handled above
                        }
                    }
                }
                continue;
            }

            // 情況 B：處分長期資產（含全額收現、應收款尚未收現、部分收現及累計折舊／處分損益沖轉）
            if (hasDisposal || (touchesInvesting && invDrMinusCr < 0)) {
                long totalProceeds = invCrMinusDrTotal + disposalGainLossCrMinusDr;
                long cashReceivedFromDisp = hasCash
                        ? Math.min(Math.max(0L, totalProceeds), Math.max(0L, voucherCashDrMinusCr))
                        : 0L;
                long nonCashDisp = Math.max(0L, totalProceeds - cashReceivedFromDisp);
                invCashNet += cashReceivedFromDisp;
                nonCashInvFinTotal += nonCashDisp;

                long remainingReceivableToMatch = nonCashDisp;
                for (EntryRow r : rows) {
                    CashFlowCategory cat = classifyAccount(r.code(), r.name(), r.type());
                    long crMinusDr = r.creditMinor() - r.debitMinor();
                    long drMinusCr = r.debitMinor() - r.creditMinor();
                    switch (cat) {
                        case REVENUE -> revNet += crMinusDr;
                        case EXPENSE -> expNet += drMinusCr;
                        case DEPR_AMORT_EXPENSE -> {
                            expNet += drMinusCr;
                            if ("5208".equals(r.code())) depr += drMinusCr;
                            else amort += drMinusCr;
                        }
                        case BAD_DEBT_EXPENSE -> {
                            expNet += drMinusCr;
                            badDebt += drMinusCr;
                        }
                        case DISPOSAL_GAIN_LOSS -> {
                            if (crMinusDr >= 0) {
                                revNet += crMinusDr;
                                disposalGain += crMinusDr;
                            } else {
                                expNet += -crMinusDr;
                                disposalLoss += -crMinusDr;
                            }
                        }
                        case OPERATING_WC -> {
                            if (drMinusCr > 0 && remainingReceivableToMatch > 0) {
                                long absorbed = Math.min(drMinusCr, remainingReceivableToMatch);
                                uncollectedInvestingReceivables.merge(r.code(), absorbed, Long::sum);
                                remainingReceivableToMatch -= absorbed;
                                wcNet += -(drMinusCr - absorbed);
                            } else {
                                wcNet += crMinusDr;
                            }
                        }
                        case FINANCING -> finCashNet += crMinusDr;
                        case OCI -> {
                            if (hasCash) ociCashNet += crMinusDr; else ociNonCashNet += crMinusDr;
                        }
                        case CASH, INVESTING, ACCUM_DEPR_AMORT -> {
                            // Handled above
                        }
                    }
                }
                continue;
            }

            // 情況 C：不含直接固定資產異動（純折舊提列、非現金籌資、分期償付設備款、收回處分應收款或一般營運／籌資）
            if (!hasCash && (touchesFinancing || touchesOci) && !hasDeprOrAmort) {
                nonCashInvFinTotal += Math.max(financingDr + ociDr, financingCr + ociCr);
                ociNonCashNet += ociCr - ociDr;
                continue;
            }

            for (EntryRow r : rows) {
                CashFlowCategory cat = classifyAccount(r.code(), r.name(), r.type());
                long crMinusDr = r.creditMinor() - r.debitMinor();
                long drMinusCr = r.debitMinor() - r.creditMinor();
                switch (cat) {
                    case CASH -> {
                        // Target reconciled item
                    }
                    case REVENUE -> revNet += crMinusDr;
                    case EXPENSE -> expNet += drMinusCr;
                    case DEPR_AMORT_EXPENSE -> {
                        expNet += drMinusCr;
                        if ("5208".equals(r.code())) depr += drMinusCr;
                        else amort += drMinusCr;
                    }
                    case BAD_DEBT_EXPENSE -> {
                        expNet += drMinusCr;
                        badDebt += drMinusCr;
                    }
                    case DISPOSAL_GAIN_LOSS -> {
                        if (crMinusDr >= 0) {
                            revNet += crMinusDr;
                            disposalGain += crMinusDr;
                        } else {
                            expNet += -crMinusDr;
                            disposalLoss += -crMinusDr;
                        }
                    }
                    case OPERATING_WC -> {
                        if (hasCash && drMinusCr > 0) {
                            long pending = unpaidInvestingPayables.getOrDefault(r.code(), 0L);
                            if (pending > 0) {
                                long matched = Math.min(drMinusCr, pending);
                                unpaidInvestingPayables.put(r.code(), Math.max(0L, pending - matched));
                                invCashNet -= matched;
                                long rem = drMinusCr - matched;
                                if (rem > 0) wcNet -= rem;
                                continue;
                            }
                        }
                        if (hasCash && crMinusDr > 0) {
                            long pendingRec = uncollectedInvestingReceivables.getOrDefault(r.code(), 0L);
                            if (pendingRec > 0) {
                                long matched = Math.min(crMinusDr, pendingRec);
                                uncollectedInvestingReceivables.put(r.code(), pendingRec - matched);
                                invCashNet += matched;
                                long rem = crMinusDr - matched;
                                if (rem > 0) wcNet += rem;
                                continue;
                            }
                        }
                        wcNet += crMinusDr;
                    }
                    case FINANCING -> {
                        if (hasCash) {
                            finCashNet += crMinusDr;
                        }
                    }
                    case OCI -> {
                        if (hasCash) ociCashNet += crMinusDr; else ociNonCashNet += crMinusDr;
                    }
                    case ACCUM_DEPR_AMORT, INVESTING -> {
                        // Pure depreciation contra-asset lines never affect cash flow
                    }
                }
            }
        }

        long ni = revNet - expNet;
        long deprAmort = depr + amort;
        long disposalAdj = disposalLoss - disposalGain;
        long nonCashAddBacks = deprAmort + badDebt;
        long operating = ni + deprAmort + badDebt + disposalAdj + wcNet;
        long investing = invCashNet;
        long financing = finCashNet;

        long netChange = operating + investing + financing + ociCashNet;
        long beginCash = cashBalanceBefore(conn, startDate);
        long endCash = beginCash + netChange;
        long actualEndCash = cashBalanceAsOf(conn, endDate);

        List<FinancialStatementItem> list = new ArrayList<>();
        list.add(new FinancialStatementItem("營業活動", "NI", "本期淨利（損）", ni));
        list.add(new FinancialStatementItem("營業活動", "DEP_ADD", "加回：折舊費用", depr));
        list.add(new FinancialStatementItem("營業活動", "AMORT_ADD", "加回：攤銷費用", amort));
        list.add(new FinancialStatementItem("營業活動", "BADDEBT_ADD", "加回：呆帳費用", badDebt));
        list.add(new FinancialStatementItem("營業活動", "NONCASH_ADD", "非現金項目加回合計", nonCashAddBacks));
        list.add(new FinancialStatementItem("營業活動", "DEPR_AMORT", "折舊及攤銷費用加回", deprAmort));
        list.add(new FinancialStatementItem("營業活動", "DISPOSAL_ADJ", "處分不動產廠房及設備（利益）損失調整", disposalAdj));
        list.add(new FinancialStatementItem("營業活動", "WC", "營運資金變動合計", wcNet));
        list.add(new FinancialStatementItem("營業活動", "CFO", "營業活動之淨現金流", operating));
        list.add(new FinancialStatementItem("投資活動", "CFI", "投資活動之淨現金流", investing));
        list.add(new FinancialStatementItem("籌資活動", "CFF", "籌資活動之淨現金流", financing));
        list.add(new FinancialStatementItem("其他綜合損益", "OCI_CASH",
                "其他綜合損益相關之現金變動（不列入營業／投資／籌資）", ociCashNet));
        list.add(new FinancialStatementItem("其他綜合損益", "OCI_NONCASH",
                "其他綜合損益非現金變動（揭露，不影響現金）", ociNonCashNet));
        list.add(new FinancialStatementItem("非現金交易", "NON_CASH", "不影響現金流量之投資及籌資活動", nonCashInvFinTotal));
        list.add(new FinancialStatementItem("合計", "NET", "本期現金增（減）淨額", netChange));
        list.add(new FinancialStatementItem("合計", "BEG_CASH", "期初現金及約當現金", beginCash));
        list.add(new FinancialStatementItem("合計", "END_CASH", "期末現金及約當現金（推算）", endCash));
        list.add(new FinancialStatementItem("合計", "ACTUAL_CASH", "期末現金及約當現金（帳列）", actualEndCash));
        return list;
    }

    /**
     * 檢查推算之期末現金是否與總帳帳列期末現金完全勾稽。
     */
    public static boolean isCashReconciled(List<FinancialStatementItem> cashFlowItems) {
        if (cashFlowItems == null || cashFlowItems.isEmpty()) return false;
        Long endCash = null;
        Long actualCash = null;
        for (FinancialStatementItem item : cashFlowItems) {
            if ("END_CASH".equals(item.code())) endCash = item.amountMinor();
            if ("ACTUAL_CASH".equals(item.code())) actualCash = item.amountMinor();
        }
        return endCash != null && endCash.equals(actualCash);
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
        return sumCashAccounts(conn, start, true);
    }

    private long cashBalanceAsOf(Connection conn, String asOf) throws SQLException {
        return sumCashAccounts(conn, asOf, false);
    }

    private long sumCashAccounts(Connection conn, String dateBound, boolean strictlyBefore) throws SQLException {
        Set<String> cashCodes = resolveCashAccountCodes(conn);
        String placeholders = String.join(",", java.util.Collections.nCopies(cashCodes.size(), "?"));
        StringBuilder sql = new StringBuilder(
                "SELECT COALESCE(SUM(e.debit_minor - e.credit_minor),0) " +
                "FROM voucher_entries e JOIN vouchers v ON v.id=e.voucher_id JOIN accounts a ON a.id=e.account_id " +
                "WHERE v.status='POSTED' AND a.code IN (" + placeholders + ")"
        );
        boolean hasDate = dateBound != null && !dateBound.isBlank();
        if (hasDate) {
            sql.append(strictlyBefore ? " AND v.voucher_date < ?" : " AND v.voucher_date <= ?");
        }
        try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int idx = 1;
            for (String code : cashCodes) {
                ps.setString(idx++, code);
            }
            if (hasDate) {
                ps.setString(idx, dateBound.trim());
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }
}
