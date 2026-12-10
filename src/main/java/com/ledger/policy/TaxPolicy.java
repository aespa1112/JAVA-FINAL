package com.ledger.policy;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 營業稅政策（加值型營業稅），不可變數值物件。
 *
 * <p>法源值（與舊版 {@code TaxService} 內硬編碼完全一致，不得任意更動）：
 * 營業稅稅率 5%（營業稅法第 10 條）；本系統採「含稅價內含」制，拆分公式為
 * 營業稅額＝含稅總額 × 5 / 105，四捨五入至分（HALF_UP），
 * 未稅淨額＝含稅總額 − 營業稅額，保證「淨額 + 稅額 = 含稅總額」分毫不差。</p>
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
    /** 金額小數位數：分。 */
    public static final int SCALE = 2;
    /** 捨入模式：四捨五入（與 MoneyUtil 一致）。 */
    public static final RoundingMode ROUNDING = RoundingMode.HALF_UP;

    /** 系統現行政策。 */
    public static final TaxPolicy DEFAULT =
            new TaxPolicy(VAT_RATE, GROSS_DIVISOR, VAT_NUMERATOR, SCALE, ROUNDING);

    private final BigDecimal vatRate;
    private final BigDecimal grossDivisor;
    private final BigDecimal vatNumerator;
    private final int scale;
    private final RoundingMode rounding;

    /** 以稅率／拆分分母／分子／小數位數／捨入模式建立政策。 */
    public TaxPolicy(BigDecimal vatRate, BigDecimal grossDivisor, BigDecimal vatNumerator,
                     int scale, RoundingMode rounding) {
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
        this.vatRate = vatRate;
        this.grossDivisor = grossDivisor;
        this.vatNumerator = vatNumerator;
        this.scale = scale;
        this.rounding = rounding;
    }

    public BigDecimal vatRate() {
        return vatRate;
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
     * 拆分含稅總額：先算稅額（總額 × 分子／分母，捨入至分），再倒推淨額。
     * 例：含稅 105,000 → 淨額 100,000、稅額 5,000；
     * 含稅 1,000 → 稅額 47.62、淨額 952.38。
     *
     * @throws IllegalArgumentException 含稅總額為空或不大於零
     */
    public Split split(BigDecimal grossAmount) {
        if (grossAmount == null) {
            throw new IllegalArgumentException("含稅金額不可為空");
        }
        BigDecimal gross = grossAmount.setScale(scale, rounding);
        if (gross.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("含稅金額必須大於零，實際為: " + grossAmount);
        }
        // 稅額 = 含稅總額 × 5 / 105，捨入至分；淨額 = 總額 − 稅額（保證加總無差）。
        BigDecimal vat = gross.multiply(vatNumerator)
                .divide(grossDivisor, scale, rounding);
        BigDecimal net = gross.subtract(vat);
        return new Split(gross, net, vat);
    }
}
