package com.ledger.service;

import com.ledger.dao.AccountDao;
import com.ledger.dao.AccountQueryService;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.util.MoneyUtil;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;

/**
 * OCI 自動來源模組（AR 批，不升 schema）：三來源輸入產生其他綜合
 * 損益（OCI）分錄草稿，MAKER 制單、CHECKER 以既有
 * {@link VoucherService#post} 過帳（職責分離不變）。
 *
 * <ul>
 *   <li><b>FVOCI 評價</b>（3401 未實現評價損益）：輸入資產標識、
 *       帳面金額與公允價值（minor），差額＝公允價值－帳面金額；
 *       差額為正借對方科目／貸 3401，為負借 3401／貸對方科目。
 *       對方科目由輸入指定（通常為該金融資產科目）。</li>
 *   <li><b>外幣換算</b>（3402 國外營運機構財務報表換算之兌換差額）：
 *       輸入外幣金額（外幣元，{@link BigDecimal}）、原匯率與新匯率
 *       （TWD／外幣單位，{@link BigDecimal}，禁用 double），差額
 *       （TWD minor）＝外幣金額×（新匯率－原匯率）×100，HALF_UP
 *       至分；為正借對方科目／貸 3402，為負借 3402／貸對方科目。
 *       對方科目由輸入指定（通常為國外營運機構淨資產相關科目）。</li>
 *   <li><b>精算</b>（3403 確定福利計畫再衡量數）：輸入精算損益金額
 *       （minor，正＝利益、負＝損失）；為正借對方科目／貸 3403，
 *       為負借 3403／貸對方科目。對方科目由輸入指定（通常為
 *       確定福利負債／資產相關科目）。</li>
 * </ul>
 *
 * <p>公式僅差額計算，不發明法規：評價結果、匯率與精算結果皆由
 * 使用者輸入，系統不取價、不判斷 FVOCI 分類／換算方法／精算
 * 假設等適用性，亦不處理所得稅影響與重分類。差額為零拒絕建立
 * 草稿。摘要以「【OCI】來源別：」標籤標示。金額一律 minor units
 * （分），匯率與外幣金額一律 {@link BigDecimal}。範圍與限制見
 * {@code docs/oci-and-notes-note.md}。</p>
 */
public class OciSourceService {

    /** OCI 摘要標籤前綴（人工識別與 isOciVoucher 判別之用）。 */
    public static final String OCI_SUMMARY_PREFIX = "【OCI】";
    /** 3401 未實現評價損益（FVOCI 評價）。 */
    public static final String FVOCI_ACCOUNT_CODE = "3401";
    /** 3402 國外營運機構財務報表換算之兌換差額（外幣換算）。 */
    public static final String FX_TRANSLATION_ACCOUNT_CODE = "3402";
    /** 3403 確定福利計畫再衡量數（精算）。 */
    public static final String ACTUARIAL_ACCOUNT_CODE = "3403";

    /** OCI 來源別與對應科目。 */
    public enum Source {
        FVOCI_VALUATION(FVOCI_ACCOUNT_CODE, "FVOCI評價"),
        FX_TRANSLATION(FX_TRANSLATION_ACCOUNT_CODE, "外幣換算"),
        ACTUARIAL(ACTUARIAL_ACCOUNT_CODE, "精算再衡量");

        private final String ociAccountCode;
        private final String label;

        Source(String ociAccountCode, String label) {
            this.ociAccountCode = ociAccountCode;
            this.label = label;
        }

        public String ociAccountCode() {
            return ociAccountCode;
        }

        public String label() {
            return label;
        }
    }

    private final VoucherCommandService voucherService;
    private final AccountQueryService accountDao;

    public OciSourceService() {
        this(new VoucherService(), new AccountDao());
    }

    public OciSourceService(VoucherCommandService voucherService,
                            AccountQueryService accountDao) {
        this.voucherService = voucherService;
        this.accountDao = accountDao;
    }

    /** 判別一張傳票是否為本服務建立的 OCI 分錄（摘要前綴判別）。 */
    public static boolean isOciVoucher(Voucher voucher) {
        return voucher != null && voucher.summary() != null
                && voucher.summary().startsWith(OCI_SUMMARY_PREFIX);
    }

    // ---------- 差額計算（純公式，供測試與 UI 預覽） ----------

