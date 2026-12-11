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
        String status,       // DRAFT, POSTED, VOID
        String preparer,
        String reviewer,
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

    /**
     * 相容舊版 12 參數建構（無傳票名稱）：預設為轉帳傳票。
     * 保留此 overload，使未改動的呼叫端（如 FtsDao）不需修改即可編譯。
     */
    public Voucher(Long id, Long periodId, String voucherNo, String voucherDate,
                   String summary, String status, String preparer, String reviewer,
                   Long reversedId, String createdAt, String postedAt,
                   List<VoucherEntry> entries) {
        this(id, periodId, voucherNo, voucherDate, summary,
                VoucherKind.TRANSFER.displayName(), status, preparer, reviewer,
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
