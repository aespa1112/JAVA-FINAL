package com.ledger.policy;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 營業稅政策（加值型營業稅），不可變數值物件。
 *
 * <p>法源值：營業稅稅率 5%（營業稅法第 10 條）；本系統採「含稅價內含」制，
 * 拆分公式為營業稅額＝含稅總額 × 5 / 105，四捨五入至「元」（HALF_UP，
 * 新臺幣記帳與統一發票以元為最小計算單位），未稅淨額＝含稅總額 − 營業稅額，
 * 保證「淨額 + 稅額 = 含稅總額」無尾差（以元計）。入帳時再由
 * {@link com.ledger.util.MoneyUtil#toMinor} 轉為分（×100），帳上金額仍以
 * 分儲存、借貸平衡，分毫不差。</p>
 *
 * <p>稅別（營業稅法）：應稅（5%）、零稅率（0%，如外銷）、免稅（如特定民生
 * 必需品）、不可扣抵進項稅額（第 19 條：交際應酬、職工福利、自用乘人小汽車
 * 等，其進項稅額不得扣抵，須併入成本或費用，不得入 1142 進項稅額）。
 * 零稅率／免稅／不可扣抵皆無可扣抵稅額：拆分結果稅額為 0、淨額＝含稅總額；
 * 不可扣抵與免稅的差別在分錄層面（不可扣抵之進項稅額併入成本，見
 * {@code TaxService}），拆分計算本身相同。</p>
 *
 * <p>本類別只做純計算，不碰資料庫、不依賴任何服務；分錄建立與期間彙總
 * 仍由 {@code TaxService} 負責，並委派本類別計算拆分。</p>
 */
public final class TaxPolicy {

    /** 營業稅稅率 5%（營業稅法第 10 條）。 */
    public static final BigDecimal VAT_RATE = new BigDecimal("0.05");
    /** 含稅價拆分分母：100 + 5 = 105。 */
    public static final BigDecimal GROSS_DIVISOR = new BigDecimal("105");
    /** 含稅價拆分分子：5。 */
    public static final BigDecimal VAT_NUMERATOR = new BigDecimal("5");
    /** 金額小數位數：元（新臺幣記帳最小單位；v6 前為分）。 */
    public static final int SCALE = 0;
    /** 捨入模式：四捨五入（與 MoneyUtil 一致）。 */
    public static final RoundingMode ROUNDING = RoundingMode.HALF_UP;

    /** 營業稅稅別（營業稅法第 10 條稅率、第 19 條不可扣抵進項稅額）。 */
    public enum TaxCategory {
        /** 應稅：5% 銷項／進項稅額，可扣抵。 */
        TAXABLE("應稅 5%"),
        /** 零稅率：稅率 0%（如外銷貨物／勞務），無稅額。 */
        ZERO_RATE("零稅率 0%"),
        /** 免稅：無稅額（營業稅法第 8 條免稅項目）。 */
        EXEMPT("免稅"),
        /** 不可扣抵進項稅額（營業稅法第 19 條）：進項稅額併入成本／費用，不得入 1142。 */
        NON_DEDUCTIBLE("不可扣抵進項稅額");

        private final String label;

        TaxCategory(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** 系統現行政策。 */
    public static final TaxPolicy DEFAULT =
            new TaxPolicy(VAT_RATE, GROSS_DIVISOR, VAT_NUMERATOR, SCALE, ROUNDING);

    /** 現行已查證規則的法規版本（regulation_versions 登記為 v1）。 */
    public static final String DEFAULT_REGULATION_VERSION = "v1";

    private final BigDecimal vatRate;
    private final BigDecimal grossDivisor;
    private final BigDecimal vatNumerator;
    private final int scale;
    private final RoundingMode rounding;
    /** 本政策所依據的法規版本（不可變；預設 "v1"，見 regulation_versions）。 */
    private final String regulationVersion;

    /** 以稅率／拆分分母／分子／小數位數／捨入模式建立政策（法規版本預設 "v1"）。 */
    public TaxPolicy(BigDecimal vatRate, BigDecimal grossDivisor, BigDecimal vatNumerator,
                     int scale, RoundingMode rounding) {
        this(vatRate, grossDivisor, vatNumerator, scale, rounding, DEFAULT_REGULATION_VERSION);
    }

    /**
     * 以指定稅率建立政策（供稅率版本查詢使用：拆分分母＝100×(1+稅率)、
     * 分子＝100×稅率；例如稅率 0.05 → 分母 105、分子 5）。
     * 法規版本預設 "v1"。
     */
    public static TaxPolicy forRate(BigDecimal rate) {
        if (rate == null) {
            throw new IllegalArgumentException("稅率不可為空");
        }
        BigDecimal hundred = new BigDecimal("100");
        return new TaxPolicy(rate,
                hundred.multiply(BigDecimal.ONE.add(rate)),
                hundred.multiply(rate),
                SCALE, ROUNDING);
    }

    /** 以稅率／拆分分母／分子／小數位數／捨入模式／法規版本建立政策。 */
    public TaxPolicy(BigDecimal vatRate, BigDecimal grossDivisor, BigDecimal vatNumerator,
                     int scale, RoundingMode rounding, String regulationVersion) {
        if (vatRate == null || vatRate.compareTo(BigDecimal.ZERO) <= 0
                || vatRate.compareTo(BigDecimal.ONE) >= 0) {
            throw new IllegalArgumentException("營業稅稅率必須介於 0 與 1 之間");
        }
        if (grossDivisor == null || grossDivisor.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("含稅價拆分分母必須大於零");
        }
        if (vatNumerator == null || vatNumerator.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("含稅價拆分分子必須大於零");
        }
        if (scale < 0) {
            throw new IllegalArgumentException("小數位數不可為負");
        }
        if (rounding == null) {
            throw new IllegalArgumentException("捨入模式不可為空");
        }
        if (regulationVersion == null || regulationVersion.isBlank()) {
            throw new IllegalArgumentException("法規版本不可為空");
        }
        this.vatRate = vatRate;
        this.grossDivisor = grossDivisor;
        this.vatNumerator = vatNumerator;
        this.scale = scale;
        this.rounding = rounding;
        this.regulationVersion = regulationVersion.trim();
    }

    public BigDecimal vatRate() {
        return vatRate;
    }

    /** 本政策所依據的法規版本（預設 "v1"）。 */
    public String regulationVersion() {
        return regulationVersion;
    }

    public BigDecimal grossDivisor() {
        return grossDivisor;
    }

    public BigDecimal vatNumerator() {
        return vatNumerator;
    }

    public int scale() {
        return scale;
    }

    public RoundingMode rounding() {
        return rounding;
    }

    /** 含稅拆分結果：未稅淨額 + 營業稅額 = 含稅總額（分毫不差）。 */
    public record Split(BigDecimal grossAmount, BigDecimal netAmount, BigDecimal vatAmount) {
    }

    /**
     * 拆分含稅總額（應稅 5%）：先算稅額（總額 × 分子／分母，捨入至元），再倒推淨額。
     * 例：含稅 105,000 → 淨額 100,000、稅額 5,000；
     * 含稅 1,000 → 稅額 48、淨額 952。
     *
     * @throws IllegalArgumentException 含稅總額為空或不大於零
     */
    public Split split(BigDecimal grossAmount) {
        return split(grossAmount, TaxCategory.TAXABLE);
    }

    /**
     * 依稅別拆分含稅總額。
     *
     * <ul>
     *   <li>應稅：稅額＝含稅總額 × 5 / 105（HALF_UP 至元），淨額＝總額 − 稅額。</li>
     *   <li>零稅率／免稅：稅額 0、淨額＝含稅總額（無稅可拆）。</li>
     *   <li>不可扣抵進項稅額：拆分結果同免稅（稅額 0、淨額＝含稅總額），
     *       進項稅額併入成本／費用由 {@code TaxService} 分錄層面處理，
     *       不入 1142 進項稅額。</li>
     * </ul>
     *
     * @throws IllegalArgumentException 含稅總額為空或不大於零、稅別為空
     */
    public Split split(BigDecimal grossAmount, TaxCategory category) {
        if (grossAmount == null) {
            throw new IllegalArgumentException("含稅金額不可為空");
        }
        if (category == null) {
            throw new IllegalArgumentException("稅別不可為空");
        }
        BigDecimal gross = grossAmount.setScale(scale, rounding);
        if (gross.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("含稅金額必須大於零，實際為: " + grossAmount);
        }
        if (category == TaxCategory.TAXABLE) {
            // 稅額 = 含稅總額 × 5 / 105，捨入至元；淨額 = 總額 − 稅額（保證加總無差）。
            BigDecimal vat = gross.multiply(vatNumerator)
                    .divide(grossDivisor, scale, rounding);
            BigDecimal net = gross.subtract(vat);
            return new Split(gross, net, vat);
        }
        // 零稅率／免稅／不可扣抵：無可扣抵稅額，淨額＝含稅總額。
        return new Split(gross, gross, BigDecimal.ZERO.setScale(scale));
    }
}