    /** FVOCI 評價差額（minor）：公允價值－帳面金額。 */
    public static long fvociDifferenceMinor(long bookValueMinor, long fairValueMinor) {
        if (bookValueMinor < 0 || fairValueMinor < 0) {
            throw new BusinessException("FVOCI 帳面金額與公允價值不得為負（分）：帳面 "
                    + bookValueMinor + "、公允價值 " + fairValueMinor);
        }
        try {
            return Math.subtractExact(fairValueMinor, bookValueMinor);
        } catch (ArithmeticException e) {
            throw new BusinessException("FVOCI 評價差額溢位", e);
        }
    }

    /**
     * 外幣換算差額（TWD minor）：外幣金額（外幣元）×（新匯率－原匯率）
     * ×100，HALF_UP 至分。匯率為 TWD／外幣單位，皆須為正；
     * 外幣金額須為正（淨資產口徑；淨負債換算請以負差額方向由
     * 使用者確認後改以精算式正負輸入不適用——本方法拒絕非正金額，
     * 避免方向誤判）。
     */
    public static long fxDifferenceMinor(BigDecimal foreignAmount,
                                         BigDecimal oldRate, BigDecimal newRate) {
        if (foreignAmount == null || oldRate == null || newRate == null) {
            throw new BusinessException("外幣換算須輸入外幣金額、原匯率與新匯率");
        }
        if (foreignAmount.signum() <= 0) {
            throw new BusinessException("外幣金額必須大於零: " + foreignAmount);
        }
        if (oldRate.signum() <= 0 || newRate.signum() <= 0) {
            throw new BusinessException("匯率必須大於零：原匯率 " + oldRate
                    + "、新匯率 " + newRate);
        }
        try {
            return foreignAmount.multiply(newRate.subtract(oldRate))
                    .movePointRight(2)
                    .setScale(0, RoundingMode.HALF_UP)
                    .longValueExact();
        } catch (ArithmeticException e) {
            throw new BusinessException("外幣換算差額溢位", e);
        }
    }

    // ---------- 草稿建立（MAKER；過帳走既有 post） ----------

    /**
     * FVOCI 評價草稿：差額入 3401，對方科目由輸入指定。
     *
     * @param assetLabel      資產標識（必填，寫入摘要）
     * @param bookValueMinor  帳面金額（分，≥0）
     * @param fairValueMinor  公允價值（分，≥0）
     * @param counterpartyCode 對方科目代號（通常為金融資產科目）
     */
    public Voucher createFvociValuationDraft(String voucherDate, String maker,
                                             String assetLabel,
                                             long bookValueMinor, long fairValueMinor,
                                             String counterpartyCode,
                                             String description) {
        String label = requireLabel(assetLabel, "資產標識");
        long diff = fvociDifferenceMinor(bookValueMinor, fairValueMinor);
        String summary = OCI_SUMMARY_PREFIX + Source.FVOCI_VALUATION.label()
                + "：" + label + "（帳面 " + MoneyUtil.format(bookValueMinor)
                + " 元，公允價值 " + MoneyUtil.format(fairValueMinor) + " 元）"
                + descriptionSuffix(description);
        return createOciDraft(Source.FVOCI_VALUATION, voucherDate, maker,
                counterpartyCode, diff, summary);
    }

    /**
     * 外幣換算草稿：差額入 3402，對方科目由輸入指定。
     *
     * @param currencyLabel   幣別／營運機構標識（必填，寫入摘要）
     * @param foreignAmount   外幣金額（外幣元，BigDecimal，&gt;0）
     * @param oldRate         原匯率（TWD／外幣單位，BigDecimal，&gt;0）
     * @param newRate         新匯率（TWD／外幣單位，BigDecimal，&gt;0）
     * @param counterpartyCode 對方科目代號
     */
    public Voucher createFxTranslationDraft(String voucherDate, String maker,
                                            String currencyLabel,
                                            BigDecimal foreignAmount,
                                            BigDecimal oldRate, BigDecimal newRate,
                                            String counterpartyCode,
                                            String description) {
        String label = requireLabel(currencyLabel, "幣別／營運機構標識");
        long diff = fxDifferenceMinor(foreignAmount, oldRate, newRate);
        String summary = OCI_SUMMARY_PREFIX + Source.FX_TRANSLATION.label()
                + "：" + label + "（外幣金額 " + foreignAmount.toPlainString()
                + "，匯率 " + oldRate.toPlainString() + " → "
                + newRate.toPlainString() + "）"
                + descriptionSuffix(description);
        return createOciDraft(Source.FX_TRANSLATION, voucherDate, maker,
                counterpartyCode, diff, summary);
    }

