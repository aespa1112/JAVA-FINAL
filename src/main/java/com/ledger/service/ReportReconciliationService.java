package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.exception.BusinessException;
import com.ledger.model.FinancialStatementItem;
import com.ledger.model.GeneralLedgerItem;
import com.ledger.model.TrialBalanceItem;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 報表自動勾稽，含試算表與總分類帳逐科目核對。
 */
public class ReportReconciliationService {

    public enum CheckStatus {
        PASSED,
        FAILED,
        NOT_CHECKED
    }

    public record CheckResult(
            String name,
            boolean passed,
            String detail,
            long leftMinor,
            long rightMinor,
            CheckStatus status
    ) {
        public CheckResult(String name, boolean passed, String detail, long leftMinor, long rightMinor) {
            this(name, passed, detail, leftMinor, rightMinor, passed ? CheckStatus.PASSED : CheckStatus.FAILED);
        }
    }

    public record AccountMatch(
            String accountCode,
            String accountName,
            long tbDebitMinor,
            long tbCreditMinor,
            long glDebitMinor,
            long glCreditMinor,
            boolean matched
    ) {
        public String detail() {
            return String.format("TB借=%d/貸=%d  GL借=%d/貸=%d",
                    tbDebitMinor, tbCreditMinor, glDebitMinor, glCreditMinor);
        }
    }

    private final ReportService reportService;

    public ReportReconciliationService() {
        this(new ReportService());
    }

    public ReportReconciliationService(ReportService reportService) {
        this.reportService = reportService;
    }

