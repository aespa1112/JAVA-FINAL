package com.ledger.service;

import com.ledger.dao.TaxRateVersionDao;
import com.ledger.dao.TaxRateVersionDao.TaxRateVersion;
import com.ledger.exception.BusinessException;
import com.ledger.policy.TaxPolicy;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 稅率版本查詢服務（tax_rate_versions，schema v9）。
 *
 * <p>計算時一律按交易日期取適用版本：最近生效且生效日 ≤ 交易日的版本。
 * 查無適用版本（例如資料庫尚未遷移至 v9、或交易日早於最早生效日）時，
 * {@link #rateFor(String, LocalDate, BigDecimal)} 回傳呼叫端給定的
 * fallback 稅率（現行法定值，見 {@link TaxPolicy#VAT_RATE}），絕不自行
 * 猜測稅率；嚴格版 {@link #rateForOrThrow(String, LocalDate)} 則拋錯。
 * 舊版本紀錄保留，版本表只新增、不刪除、不覆寫。</p>
 */
public class TaxRateVersionService {

    /** 營業稅率（營業稅法第 10 條）。 */
    public static final String TAX_VAT = "VAT";
    /** 營利事業所得稅率（所得稅法第 5 條第 5 項）。 */
    public static final String TAX_CIT = "CIT";
    /** 非居住者股利扣繳率。 */
    public static final String TAX_DIVIDEND_NONRESIDENT = "DIV_NONRES";

    private final TaxRateVersionDao dao;

    public TaxRateVersionService() {
        this(new TaxRateVersionDao());
    }

    public TaxRateVersionService(TaxRateVersionDao dao) {
        this.dao = dao;
    }

    /**
     * 依稅別與交易日期取適用稅率；查無適用版本或資料庫不可用時回傳 fallback。
     * fallback 必須是呼叫端已知的現行法定值，不得為 null。
     */
    public BigDecimal rateFor(String taxType, LocalDate date, BigDecimal fallback) {
        if (fallback == null) {
            throw new BusinessException("稅率 fallback 不可為空");
        }
        if (date == null) {
            throw new BusinessException("交易日期不可為空");
        }
        try {
            Optional<TaxRateVersion> v = dao.findApplicable(taxType, date);
            return v.map(TaxRateVersion::rate).orElse(fallback);
        } catch (RuntimeException e) {
            // 資料庫尚未遷移／連線不可用：退回呼叫端給定的現行法定值，
            // 計算結果不變；版本查詢失敗本身不得阻斷試算。
            return fallback;
        }
    }

    /** 依稅別與交易日期取適用版本；查無時拋錯（不猜稅率）。 */
    public TaxRateVersion rateVersionForOrThrow(String taxType, LocalDate date) {
        return dao.findApplicable(taxType, date)
                .orElseThrow(() -> new BusinessException(
                        "查無適用稅率版本（" + taxType + "，交易日 " + date + "）"));
    }

    /** 嚴格版：查無適用版本時拋錯。 */
    public BigDecimal rateForOrThrow(String taxType, LocalDate date) {
        return rateVersionForOrThrow(taxType, date).rate();
    }

    /** 營業稅率（依交易日取適用版本；查無時退回 5% 現行法定值）。 */
    public BigDecimal vatRate(LocalDate transactionDate) {
        return rateFor(TAX_VAT, transactionDate, TaxPolicy.VAT_RATE);
    }

    /**
     * 營所稅率（依課稅年度 1 月 1 日取適用版本；查無時退回年度法定值：
     * 2018 年度起 20%，2010–2017 年度 17%）。
     */
    public BigDecimal citRate(int taxYear) {
        BigDecimal fallback = taxYear >= 2018 ? new BigDecimal("0.20") : new BigDecimal("0.17");
        return rateFor(TAX_CIT, LocalDate.of(taxYear, 1, 1), fallback);
    }

    /**
     * 非居住者股利扣繳率（依給付日取適用版本；查無時退回法定值：
     * 2018-01-01 起 21%，之前 20%）。
     */
    public BigDecimal dividendNonResidentRate(LocalDate paymentDate) {
        BigDecimal fallback = paymentDate.isBefore(LocalDate.of(2018, 1, 1))
                ? new BigDecimal("0.20") : new BigDecimal("0.21");
        return rateFor(TAX_DIVIDEND_NONRESIDENT, paymentDate, fallback);
    }

    /** 列出某稅別全部版本（生效日升冪，舊版保留）。 */
    public List<TaxRateVersion> listVersions(String taxType) {
        return dao.findByType(taxType);
    }

    /** 列出全部稅率版本。 */
    public List<TaxRateVersion> listAllVersions() {
        return dao.findAll();
    }

    /** 新增一筆稅率版本（只新增；重複登記拒絕，舊版保留）。 */
    public TaxRateVersion registerRate(String taxType, BigDecimal rate, LocalDate effectiveDate,
                                       Integer fiscalYear, String note) {
        return dao.insert(taxType, rate, effectiveDate, fiscalYear, note);
    }
}
