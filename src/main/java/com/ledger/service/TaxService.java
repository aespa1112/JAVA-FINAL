package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AccountQueryService;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.FiscalPeriod;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.policy.TaxPolicy;
import com.ledger.util.MoneyUtil;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Optional;

/**
 * 台灣營業稅（加值型營業稅）服務。
 *
 * <p>法源：加值稅法（營業稅法）第 10 條，營業稅稅率 5%。
 * 本系統採「含稅價內含」制：對外報價／收款金額為含稅總額，入帳時必須拆分
 * 為未稅淨額與營業稅額，銷貨收入絕對不得以含稅總額入帳。</p>
 *
 * <p>拆分公式（四捨五入至元，HALF_UP，與 {@link MoneyUtil} 一致）由
 * {@link TaxPolicy} 承載，本服務僅委派計算：</p>
 * <pre>
 *   營業稅額 = 含稅總額 × 5 / 105（四捨五入至元）
 *   未稅淨額 = 含稅總額 − 營業稅額
 * </pre>
 * <p>先算稅額再倒推淨額，保證「淨額 + 稅額 = 含稅總額」分毫不差（以元計）。
 * 入帳時金額由 {@link MoneyUtil#toMinor} 轉為分（×100），帳上仍以分儲存。</p>
 *
 * <p>稅別（v6，{@link TaxPolicy.TaxCategory}）：應稅 5%、零稅率 0%、免稅、
 * 不可扣抵進項稅額（營業稅法第 19 條：交際應酬、職工福利、自用乘人小汽車等，
 * 進項稅額併入成本／費用，不得入 1142）。零稅率／免稅之銷貨、進貨皆不產生
 * 銷項／進項稅額；不可扣抵僅適用於進貨（銷貨使用時拋錯）。</p>
 *
 * <p>使用科目（皆為 v4 新增科目，見 schema.sql / MIGRATION-v4-tax-chart.sql）：</p>
 * <ul>
 *   <li>進項稅額 1142（資產，借方）— 可扣抵之進項營業稅</li>
 *   <li>銷項稅額 2126（負債，貸方）— 應納之銷項營業稅</li>
 *   <li>應付營業稅 2127（負債，貸方）— 申報後應納營業稅淨額（申報分錄用）</li>
 * </ul>
 *
 * <p>注意：本服務只處理「稅額拆分與分錄建立」，不處理 401 申報書填報、
 * 留抵稅額結轉與營業稅繳納分錄；申報與繳納分錄由會計師以 2127 科目
 * 另行建立（借：2126 銷項稅額／貸：1142 進項稅額、2127 應付營業稅；
 * 繳納時借：2127／貸：1102 銀行存款）。</p>
 */
public class TaxService {

    /** 營業稅稅率 5%（營業稅法第 10 條；值由 {@link TaxPolicy} 承載）。 */
    public static final BigDecimal VAT_RATE = TaxPolicy.VAT_RATE;
    /** 金額小數位數：元（值由 {@link TaxPolicy} 承載；入帳時再轉為分）。 */
    private static final int SCALE = TaxPolicy.SCALE;

    /** 預設銷貨收入科目。 */
    public static final String DEFAULT_REVENUE_CODE = "4101";
    /** 預設應收帳款科目。 */
    public static final String DEFAULT_RECEIVABLE_CODE = "1122";
    /** 預設應付帳款科目。 */
    public static final String DEFAULT_PAYABLE_CODE = "2122";
    /** 銷項稅額科目。 */
    public static final String OUTPUT_VAT_CODE = "2126";
    /** 進項稅額科目。 */
    public static final String INPUT_VAT_CODE = "1142";
    /** 應付營業稅科目（申報後淨應納稅額）。 */
    public static final String VAT_PAYABLE_CODE = "2127";

    private final AccountQueryService accountDao;
    private final FiscalPeriodDao periodDao;
    private final VoucherCommandService voucherService;
    /** 稅率版本查詢（依交易日取適用版本；查無時退回現行法定 5%）。 */
    private final TaxRateVersionService rateVersionService;

    public TaxService() {
        this(new AccountDao(), new FiscalPeriodDao(), new VoucherService());
    }

    public TaxService(AccountQueryService accountDao, FiscalPeriodDao periodDao, VoucherCommandService voucherService) {
        this(accountDao, periodDao, voucherService, new TaxRateVersionService());
    }

