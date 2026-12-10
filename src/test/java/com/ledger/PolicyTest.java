package com.ledger;

import com.ledger.dao.AccountDao;
import com.ledger.dao.AccountQueryService;
import com.ledger.policy.ClosingPolicy;
import com.ledger.policy.RetentionPolicy;
import com.ledger.policy.TaxPolicy;
import com.ledger.service.VoucherCommandService;
import com.ledger.service.VoucherService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Policy 物件單元測試（純計算，不碰資料庫）：
 * 驗證 RetentionPolicy／TaxPolicy／ClosingPolicy 的值與公式
 * 與舊版硬編碼完全一致；任一值漂移即失敗。
 */
public class PolicyTest {

    // ================= TaxPolicy =================

    @Test
    @DisplayName("POL-01: 營業稅率 5%、拆分分母 105、分子 5、小數 2 位、HALF_UP")
    void testTax01_Constants() {
        assertEquals(new BigDecimal("0.05"), TaxPolicy.VAT_RATE);
        assertEquals(new BigDecimal("105"), TaxPolicy.GROSS_DIVISOR);
        assertEquals(new BigDecimal("5"), TaxPolicy.VAT_NUMERATOR);
        assertEquals(2, TaxPolicy.SCALE);
        assertEquals(RoundingMode.HALF_UP, TaxPolicy.ROUNDING);
        // DEFAULT 實例的值必須與靜態常數一致（防漂移）。
        assertEquals(TaxPolicy.VAT_RATE, TaxPolicy.DEFAULT.vatRate());
        assertEquals(TaxPolicy.GROSS_DIVISOR, TaxPolicy.DEFAULT.grossDivisor());
        assertEquals(TaxPolicy.VAT_NUMERATOR, TaxPolicy.DEFAULT.vatNumerator());
        assertEquals(TaxPolicy.SCALE, TaxPolicy.DEFAULT.scale());
        assertEquals(TaxPolicy.ROUNDING, TaxPolicy.DEFAULT.rounding());
    }

    @Test
    @DisplayName("POL-02: 含稅 105,000 → 淨額 100,000＋稅額 5,000")
    void testTax02_Split105000() {
        TaxPolicy.Split split = TaxPolicy.DEFAULT.split(new BigDecimal("105000"));
        assertEquals(new BigDecimal("105000.00"), split.grossAmount());
        assertEquals(new BigDecimal("100000.00"), split.netAmount());
        assertEquals(new BigDecimal("5000.00"), split.vatAmount());
        assertEquals(split.grossAmount(), split.netAmount().add(split.vatAmount()),
                "淨額＋稅額必須等於含稅總額，分毫不差");
    }

    @Test
    @DisplayName("POL-03: 含稅 1,000 → 稅額 47.62、淨額 952.38（HALF_UP 至分）")
    void testTax03_SplitRounding() {
        TaxPolicy.Split split = TaxPolicy.DEFAULT.split(new BigDecimal("1000"));
        assertEquals(new BigDecimal("47.62"), split.vatAmount(), "1,000×5/105=47.619…應進位為 47.62");
        assertEquals(new BigDecimal("952.38"), split.netAmount());
        assertEquals(split.grossAmount(), split.netAmount().add(split.vatAmount()));
    }

    @Test
    @DisplayName("POL-04: 拆分拒絕空值、零與負數含稅金額")
    void testTax04_SplitRejectsInvalidGross() {
        assertThrows(IllegalArgumentException.class, () -> TaxPolicy.DEFAULT.split(null));
        assertThrows(IllegalArgumentException.class, () -> TaxPolicy.DEFAULT.split(BigDecimal.ZERO));
        assertThrows(IllegalArgumentException.class, () -> TaxPolicy.DEFAULT.split(new BigDecimal("-100")));
    }

    // ================= RetentionPolicy =================

    @Test
    @DisplayName("POL-05: 保存年數 憑證 5 年、帳簿／報表／審計日誌 10 年（商業會計法第 38 條）")
    void testRetention01_Years() {
        assertEquals(5, RetentionPolicy.VOUCHER_YEARS);
        assertEquals(10, RetentionPolicy.BOOK_YEARS);
        assertEquals(10, RetentionPolicy.REPORT_YEARS);
        assertEquals(10, RetentionPolicy.AUDIT_LOG_YEARS);
        assertEquals(5, RetentionPolicy.DEFAULT.retentionYears("VOUCHER"));
        assertEquals(10, RetentionPolicy.DEFAULT.retentionYears("BOOK"));
        assertEquals(10, RetentionPolicy.DEFAULT.retentionYears("REPORT"));
        assertEquals(10, RetentionPolicy.DEFAULT.retentionYears("AUDIT_LOG"));
    }

    @Test
    @DisplayName("POL-06: 會計年度終了日為該年 12 月 31 日")
    void testRetention02_FiscalYearEnd() {
        assertEquals(LocalDate.of(2025, 12, 31), RetentionPolicy.fiscalYearEnd(2025));
        assertEquals(LocalDate.of(2020, 12, 31), RetentionPolicy.fiscalYearEnd(2020));
    }