    public List<CheckResult> reconcile(String startDate, String endDate) {
        List<CheckResult> results = new ArrayList<>();

        List<TrialBalanceItem> tb = reportService.getTrialBalance(startDate, endDate);
        long tbDr = 0, tbCr = 0;
        for (TrialBalanceItem i : tb) {
            tbDr += i.totalDebitMinor();
            tbCr += i.totalCreditMinor();
        }
        results.add(new CheckResult("試算表借貸平衡", tbDr == tbCr,
                String.format("借方=%d 分, 貸方=%d 分", tbDr, tbCr), tbDr, tbCr));

        List<FinancialStatementItem> bs = reportService.getBalanceSheet(endDate);
        long assets = 0, liabEq = 0;
        for (FinancialStatementItem i : bs) {
            if ("TOTAL_ASSET".equals(i.code())) assets = i.amountMinor();
            if ("TOTAL_LIAB_EQUITY".equals(i.code())) liabEq = i.amountMinor();
        }
        results.add(new CheckResult("資產=負債+權益", assets == liabEq,
                String.format("資產=%d, 負債及權益=%d", assets, liabEq), assets, liabEq));

        List<FinancialStatementItem> is = reportService.getIncomeStatement(startDate, endDate);
        long ni = 0;
        for (FinancialStatementItem i : is) {
            if (i.code() != null && (i.code().contains("NET") || "NET_INCOME".equals(i.code()))) {
                ni = i.amountMinor();
            }
            if (i.name() != null && i.name().contains("本期淨利")) ni = i.amountMinor();
        }
        long bsNi = 0;
        for (FinancialStatementItem i : bs) {
            if ("3302".equals(i.code())) bsNi = i.amountMinor();
        }
        // 年結後 3302 實際餘額為 0（淨利已轉入 3301），損益表淨利仍為當年度
        // 實際淨利；故以「3302 ＋ 年結轉入保留盈餘」作為比較基準，年結前轉入為 0。
        long closingTransfer = 0;
        if (endDate != null && !endDate.isBlank()) {
            try {
                int year = java.time.LocalDate.parse(endDate.trim()).getYear();
                closingTransfer = reportService.getClosingTransferToRetained(year);
            } catch (Exception ignored) {
                // 日期無法解析時退回舊比較基準
            }
        }
        long bsNiPlusTransfer = bsNi + closingTransfer;
        results.add(new CheckResult("損益淨利 vs 資負本期損益", ni == bsNiPlusTransfer,
                String.format("損益淨利=%d, 3302=%d, 年結轉入3301=%d", ni, bsNi, closingTransfer), ni, bsNiPlusTransfer));

        List<AccountMatch> matches = reconcileTrialBalanceVsGeneralLedger(startDate, endDate);
        int fail = 0;
        StringBuilder failDetail = new StringBuilder();
        for (AccountMatch m : matches) {
            if (!m.matched()) {
                fail++;
                if (failDetail.length() < 500) {
                    failDetail.append(m.accountCode()).append(' ').append(m.detail()).append("; ");
                }
            }
        }
        results.add(new CheckResult(
                "試算表 vs 總分類帳（逐科目）",
                fail == 0,
                fail == 0
                        ? String.format("全部 %d 個有發生額科目一致", matches.size())
                        : String.format("%d 科不一致: %s", fail, failDetail),
                matches.size() - fail,
                fail
        ));

        
        // 現金流量表期末現金 vs 帳列現金及約當現金勾稽（不固定回傳 true）
        try {
            if (startDate == null || endDate == null || startDate.isBlank() || endDate.isBlank()) {
                results.add(new CheckResult(
                        "現金流量表期末現金 vs 帳列現金及約當現金",
                        false,
                        "未指定起訖日期，未執行現金流量核對",
                        0,
                        0,
                        CheckStatus.NOT_CHECKED
                ));
            } else {
                java.time.LocalDate.parse(startDate.trim());
                java.time.LocalDate.parse(endDate.trim());

                List<FinancialStatementItem> cf = reportService.getCashFlow(startDate, endDate);
                Long endCash = null;
                Long actualCash = null;
                for (FinancialStatementItem item : cf) {
                    if ("END_CASH".equals(item.code())) {
                        endCash = item.amountMinor();
                    } else if ("ACTUAL_CASH".equals(item.code())) {
                        actualCash = item.amountMinor();
                    }
                }
                if (endCash != null && actualCash != null) {
                    boolean match = endCash.equals(actualCash);
                    results.add(new CheckResult(
                            "現金流量表期末現金 vs 帳列現金及約當現金",
                            match,
                            match
                                    ? String.format("現金流量表期末現金 (%d 分) 與帳列現金及約當現金 (%d 分) 一致", endCash, actualCash)
                                    : String.format("現金流量表期末現金 (%d 分) 與帳列現金及約當現金 (%d 分) 不一致，差額=%d 分", endCash, actualCash, endCash - actualCash),
                            endCash,
                            actualCash,
                            match ? CheckStatus.PASSED : CheckStatus.FAILED
                    ));

                    // P9：資產負債表期末現金 vs 現金流量表帳列現金（port 自 r13）
                    long bsCash = 0;
                    for (FinancialStatementItem item : bs) {
                        if (com.ledger.dao.ReportDaoExtra.classifyAccount(item.code(), item.name(), "ASSET")
                                == com.ledger.dao.ReportDaoExtra.CashFlowCategory.CASH) {
                            bsCash += item.amountMinor();
                        }
                    }
                    boolean bsCfMatch = (bsCash == actualCash);
                    results.add(new CheckResult(
                            "資產負債表期末現金 vs 現金流量表帳列現金",
                            bsCfMatch,
                            bsCfMatch
                                    ? String.format("資負現金 (%d 分) 與現金流量表帳列現金 (%d 分) 一致", bsCash, actualCash)
                                    : String.format("資負現金 (%d 分) 與現金流量表帳列現金 (%d 分) 不一致，差額=%d 分", bsCash, actualCash, bsCash - actualCash),
                            bsCash,
                            actualCash,
                            bsCfMatch ? CheckStatus.PASSED : CheckStatus.FAILED
                    ));
                } else {
                    results.add(new CheckResult(
                            "現金流量表期末現金 vs 帳列現金及約當現金",
                            false,
                            "現金流量表未產生期末現金資訊",
                            0,
                            0,
                            CheckStatus.NOT_CHECKED
                    ));
                }
            }
        } catch (Exception e) {
            results.add(new CheckResult(
                    "現金流量表期末現金 vs 帳列現金及約當現金",
                    false,
                    "現金流量表計算異常: " + e.getMessage(),
                    0,
                    0,
                    CheckStatus.NOT_CHECKED
            ));
        }

        return results;
    }