    public TaxService(AccountQueryService accountDao, FiscalPeriodDao periodDao,
                      VoucherCommandService voucherService, TaxRateVersionService rateVersionService) {
        this.accountDao = accountDao;
        this.periodDao = periodDao;
        this.voucherService = voucherService;
        this.rateVersionService = rateVersionService == null
                ? new TaxRateVersionService() : rateVersionService;
    }

    /** 含稅拆分結果：未稅淨額 + 營業稅額 = 含稅總額（分毫不差）。 */
    public record TaxSplit(BigDecimal grossAmount, BigDecimal netAmount, BigDecimal vatAmount) {
    }

    /**
     * 拆分銷貨含稅總額：未稅銷貨收入 + 銷項稅額（5%）。
     * 例：含稅 105,000 → 淨額 100,000、銷項稅額 5,000。
     */
    public TaxSplit splitSale(BigDecimal grossAmount) {
        return splitSale(grossAmount, TaxPolicy.TaxCategory.TAXABLE);
    }

    /** 依稅別拆分銷貨含稅總額（零稅率／免稅：稅額 0；不可扣抵不適用於銷貨）。 */
    public TaxSplit splitSale(BigDecimal grossAmount, TaxPolicy.TaxCategory category) {
        if (category == TaxPolicy.TaxCategory.NON_DEDUCTIBLE) {
            throw new BusinessException("銷貨不得使用「不可扣抵進項稅額」稅別（僅進貨適用）");
        }
        return split(grossAmount, category, "銷貨含稅金額");
    }

    /**
     * 依稅別與交易日期拆分銷貨含稅總額：營業稅率按交易日取適用版本
     *（tax_rate_versions 最近生效且生效日 ≤ 交易日者；查無時退回現行法定 5%）。
     */
    public TaxSplit splitSale(BigDecimal grossAmount, TaxPolicy.TaxCategory category, LocalDate transactionDate) {
        if (category == TaxPolicy.TaxCategory.NON_DEDUCTIBLE) {
            throw new BusinessException("銷貨不得使用「不可扣抵進項稅額」稅別（僅進貨適用）");
        }
        return split(grossAmount, category, "銷貨含稅金額", transactionDate);
    }

    /**
     * 拆分進貨含稅總額：未稅進貨成本 + 進項稅額（5%）。
     * 例：含稅 105,000 → 淨額 100,000、進項稅額 5,000。
     */
    public TaxSplit splitPurchase(BigDecimal grossAmount) {
        return splitPurchase(grossAmount, TaxPolicy.TaxCategory.TAXABLE);
    }

    /** 依稅別拆分進貨含稅總額（不可扣抵：稅額 0，進項稅額併入成本，見分錄方法）。 */
    public TaxSplit splitPurchase(BigDecimal grossAmount, TaxPolicy.TaxCategory category) {
        return split(grossAmount, category, "進貨含稅金額");
    }

    /**
     * 依稅別與交易日期拆分進貨含稅總額：營業稅率按交易日取適用版本
     *（tax_rate_versions 最近生效且生效日 ≤ 交易日者；查無時退回現行法定 5%）。
     */
    public TaxSplit splitPurchase(BigDecimal grossAmount, TaxPolicy.TaxCategory category, LocalDate transactionDate) {
        return split(grossAmount, category, "進貨含稅金額", transactionDate);
    }

    private TaxSplit split(BigDecimal grossAmount, TaxPolicy.TaxCategory category, String label) {
        if (grossAmount == null) {
            throw new BusinessException(label + "不可為空");
        }
        if (category == null) {
            throw new BusinessException("稅別不可為空");
        }
        BigDecimal gross = grossAmount.setScale(SCALE, RoundingMode.HALF_UP);
        if (gross.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(label + "必須大於零，實際為: " + grossAmount);
        }
        // 拆分計算委派 TaxPolicy（稅額 = 含稅總額 × 5 / 105，HALF_UP 至元；
        // 淨額 = 總額 − 稅額，保證加總無差；零稅率／免稅／不可扣抵稅額為 0）。
        TaxPolicy.Split s = TaxPolicy.DEFAULT.split(gross, category);
        return new TaxSplit(s.grossAmount(), s.netAmount(), s.vatAmount());
    }

