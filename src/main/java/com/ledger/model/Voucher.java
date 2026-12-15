package com.ledger.model;

import com.ledger.util.MoneyUtil;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;

public record Voucher(
        Long id,
        Long periodId,
        String voucherNo,
        String voucherDate,
        String summary,
        /** 傳票名稱（種類名稱，如「轉帳傳票」；v9 vouchers.voucher_name）。 */
        String voucherName,
        /**
         * 公司名稱快照（v11 vouchers.company_name）：建立傳票時自
         * system_meta.company_name 快照寫入，公司日後改名不影響舊傳票；
         * 未設定時為空字串（只警告、不阻擋建立）。
         */
        String companyName,
        /**
         * 內部傳票類型（vouchers.voucher_type）：NORMAL／YEAR_END_CLOSE／
         * YEAR_END_REVERSE，年結識別用；與傳票名稱（種類）不同，兩者並存。
         */
        String voucherType,
        String status,       // DRAFT, POSTED, VOID
        String preparer,
        String reviewer,
        /**
         * 制單者簽名圖檔快照（v14）：建立草稿當下制單者目前簽名版本識別
         * （user_signatures.id／version）＋圖檔 SHA-256；未設定簽名圖檔
         * 時皆為 null（不阻斷制單）。日後更換簽名不影響本張傳票。
         * 內部簽核圖檔，不是政府 CA 電子簽章。
         */
        Long preparerSignatureId,
        Integer preparerSignatureVersion,
        String preparerSignatureSha256,
        /**
         * 審核者簽名圖檔快照（v14）：過帳當下審核者（CHECKER）目前簽名
         * 版本識別＋圖檔 SHA-256，於過帳交易內與狀態轉 POSTED 同一
         * UPDATE 寫入；未設定或尚未過帳時皆為 null（不阻斷過帳）。
         * 第三簽（APPROVER）維持文字歷程，不做圖檔快照。
         */
        Long reviewerSignatureId,
        Integer reviewerSignatureVersion,
        String reviewerSignatureSha256,
        Long reversedId,
        String createdAt,
        String postedAt,
        List<VoucherEntry> entries
) {
    public Voucher {
        if (entries == null) {
            entries = Collections.emptyList();
        } else {
            entries = List.copyOf(entries);
        }
        // 傳票名稱一律正規化為三種法定種類之一；空白／未知值預設為轉帳傳票。
        voucherName = VoucherKind.fromName(voucherName).displayName();
        // 公司名稱快照：null 正規化為空字串（未設定）；不臆測名稱。
        companyName = companyName == null ? "" : companyName.trim();
        // 內部傳票類型：空白／未知值正規化為 NORMAL（與 DB DEFAULT 一致）。
        voucherType = normalizeVoucherType(voucherType);
        // 簽名快照雜湊：空白正規化為 null（未設定），與 DB NULL 一致。
        preparerSignatureSha256 = blankToNull(preparerSignatureSha256);
        reviewerSignatureSha256 = blankToNull(reviewerSignatureSha256);
    }

    /** 內部傳票類型正規化：僅保留三種已知值，其餘一律 NORMAL。 */
    public static String normalizeVoucherType(String type) {
        if (type != null) {
            String t = type.trim().toUpperCase();
            if (t.equals("YEAR_END_CLOSE") || t.equals("YEAR_END_REVERSE")) {
                return t;
            }
        }
        return "NORMAL";
    }

    /**
     * 傳票種類名稱（商業會計處理準則第 6 條：記帳憑證應載明憑證種類名稱）。
     * 注意：此為「傳票名稱」，與內部 {@code voucher_type}
     *（NORMAL／YEAR_END_CLOSE／YEAR_END_REVERSE，年結識別用）不同，兩者並存。
     */
    public enum VoucherKind {
        TRANSFER("轉帳傳票"),
        RECEIPT("收款傳票"),
        PAYMENT("付款傳票");

        private final String displayName;

        VoucherKind(String displayName) {
            this.displayName = displayName;
        }

        public String displayName() {
            return displayName;
        }

        /** 由資料庫／輸入字串解析種類；空白或未知值一律預設為轉帳傳票。 */
        public static VoucherKind fromName(String name) {
            if (name != null) {
                String n = name.trim();
                for (VoucherKind k : values()) {
                    if (k.displayName.equals(n)) {
                        return k;
                    }
                }
            }
            return TRANSFER;
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** 制單者是否已有簽名圖檔快照（false 表示未設定簽名圖檔）。 */
    public boolean hasPreparerSignature() {
        return preparerSignatureId != null && preparerSignatureSha256 != null;
    }

    /** 審核者是否已有簽名圖檔快照（false 表示未設定或尚未過帳）。 */
    public boolean hasReviewerSignature() {
        return reviewerSignatureId != null && reviewerSignatureSha256 != null;
    }

    /**
     * 相容 v13 版 15 參數建構（有公司名稱快照／內部類型、無簽名圖檔
     * 快照）：簽名快照皆為 null。正式建立／過帳路徑應使用完整建構子
     * 帶入快照（見 VoucherService.createDraftInternal／post）。
     */
    public Voucher(Long id, Long periodId, String voucherNo, String voucherDate,
                   String summary, String voucherName, String companyName, String voucherType,
                   String status, String preparer, String reviewer, Long reversedId,
                   String createdAt, String postedAt, List<VoucherEntry> entries) {
        this(id, periodId, voucherNo, voucherDate, summary, voucherName, companyName, voucherType,
                status, preparer, reviewer, null, null, null, null, null, null,
                reversedId, createdAt, postedAt, entries);
    }

    /**
     * 相容舊版 13 參數建構（有傳票名稱、無公司名稱快照／內部類型）：
     * 公司名稱快照為空、內部類型為 NORMAL。正式建立路徑應使用完整建構子
     * 帶入快照（見 VoucherService.createDraftInternal）。
     */
    public Voucher(Long id, Long periodId, String voucherNo, String voucherDate,
                   String summary, String voucherName, String status, String preparer,
                   String reviewer, Long reversedId, String createdAt, String postedAt,
                   List<VoucherEntry> entries) {
        this(id, periodId, voucherNo, voucherDate, summary, voucherName,
                "", "NORMAL", status, preparer, reviewer,
                reversedId, createdAt, postedAt, entries);
    }

    /**
     * 相容舊版 12 參數建構（無傳票名稱）：預設為轉帳傳票。
     * 保留此 overload，使未改動的呼叫端不需修改即可編譯。
     */
    public Voucher(Long id, Long periodId, String voucherNo, String voucherDate,
                   String summary, String status, String preparer, String reviewer,
                   Long reversedId, String createdAt, String postedAt,
                   List<VoucherEntry> entries) {
        this(id, periodId, voucherNo, voucherDate, summary,
                VoucherKind.TRANSFER.displayName(), "", "NORMAL", status, preparer, reviewer,
                reversedId, createdAt, postedAt, entries);
    }

    /** 由傳票名稱解析出的種類（永不為 null）。 */
    public VoucherKind voucherKind() {
        return VoucherKind.fromName(voucherName);
    }

    public boolean isDraft() {
        return "DRAFT".equalsIgnoreCase(status);
    }

    public boolean isPosted() {
        return "POSTED".equalsIgnoreCase(status);
    }

    public boolean isVoid() {
        return "VOID".equalsIgnoreCase(status);
    }

    public long totalDebitMinor() {
        return entries.stream().mapToLong(VoucherEntry::debitMinor).sum();
    }

    public long totalCreditMinor() {
        return entries.stream().mapToLong(VoucherEntry::creditMinor).sum();
    }

    public BigDecimal totalDebit() {
        return MoneyUtil.toMajor(totalDebitMinor());
    }

    public BigDecimal totalCredit() {
        return MoneyUtil.toMajor(totalCreditMinor());
    }

    public boolean isBalanced() {
        return totalDebitMinor() == totalCreditMinor() && entries.size() >= 2;
    }
}
