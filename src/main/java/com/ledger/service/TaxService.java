package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.dao.AccountDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.FiscalPeriod;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.util.MoneyUtil;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

/**
 * 台灣營業稅（加值型營業稅）服務。
 *
 * <p>法源：加值稅法（營業稅法）第 10 條，營業稅稅率 5%。
 * 本系統採「含稅價內含」制：對外報價／收款金額為含稅總額，入帳時必須拆分
 * 為未稅淨額與營業稅額，銷貨收入絕對不得以含稅總額入帳。</p>
 *
 * <p>拆分公式（四捨五入至分，HALF_UP，與 {@link MoneyUtil} 一致）：</p>
 * <pre>
 *   營業稅額 = 含稅總額 × 5 / 105（四捨五入至分）
 *   未稅淨額 = 含稅總額 − 營業稅額
 * </pre>
 * <p>先算稅額再倒推淨額，保證「淨額 + 稅額 = 含稅總額」分毫不差。</p>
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

    /** 營業稅稅率 5%（營業稅法第 10 條）。 */
    public static final BigDecimal VAT_RATE = new BigDecimal("0.05");
    /** 含稅價拆分分母：100 + 5 = 105。 */
    private static final BigDecimal GROSS_DIVISOR = new BigDecimal("105");
    private static final BigDecimal VAT_NUMERATOR = new BigDecimal("5");
    private static final int SCALE = 2;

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

    private final AccountDao accountDao;
    private final FiscalPeriodDao periodDao;
    private final VoucherService voucherService;

    public TaxService() {
        this(new AccountDao(), new FiscalPeriodDao(), new VoucherService());
    }

    public TaxService(AccountDao accountDao, FiscalPeriodDao periodDao, VoucherService voucherService) {
        this.accountDao = accountDao;
        this.periodDao = periodDao;
        this.voucherService = voucherService;
    }

    /** 含稅拆分結果：未稅淨額 + 營業稅額 = 含稅總額（分毫不差）。 */
    public record TaxSplit(BigDecimal grossAmount, BigDecimal netAmount, BigDecimal vatAmount) {
    }

    /**
     * 拆分銷貨含稅總額：未稅銷貨收入 + 銷項稅額（5%）。
     * 例：含稅 105,000 → 淨額 100,000、銷項稅額 5,000。
     */
    public TaxSplit splitSale(BigDecimal grossAmount) {
        return split(grossAmount, "銷貨含稅金額");
    }

    /**
     * 拆分進貨含稅總額：未稅進貨成本 + 進項稅額（5%）。
     * 例：含稅 105,000 → 淨額 100,000、進項稅額 5,000。
     */
    public TaxSplit splitPurchase(BigDecimal grossAmount) {
        return split(grossAmount, "進貨含稅金額");
    }

    private TaxSplit split(BigDecimal grossAmount, String label) {
        if (grossAmount == null) {
            throw new BusinessException(label + "不可為空");
        }
        BigDecimal gross = grossAmount.setScale(SCALE, RoundingMode.HALF_UP);
        if (gross.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(label + "必須大於零，實際為: " + grossAmount);
        }
        // 稅額 = 含稅總額 × 5 / 105，四捨五入至分；淨額 = 總額 − 稅額（保證加總無差）。
        BigDecimal vat = gross.multiply(VAT_NUMERATOR)
                .divide(GROSS_DIVISOR, SCALE, RoundingMode.HALF_UP);
        BigDecimal net = gross.subtract(vat);
        return new TaxSplit(gross, net, vat);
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
        TaxSplit split = splitSale(grossAmount);
        Account receivable = requireAccount(receivableCode);
        Account revenue = requireAccount(revenueCode);
        Account outputVat = requireAccount(OUTPUT_VAT_CODE);
        List<VoucherEntry> entries = List.of(
                new VoucherEntry(1, receivable.id(), "應收帳款（含稅）",
                        split.grossAmount(), BigDecimal.ZERO),
                new VoucherEntry(2, revenue.id(), "銷貨收入（未稅淨額）",
                        BigDecimal.ZERO, split.netAmount()),
                new VoucherEntry(3, outputVat.id(), "銷項稅額 5%",
                        BigDecimal.ZERO, split.vatAmount())
        );
        return voucherService.createDraft(voucherDate, summary, preparer, entries);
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
        TaxSplit split = splitPurchase(grossAmount);
        Account cost = requireAccount(costAccountCode);
        Account inputVat = requireAccount(INPUT_VAT_CODE);
        Account payable = requireAccount(payableCode);
        List<VoucherEntry> entries = List.of(
                new VoucherEntry(1, cost.id(), "進貨成本（未稅淨額）",
                        split.netAmount(), BigDecimal.ZERO),
                new VoucherEntry(2, inputVat.id(), "進項稅額 5%",
                        split.vatAmount(), BigDecimal.ZERO),
                new VoucherEntry(3, payable.id(), "應付帳款（含稅）",
                        BigDecimal.ZERO, split.grossAmount())
        );
        return voucherService.createDraft(voucherDate, summary, preparer, entries);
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