    private TaxSplit split(BigDecimal grossAmount, TaxPolicy.TaxCategory category, String label,
                           LocalDate transactionDate) {
        if (transactionDate == null) {
            throw new BusinessException("交易日期不可為空");
        }
        if (grossAmount == null) {
            throw new BusinessException(label + "不可為空");
        }
        if (category == null) {
            throw new BusinessException("稅別不可為空");
        }
        BigDecimal gross = grossAmount.setScale(SCALE, RoundingMode.HALF_UP);
        if (gross.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(label + "必須大於零，實際為: " + grossAmount);
        }
        if (category != TaxPolicy.TaxCategory.TAXABLE) {
            // 零稅率／免稅／不可扣抵：稅額為 0，與稅率版本無關。
            return split(grossAmount, category, label);
        }
        // 應稅：按交易日取適用版本稅率（查無時退回現行法定 5%），再以該稅率拆分。
        BigDecimal rate = rateVersionService.vatRate(transactionDate);
        TaxPolicy policy = rate.compareTo(TaxPolicy.VAT_RATE) == 0
                ? TaxPolicy.DEFAULT : TaxPolicy.forRate(rate);
        TaxPolicy.Split s = policy.split(gross, category);
        return new TaxSplit(s.grossAmount(), s.netAmount(), s.vatAmount());
    }

    /** 依傳票日期字串取適用版本稅率的百分比標示（如 "5%"）；日期無法解析時用現行法定 5%。 */
    private String vatRateLabel(String voucherDate) {
        try {
            BigDecimal rate = rateVersionService.vatRate(LocalDate.parse(voucherDate));
            return rate.multiply(new BigDecimal("100")).stripTrailingZeros().toPlainString() + "%";
        } catch (RuntimeException e) {
            return "5%";
        }
    }

    /** 依傳票日期字串拆分（日期無法解析時退回不分日期的預設拆分，維持既有行為）。 */
    private TaxSplit splitByVoucherDate(BigDecimal grossAmount, TaxPolicy.TaxCategory category,
                                        String label, String voucherDate) {
        if (voucherDate == null) {
            return split(grossAmount, category, label);
        }
        try {
            return split(grossAmount, category, label, LocalDate.parse(voucherDate));
        } catch (DateTimeParseException e) {
            return split(grossAmount, category, label);
        }
    }

    /**
     * 建立含稅銷貨傳票（草稿，不自動過帳，維持制單／審核職責分離）。
     * 分錄：借：應收帳款（1122）含稅總額／貸：銷貨收入（4101）未稅淨額、
     * 銷項稅額（2126）5%。銷貨收入絕對不會以含稅總額入帳。
     *
     * @param voucherDate 傳票日期（YYYY-MM-DD）
     * @param summary     摘要
     * @param preparer    制單人（記帳員，如 Amy）
     * @param grossAmount 含稅銷貨總額（客戶實際應付金額）
     * @return 建立之草稿傳票（須再由會計師過帳）
     */
    public Voucher createTaxedSaleVoucher(String voucherDate, String summary, String preparer,
                                          BigDecimal grossAmount) {
        return createTaxedSaleVoucher(voucherDate, summary, preparer, grossAmount,
                DEFAULT_RECEIVABLE_CODE, DEFAULT_REVENUE_CODE);
    }

    public Voucher createTaxedSaleVoucher(String voucherDate, String summary, String preparer,
                                          BigDecimal grossAmount,
                                          String receivableCode, String revenueCode) {
        return createTaxedSaleVoucher(voucherDate, summary, preparer, grossAmount,
                receivableCode, revenueCode, TaxPolicy.TaxCategory.TAXABLE);
    }

