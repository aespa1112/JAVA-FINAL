package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AuditDao;
import com.ledger.dao.TaxRateVersionDao;
import com.ledger.dao.TaxRateVersionDao.TaxRateVersion;
import com.ledger.exception.BusinessException;
import com.ledger.model.OperatorRole;
import com.ledger.policy.TaxPolicy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 稅率版本查詢服務（tax_rate_versions，schema v9）。
 *
 * <p>計算時一律按交易日期取適用版本：最近生效且生效日 ≤ 交易日的版本。
 * 查無適用版本（例如資料庫尚未遷移至 v9、或交易日早於最早生效日）時，
 * {@link #rateFor(String, LocalDate, BigDecimal)} 回傳呼叫端給定的
 * fallback 稅率（現行法定值，見 {@link TaxPolicy#VAT_RATE}），絕不自行
 * 猜測稅率；嚴格版 {@link #rateForOrThrow(String, LocalDate)} 則拋錯。
 * 舊版本紀錄保留，版本表只新增、不刪除、不覆寫。登記新版本僅限
 * CHECKER（職責分離白名單，正式環境以 Session 為準、不信任前端操作者），
 * 且與審計紀錄（{@code TAX_RATE_REGISTER}）同一交易寫入。</p>
 *
 * <p>L4（schema v15 區段 2）：各類所得扣繳率（居住者與非居住者，股利
 * 居住者 0% 除外）全面版本化，稅別代碼 {@code WH_<所得類別>_RES／
 * _NONRES}。種子版本值沿用改版前程式寫死值（薪資 5%／18%、租金等
 * 10%／20%、退職 6%／18%），生效日 2010-01-01 為種子基準日（比照
 * DIV_NONRES 種子）、非法規施行日主張；實際申報前須核對現行法規，
 * 試算結果仍為 {@code INTERNAL_ESTIMATE_ONLY}。查無適用版本時退回
 * 同值 fallback，故種子未入庫（如已先升 v15 的帳套）時試算結果不變。</p>
 */
public class TaxRateVersionService {

    /** 營業稅率（營業稅法第 10 條）。 */
    public static final String TAX_VAT = "VAT";
    /** 營利事業所得稅率（所得稅法第 5 條第 5 項）。 */
    public static final String TAX_CIT = "CIT";
    /** 非居住者股利扣繳率。 */
    public static final String TAX_DIVIDEND_NONRESIDENT = "DIV_NONRES";

    /**
     * 扣繳率版本規格（L4）：所得類別 → 居住者／非居住者稅別代碼與
     * fallback 費率。fallback 即改版前程式寫死值，亦為 v15 區段 2
     * 種子版本值；查無適用版本時退回此值，試算結果與改版前一致。
     * 股利不在此表：非居住者沿用 {@link #TAX_DIVIDEND_NONRESIDENT}
     * 既有版本（2018 前 20%／2018 起 21%），居住者 0% 不扣繳、
     * 版本表費率須大於 0 故不登記（維持寫死 0，見
     * {@link #withholdingRate(String, boolean, LocalDate)}）。
     */
    private record WithholdingSpec(String residentTaxType, String nonResidentTaxType,
                                   BigDecimal residentFallback, BigDecimal nonResidentFallback) {
    }

    private static final Map<String, WithholdingSpec> WITHHOLDING_SPECS = Map.of(
            "SALARY", new WithholdingSpec("WH_SALARY_RES", "WH_SALARY_NONRES",
                    new BigDecimal("0.05"), new BigDecimal("0.18")),
            "RENT", new WithholdingSpec("WH_RENT_RES", "WH_RENT_NONRES",
                    new BigDecimal("0.10"), new BigDecimal("0.20")),
            "PROFESSIONAL", new WithholdingSpec("WH_PROFESSIONAL_RES", "WH_PROFESSIONAL_NONRES",
                    new BigDecimal("0.10"), new BigDecimal("0.20")),
            "ROYALTY", new WithholdingSpec("WH_ROYALTY_RES", "WH_ROYALTY_NONRES",
                    new BigDecimal("0.10"), new BigDecimal("0.20")),
            "COMMISSION", new WithholdingSpec("WH_COMMISSION_RES", "WH_COMMISSION_NONRES",
                    new BigDecimal("0.10"), new BigDecimal("0.20")),
            "INTEREST", new WithholdingSpec("WH_INTEREST_RES", "WH_INTEREST_NONRES",
                    new BigDecimal("0.10"), new BigDecimal("0.20")),
            "COMPETITION_PRIZE", new WithholdingSpec("WH_COMPETITION_PRIZE_RES", "WH_COMPETITION_PRIZE_NONRES",
                    new BigDecimal("0.10"), new BigDecimal("0.20")),
            "RETIREMENT_SEVERANCE", new WithholdingSpec("WH_RETIREMENT_SEVERANCE_RES", "WH_RETIREMENT_SEVERANCE_NONRES",
                    new BigDecimal("0.06"), new BigDecimal("0.18")));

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

    /**
     * 各類所得扣繳率（L4 版本化）：依所得類別、居住者身分與給付日取
     * 適用版本（{@code WH_<類別>_RES／_NONRES}）；查無適用版本時退回
     * 改版前寫死值（即種子值），結果與改版前一致。股利：非居住者沿用
     * {@link #dividendNonResidentRate(LocalDate)} 既有版本；居住者 0%
     * 不扣繳（版本表費率須大於 0，不登記、維持 0）。不支援的所得類別
     * 拋錯（與改版前 {@code calculateWithholding} 訊息相同）。
     */
    public BigDecimal withholdingRate(String incomeCategory, boolean isResident, LocalDate paymentDate) {
        if (paymentDate == null) {
            throw new BusinessException("給付日期不可為空");
        }
        String cat = incomeCategory == null ? "" : incomeCategory.trim().toUpperCase();
        if ("DIVIDEND".equals(cat)) {
            return isResident ? BigDecimal.ZERO : dividendNonResidentRate(paymentDate);
        }
        WithholdingSpec spec = WITHHOLDING_SPECS.get(cat);
        if (spec == null) {
            throw new BusinessException("不支援的扣繳所得類別: " + incomeCategory);
        }
        return isResident
                ? rateFor(spec.residentTaxType(), paymentDate, spec.residentFallback())
                : rateFor(spec.nonResidentTaxType(), paymentDate, spec.nonResidentFallback());
    }

    /**
     * 已知稅別代碼列舉（M1，唯讀）：既有稅別（VAT／CIT／DIV_NONRES）
     * ＋ L4 扣繳稅別（{@code WH_<所得類別>_RES／_NONRES}，取自
     * {@link #WITHHOLDING_SPECS} 定義）。供 UI 登記下拉選項使用，選項
     * 來源即服務層定義本身，不在 UI 另寫一份會漂移的清單；新增扣繳
     * 類別時只改 WITHHOLDING_SPECS，下拉自動跟上。順序：既有稅別在前，
     * 扣繳稅別依代碼排序。股利居住者 0% 不登記，故無對應稅別代碼
     * （非居住者為 DIV_NONRES）。
     */
    public List<String> knownTaxTypes() {
        LinkedHashSet<String> types = new LinkedHashSet<>(
                List.of(TAX_VAT, TAX_CIT, TAX_DIVIDEND_NONRESIDENT));
        List<String> withholding = new ArrayList<>();
        for (WithholdingSpec spec : WITHHOLDING_SPECS.values()) {
            withholding.add(spec.residentTaxType());
            withholding.add(spec.nonResidentTaxType());
        }
        withholding.sort(Comparator.naturalOrder());
        types.addAll(withholding);
        return List.copyOf(types);
    }

    /** 列出某稅別全部版本（生效日升冪，舊版保留）。 */
    public List<TaxRateVersion> listVersions(String taxType) {
        return dao.findByType(taxType);
    }

    /** 列出全部稅率版本。 */
    public List<TaxRateVersion> listAllVersions() {
        return dao.findAll();
    }

    /**
     * 登記一筆稅率版本（只新增；重複登記拒絕，舊版保留）。
     *
     * <p>僅 CHECKER 可登記（職責分離白名單；MAKER／ADMIN／AUDITOR 皆
     * 拒絕），操作者以 Session 為準（正式環境不信任前端傳入名稱，
     * 本方法不接受操作者參數）。登記與審計紀錄
     * （{@code TAX_RATE_REGISTER}，含稅別／費率／生效日／備註）同一
     * 交易寫入，任一失敗整體回滾。</p>
     */
    public TaxRateVersion registerRate(String taxType, BigDecimal rate, LocalDate effectiveDate,
                                       Integer fiscalYear, String note) {
        String operator = SessionContext.resolveOperator(null);
        if (OperatorRole.resolve(operator) != OperatorRole.CHECKER) {
            throw new BusinessException("權限不足：僅會計師（CHECKER）可登記稅率版本");
        }
        try (Connection conn = DbManager.get()) {
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                TaxRateVersion inserted = dao.insert(conn, taxType, rate, effectiveDate, fiscalYear, note);
                new AuditDao().log(conn, "TAX_RATE_REGISTER", "tax_rate_versions", inserted.id(), operator,
                        null, taxType + " rate=" + rate + " effective=" + effectiveDate
                                + (fiscalYear != null ? " fiscalYear=" + fiscalYear : "")
                                + (note != null && !note.isBlank() ? " note=" + note.trim() : ""));
                conn.commit();
                return inserted;
            } catch (RuntimeException | SQLException e) {
                conn.rollback();
                if (e instanceof BusinessException be) {
                    throw be;
                }
                throw new BusinessException("登記稅率版本失敗（" + taxType + "）: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (SQLException e) {
            throw new BusinessException("登記稅率版本失敗（" + taxType + "）: " + e.getMessage(), e);
        }
    }
}