    /**
     * 精算再衡量草稿：金額入 3403，對方科目由輸入指定。
     *
     * @param planLabel        計畫標識（必填，寫入摘要）
     * @param actuarialGainMinor 精算損益（分，正＝利益、負＝損失）
     * @param counterpartyCode 對方科目代號
     */
    public Voucher createActuarialDraft(String voucherDate, String maker,
                                        String planLabel,
                                        long actuarialGainMinor,
                                        String counterpartyCode,
                                        String description) {
        String label = requireLabel(planLabel, "計畫標識");
        String summary = OCI_SUMMARY_PREFIX + Source.ACTUARIAL.label()
                + "：" + label + "（精算"
                + (actuarialGainMinor >= 0 ? "利益 " : "損失 ")
                + MoneyUtil.format(Math.abs(actuarialGainMinor)) + " 元）"
                + descriptionSuffix(description);
        return createOciDraft(Source.ACTUARIAL, voucherDate, maker,
                counterpartyCode, actuarialGainMinor, summary);
    }

    /**
     * 共用建稿：差額為正借對方／貸 OCI，為負借 OCI／貸對方；
     * 差額為零拒絕。MAKER 強制由 VoucherService.createDraft 執行，
     * CHECKER 過帳走既有 post（制單人不得自行過帳）。
     */
    private Voucher createOciDraft(Source source, String voucherDate, String maker,
                                   String counterpartyCode, long diffMinor,
                                   String summary) {
        if (diffMinor == 0) {
            throw new BusinessException("OCI 差額為零，無須建立" + source.label()
                    + "分錄草稿");
        }
        Account oci = requireAccount(source.ociAccountCode(), "OCI 科目");
        Account counterparty = requireAccount(counterpartyCode, "對方科目");
        if (counterparty.code().equals(oci.code())
                || counterparty.code().startsWith("34")) {
            throw new BusinessException("對方科目不得為 OCI 科目（34xx）: "
                    + counterparty.code() + " " + counterparty.name());
        }
        if (!counterparty.isLeaf() || !counterparty.enabled()) {
            throw new BusinessException("對方科目須為啟用中的明細科目: "
                    + counterparty.code() + " " + counterparty.name());
        }
        long amount = Math.abs(diffMinor);
        Account debit = diffMinor > 0 ? counterparty : oci;
        Account credit = diffMinor > 0 ? oci : counterparty;
        List<VoucherEntry> entries = List.of(
                new VoucherEntry(1, debit.id(),
                        "OCI：" + source.label() + "借 " + debit.code(), amount, 0),
                new VoucherEntry(2, credit.id(),
                        "OCI：" + source.label() + "貸 " + credit.code(), 0, amount));
        return voucherService.createDraft(requireDate(voucherDate), summary, maker, entries);
    }

    private Account requireAccount(String code, String roleDescription) {
        if (code == null || code.isBlank()) {
            throw new BusinessException(roleDescription + "：未指定會計科目代號");
        }
        try {
            return accountDao.findByCode(code.trim())
                    .orElseThrow(() -> new BusinessException(
                            roleDescription + "：會計科目 " + code.trim() + " 不存在"));
        } catch (SQLException e) {
            throw new BusinessException("查詢會計科目失敗: " + e.getMessage(), e);
        }
    }

    private static String requireLabel(String label, String roleDescription) {
        if (label == null || label.isBlank()) {
            throw new BusinessException(roleDescription + "不可為空（將寫入傳票摘要）");
        }
        return label.trim();
    }

    private static String descriptionSuffix(String description) {
        return description == null || description.isBlank()
                ? "" : "：" + description.trim();
    }

    private static String requireDate(String voucherDate) {
        if (voucherDate == null || voucherDate.isBlank()) {
            throw new BusinessException("OCI 分錄日期不可為空");
        }
        try {
            return LocalDate.parse(voucherDate.trim()).toString();
        } catch (Exception e) {
            throw new BusinessException("OCI 分錄日期格式無效，請使用 YYYY-MM-DD 格式: "
                    + voucherDate);
        }
    }
}