    public List<AccountMatch> reconcileTrialBalanceVsGeneralLedger(String startDate, String endDate) {
        List<TrialBalanceItem> tb = reportService.getTrialBalance(startDate, endDate);
        Map<String, Long> codeToId = loadAccountIds();
        List<AccountMatch> list = new ArrayList<>();

        for (TrialBalanceItem item : tb) {
            if (item.totalDebitMinor() == 0 && item.totalCreditMinor() == 0) {
                continue;
            }
            Long accountId = codeToId.get(item.accountCode());
            if (accountId == null) {
                list.add(new AccountMatch(item.accountCode(), item.accountName(),
                        item.totalDebitMinor(), item.totalCreditMinor(), 0, 0, false));
                continue;
            }
            List<GeneralLedgerItem> gl = reportService.getGeneralLedger(accountId, startDate, endDate);
            long glDr = 0, glCr = 0;
            for (GeneralLedgerItem g : gl) {
                if (g.lineNo() == 0 || "—".equals(g.voucherNo()) || "期初餘額".equals(g.summary())) {
                    continue;
                }
                glDr += g.debitMinor();
                glCr += g.creditMinor();
            }
            boolean ok = glDr == item.totalDebitMinor() && glCr == item.totalCreditMinor();
            list.add(new AccountMatch(
                    item.accountCode(),
                    item.accountName(),
                    item.totalDebitMinor(),
                    item.totalCreditMinor(),
                    glDr,
                    glCr,
                    ok
            ));
        }
        return list;
    }

    public void assertAllPass(String startDate, String endDate) {
        assertAllPass(reconcile(startDate, endDate));
    }

    public void assertAllPass(List<CheckResult> results) {
        List<String> fails = new ArrayList<>();
        List<String> notChecked = new ArrayList<>();

        for (CheckResult r : results) {
            if (r.status() == CheckStatus.FAILED || (!r.passed() && r.status() != CheckStatus.NOT_CHECKED)) {
                fails.add(r.name() + " -> " + r.detail());
            } else if (r.status() == CheckStatus.NOT_CHECKED) {
                notChecked.add(r.name() + " -> " + r.detail());
            }
        }

        if (!fails.isEmpty()) {
            throw new BusinessException("報表勾稽失敗（存在不符項目）: " + String.join("; ", fails));
        }
        if (!notChecked.isEmpty()) {
            throw new BusinessException("報表勾稽未完成（存在未檢查項目，不得宣稱全部通過）: " + String.join("; ", notChecked));
        }
    }

    public void assertTrialBalanceMatchesGeneralLedger(String startDate, String endDate) {
        List<AccountMatch> matches = reconcileTrialBalanceVsGeneralLedger(startDate, endDate);
        List<String> fails = new ArrayList<>();
        for (AccountMatch m : matches) {
            if (!m.matched()) {
                fails.add(m.accountCode() + " " + m.detail());
            }
        }
        if (!fails.isEmpty()) {
            throw new BusinessException("試算表與總分類帳不一致: " + String.join("; ", fails));
        }
    }

    private Map<String, Long> loadAccountIds() {
        Map<String, Long> map = new LinkedHashMap<>();
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement("SELECT code, id FROM accounts");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                map.put(rs.getString(1), rs.getLong(2));
            }
        } catch (SQLException e) {
            throw new BusinessException("載入科目對照失敗: " + e.getMessage(), e);
        }
        return map;
    }
}