    /**
     * 依稅別建立含稅銷貨傳票（草稿，不自動過帳，維持制單／審核職責分離）。
     * <ul>
     *   <li>應稅：借 應收帳款（含稅總額）／貸 銷貨收入（未稅淨額）、銷項稅額（2126）5%。</li>
     *   <li>零稅率／免稅：借 應收帳款（含稅總額）／貸 銷貨收入（含稅總額），不產生銷項稅額。</li>
     *   <li>不可扣抵：不適用於銷貨，拋錯。</li>
     * </ul>
     * 稅別寫入摘要以利稽核追溯。
     */
    public Voucher createTaxedSaleVoucher(String voucherDate, String summary, String preparer,
                                          BigDecimal grossAmount,
                                          String receivableCode, String revenueCode,
                                          TaxPolicy.TaxCategory category) {
        if (category == TaxPolicy.TaxCategory.NON_DEDUCTIBLE) {
            throw new BusinessException("銷貨不得使用「不可扣抵進項稅額」稅別（僅進貨適用）");
        }
        // 拆分按傳票日期取適用版本稅率（查無版本或日期無法解析時退回現行法定 5%）。
        TaxSplit split = splitByVoucherDate(grossAmount, category, "銷貨含稅金額", voucherDate);
        Account receivable = requireAccount(receivableCode);
        Account revenue = requireAccount(revenueCode);
        String taggedSummary = tagSummary(summary, category);
        if (category == TaxPolicy.TaxCategory.TAXABLE) {
            Account outputVat = requireAccount(OUTPUT_VAT_CODE);
            List<VoucherEntry> entries = List.of(
                    new VoucherEntry(1, receivable.id(), "應收帳款（含稅）",
                            split.grossAmount(), BigDecimal.ZERO),
                    new VoucherEntry(2, revenue.id(), "銷貨收入（未稅淨額）",
                            BigDecimal.ZERO, split.netAmount()),
                    new VoucherEntry(3, outputVat.id(), "銷項稅額 " + vatRateLabel(voucherDate),
                            BigDecimal.ZERO, split.vatAmount())
            );
            return voucherService.createDraft(voucherDate, taggedSummary, preparer, entries);
        }
        // 零稅率／免稅：無銷項稅額，收入即為含稅總額。
        List<VoucherEntry> entries = List.of(
                new VoucherEntry(1, receivable.id(), "應收帳款（含稅）",
                        split.grossAmount(), BigDecimal.ZERO),
                new VoucherEntry(2, revenue.id(), "銷貨收入（" + category.label() + "）",
                        BigDecimal.ZERO, split.netAmount())
        );
        return voucherService.createDraft(voucherDate, taggedSummary, preparer, entries);
    }

    /** 稅別標記：應稅不加註，其餘稅別於摘要末加註「（稅別）」以利稽核追溯。 */
    private static String tagSummary(String summary, TaxPolicy.TaxCategory category) {
        if (summary == null) {
            return "";
        }
        if (category == null || category == TaxPolicy.TaxCategory.TAXABLE) {
            return summary;
        }
        return summary + "（" + category.label() + "）";
    }

    /**
     * 建立含稅進貨傳票（草稿，不自動過帳）。
     * 分錄：借：進貨成本科目（未稅淨額）、進項稅額（1142）5%／
     * 貸：應付帳款（2122）含稅總額。
     *
     * @param costAccountCode 未稅成本入帳科目，如存貨 1201、銷貨成本 5101、
     *                        或 6xxx 製造成本科目
     */
    public Voucher createTaxedPurchaseVoucher(String voucherDate, String summary, String preparer,
                                              BigDecimal grossAmount, String costAccountCode) {
        return createTaxedPurchaseVoucher(voucherDate, summary, preparer, grossAmount,
                costAccountCode, DEFAULT_PAYABLE_CODE);
    }

    public Voucher createTaxedPurchaseVoucher(String voucherDate, String summary, String preparer,
                                              BigDecimal grossAmount,
                                              String costAccountCode, String payableCode) {
        return createTaxedPurchaseVoucher(voucherDate, summary, preparer, grossAmount,
                costAccountCode, payableCode, TaxPolicy.TaxCategory.TAXABLE);
    }

    /**
     * 依稅別建立含稅進貨傳票（草稿，不自動過帳）。
     * <ul>
     *   <li>應稅：借 進貨成本（未稅淨額）、進項稅額（1142）5%／貸 應付帳款（含稅總額）。</li>
     *   <li>零稅率／免稅：借 進貨成本（含稅總額）／貸 應付帳款（含稅總額），不產生進項稅額。</li>
     *   <li>不可扣抵（營業稅法第 19 條）：借 進貨成本（含稅總額，進項稅額併入成本，
     *       不入 1142）／貸 應付帳款（含稅總額）。</li>
     * </ul>
     * 稅別寫入摘要以利稽核追溯。
     */
    public Voucher createTaxedPurchaseVoucher(String voucherDate, String summary, String preparer,
                                              BigDecimal grossAmount,
                                              String costAccountCode, String payableCode,
                                              TaxPolicy.TaxCategory category) {
        // 拆分按傳票日期取適用版本稅率（查無版本或日期無法解析時退回現行法定 5%）。
        TaxSplit split = splitByVoucherDate(grossAmount, category, "進貨含稅金額", voucherDate);
        Account cost = requireAccount(costAccountCode);
        Account payable = requireAccount(payableCode);
        String taggedSummary = tagSummary(summary, category);
        if (category == TaxPolicy.TaxCategory.TAXABLE) {
            Account inputVat = requireAccount(INPUT_VAT_CODE);
            List<VoucherEntry> entries = List.of(
                    new VoucherEntry(1, cost.id(), "進貨成本（未稅淨額）",
                            split.netAmount(), BigDecimal.ZERO),
                    new VoucherEntry(2, inputVat.id(), "進項稅額 " + vatRateLabel(voucherDate),
                            split.vatAmount(), BigDecimal.ZERO),
                    new VoucherEntry(3, payable.id(), "應付帳款（含稅）",
                            BigDecimal.ZERO, split.grossAmount())
            );
            return voucherService.createDraft(voucherDate, taggedSummary, preparer, entries);
        }
        // 零稅率／免稅／不可扣抵：無進項稅額可扣抵，成本即為含稅總額。
        String costMemo = category == TaxPolicy.TaxCategory.NON_DEDUCTIBLE
                ? "進貨成本（含稅，進項稅額不可扣抵併入成本）"
                : "進貨成本（" + category.label() + "）";
        List<VoucherEntry> entries = List.of(
                new VoucherEntry(1, cost.id(), costMemo,
                        split.netAmount(), BigDecimal.ZERO),
                new VoucherEntry(2, payable.id(), "應付帳款（含稅）",
                        BigDecimal.ZERO, split.grossAmount())
        );
        return voucherService.createDraft(voucherDate, taggedSummary, preparer, entries);
    }