    @Test
    @DisplayName("POL-07: 屆滿日＝年度終了日＋保存年數（憑證 2025→2030-12-31；帳簿 2020→2030-12-31）")
    void testRetention03_ExpiryDate() {
        assertEquals(LocalDate.of(2030, 12, 31), RetentionPolicy.DEFAULT.expiryDate("VOUCHER", 2025));
        assertEquals(LocalDate.of(2030, 12, 31), RetentionPolicy.DEFAULT.expiryDate("BOOK", 2020));
        assertEquals(LocalDate.of(2035, 12, 31), RetentionPolicy.DEFAULT.expiryDate("REPORT", 2025));
    }

    @Test
    @DisplayName("POL-08: 屆滿須嚴格晚於屆滿日：2030-12-31 不合格，2031-01-01 合格")
    void testRetention04_EligibilityBoundary() {
        assertFalse(RetentionPolicy.DEFAULT.isEligible("VOUCHER", 2025, LocalDate.of(2030, 12, 31)));
        assertTrue(RetentionPolicy.DEFAULT.isEligible("VOUCHER", 2025, LocalDate.of(2031, 1, 1)));
        assertFalse(RetentionPolicy.DEFAULT.isEligible("BOOK", 2020, LocalDate.of(2030, 12, 31)));
        assertTrue(RetentionPolicy.DEFAULT.isEligible("BOOK", 2020, LocalDate.of(2031, 1, 1)));
    }

    @Test
    @DisplayName("POL-09: 未知資料類型一律拋錯（fail-closed，不預設年數）")
    void testRetention05_UnknownTypeThrows() {
        assertThrows(IllegalArgumentException.class,
                () -> RetentionPolicy.DEFAULT.retentionYears("UNKNOWN"));
        assertThrows(IllegalArgumentException.class,
                () -> RetentionPolicy.DEFAULT.isEligible("UNKNOWN", 2025, LocalDate.of(2031, 1, 1)));
    }

    @Test
    @DisplayName("POL-10: Policy 建構拒絕空 map 與不大於零的年數")
    void testRetention06_ConstructorValidation() {
        assertThrows(IllegalArgumentException.class, () -> new RetentionPolicy(Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new RetentionPolicy(Map.of("VOUCHER", 0)));
    }

    // ================= ClosingPolicy =================

    @Test
    @DisplayName("POL-11: 年結須完整 12 個月，其中 1–11 月須事前結帳")
    void testClosing01_MonthRules() {
        assertEquals(12, ClosingPolicy.REQUIRED_MONTHS);
        assertEquals(11, ClosingPolicy.MONTHS_REQUIRING_PRIOR_CLOSE);
        assertEquals(12, ClosingPolicy.DEFAULT.requiredMonths());
        assertEquals(11, ClosingPolicy.DEFAULT.monthsRequiringPriorClose());
        for (int m = 1; m <= 11; m++) {
            assertTrue(ClosingPolicy.DEFAULT.monthRequiresPriorClose(m), m + " 月須事前結帳");
        }
        assertFalse(ClosingPolicy.DEFAULT.monthRequiresPriorClose(12),
                "12 月由結帳流程自行處理，不要求事前結帳");
        assertFalse(ClosingPolicy.DEFAULT.monthRequiresPriorClose(0));
        assertFalse(ClosingPolicy.DEFAULT.monthRequiresPriorClose(13));
    }

    @Test
    @DisplayName("POL-12: 年結狀態字串 CLOSED／DRAFT／POSTED")
    void testClosing02_StatusStrings() {
        assertEquals("CLOSED", ClosingPolicy.CLOSED_STATUS);
        assertEquals("DRAFT", ClosingPolicy.DRAFT_STATUS);
        assertEquals("POSTED", ClosingPolicy.POSTED_STATUS);
        assertEquals("CLOSED", ClosingPolicy.DEFAULT.closedStatus());
        assertEquals("DRAFT", ClosingPolicy.DEFAULT.draftStatus());
        assertEquals("POSTED", ClosingPolicy.DEFAULT.postedStatus());
    }

    @Test
    @DisplayName("POL-13: ClosingPolicy 建構拒絕不合法月數")
    void testClosing03_ConstructorValidation() {
        assertThrows(IllegalArgumentException.class,
                () -> new ClosingPolicy(0, 0, "CLOSED", "DRAFT", "POSTED"));
        assertThrows(IllegalArgumentException.class,
                () -> new ClosingPolicy(12, 12, "CLOSED", "DRAFT", "POSTED"));
    }

    // ================= 介面接線 =================

    @Test
    @DisplayName("POL-14: VoucherService 實作 VoucherCommandService；AccountDao 實作 AccountQueryService")
    void testWiring01_InterfacesImplemented() {
        assertTrue(new VoucherService() instanceof VoucherCommandService);
        assertTrue(new AccountDao() instanceof AccountQueryService);
    }
}