    /**
     * 計算某會計期間之應納營業稅淨額（僅計已過帳傳票，草稿與紅字沖銷
     * 皆已自然反映：沖銷傳票過帳後會反向沖減銷項／進項稅額）。
     * 公式：應納稅額 = 銷項稅額（2126 貸方淨額）− 進項稅額（1142 借方淨額）。
     *
     * @return 應納營業稅淨額（元）。正數為應繳稅額；負數表示進項大於銷項，
     *         為留抵稅額（可扣抵次期，見 1143 留抵稅額），不得以負數繳稅。
     */
    public BigDecimal computeNetVatPayable(long periodId) {
        BigDecimal outputVat = sumVatMinor(periodId, OUTPUT_VAT_CODE, true);
        BigDecimal inputVat = sumVatMinor(periodId, INPUT_VAT_CODE, false);
        return outputVat.subtract(inputVat);
    }

    /** 銷項稅額合計（2126 貸方淨額，元）。 */
    public BigDecimal computeOutputVat(long periodId) {
        return sumVatMinor(periodId, OUTPUT_VAT_CODE, true);
    }

    /** 進項稅額合計（1142 借方淨額，元）。 */
    public BigDecimal computeInputVat(long periodId) {
        return sumVatMinor(periodId, INPUT_VAT_CODE, false);
    }

    /** 以年月查詢期間之應納營業稅淨額；期間不存在時拋出 BusinessException。 */
    public BigDecimal computeNetVatPayable(int year, int month) {
        try (Connection conn = DbManager.get()) {
            FiscalPeriod period = periodDao.findByYearMonth(conn, year, month)
                    .orElseThrow(() -> new BusinessException(
                            String.format("會計期間 %d年%02d月 不存在，無法計算應納營業稅", year, month)));
            return computeNetVatPayable(period.id());
        } catch (SQLException e) {
            throw new BusinessException("計算應納營業稅失敗: " + e.getMessage(), e);
        }
    }

    private BigDecimal sumVatMinor(long periodId, String accountCode, boolean creditSide) {
        String sql = "SELECT COALESCE(SUM(e.credit_minor - e.debit_minor), 0) AS net_credit, " +
                "       COALESCE(SUM(e.debit_minor - e.credit_minor), 0) AS net_debit " +
                "FROM voucher_entries e " +
                "JOIN vouchers v ON v.id = e.voucher_id " +
                "JOIN accounts a ON a.id = e.account_id " +
                "WHERE v.status = 'POSTED' AND v.period_id = ? AND a.code = ?";
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, periodId);
            ps.setString(2, accountCode);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long minor = creditSide ? rs.getLong("net_credit") : rs.getLong("net_debit");
                    return MoneyUtil.toMajor(minor);
                }
            }
        } catch (SQLException e) {
            throw new BusinessException("彙總營業稅額失敗（科目 " + accountCode + "）: " + e.getMessage(), e);
        }
        return BigDecimal.ZERO;
    }

    private Account requireAccount(String code) {
        try {
            Optional<Account> acc = accountDao.findByCode(code);
            return acc.orElseThrow(() -> new BusinessException(
                    "稅務分錄所需會計科目不存在: " + code + "（請先執行 v4 會計科目遷移）"));
        } catch (SQLException e) {
            throw new BusinessException("查詢會計科目失敗: " + code, e);
        }
    }
}
