package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.OciSourceService;
import com.ledger.service.ReportService;
import com.ledger.service.VoucherService;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.sql.Connection;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * AR 批：OCI 自動來源模組。三來源（FVOCI 評價 3401／外幣換算
 * 3402／精算 3403）差額方向與金額、零差額拒絕、職責分離
 * （MAKER 建草稿、CHECKER 既有 post 過帳）。金額 minor units，
 * 匯率 BigDecimal。
 */
public class BatchArTest {

    private static final String TEST_DB_PATH = "data/test_batch_ar.db";

    private VoucherService voucherService;
    private VoucherDao voucherDao;
    private OciSourceService ociService;
    private ReportService reportService;

    @BeforeEach
    void setUp() throws Exception {
        DbManager.closeCurrent();
        Files.deleteIfExists(Paths.get(TEST_DB_PATH));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));
        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);
        voucherDao = new VoucherDao();
        voucherService = new VoucherService(voucherDao, new FiscalPeriodDao(),
                new AuditDao(), new AccountDao());
        ociService = new OciSourceService();
        reportService = new ReportService();
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    private List<VoucherEntry> entriesOf(long voucherId) throws Exception {
        try (Connection conn = DbManager.get()) {
            return voucherDao.findEntriesByVoucherId(conn, voucherId);
        }
    }

    private static void assertEntry(List<VoucherEntry> entries, String accountCode,
                                    long debitMinor, long creditMinor) {
        VoucherEntry entry = entries.stream()
                .filter(e -> accountCode.equals(e.accountCode()))
                .findFirst().orElseThrow(() -> new AssertionError(
                        "找不到科目 " + accountCode + " 分錄: " + entries));
        assertEquals(debitMinor, entry.debitMinor(), accountCode + " 借方");
        assertEquals(creditMinor, entry.creditMinor(), accountCode + " 貸方");
    }

    @Test
    @DisplayName("AR01: FVOCI 評價差額方向（利益借對方貸3401、損失借3401貸對方）")
    void fvociDifferenceDirection() throws Exception {
        // 帳面 100,000 元、公允價值 108,500 元 → 利益 8,500 元
        Voucher gain = ociService.createFvociValuationDraft(
                "2026-12-31", "Amy", "FVOCI 債券 A", 10_000_000L, 10_850_000L,
                "1101", null);
        assertEquals("DRAFT", gain.status());
        assertTrue(gain.summary().startsWith("【OCI】FVOCI評價："), gain.summary());
        assertTrue(OciSourceService.isOciVoucher(gain));
        var gainEntries = entriesOf(gain.id());
        assertEntry(gainEntries, "1101", 850_000L, 0L);
        assertEntry(gainEntries, "3401", 0L, 850_000L);

        // 帳面 108,500 元、公允價值 100,000 元 → 損失 8,500 元
        Voucher loss = ociService.createFvociValuationDraft(
                "2026-12-31", "Amy", "FVOCI 債券 A", 10_850_000L, 10_000_000L,
                "1101", "期末評價");
        var lossEntries = entriesOf(loss.id());
        assertEntry(lossEntries, "3401", 850_000L, 0L);
        assertEntry(lossEntries, "1101", 0L, 850_000L);

        assertEquals(850_000L, OciSourceService.fvociDifferenceMinor(10_000_000L, 10_850_000L));
        assertEquals(-850_000L, OciSourceService.fvociDifferenceMinor(10_850_000L, 10_000_000L));
    }

    @Test
    @DisplayName("AR02: 外幣換算差額（BigDecimal 匯率、HALF_UP 至分、方向）")
    void fxTranslationDifference() throws Exception {
        // USD 10,000、匯率 31.50 → 32.25：差額 7,500 元 = 750,000 分
        Voucher gain = ociService.createFxTranslationDraft(
                "2026-12-31", "Amy", "USD 子公司",
                new BigDecimal("10000"), new BigDecimal("31.50"),
                new BigDecimal("32.25"), "1122", null);
        assertTrue(gain.summary().startsWith("【OCI】外幣換算："), gain.summary());
        var gainEntries = entriesOf(gain.id());
        assertEntry(gainEntries, "1122", 750_000L, 0L);
        assertEntry(gainEntries, "3402", 0L, 750_000L);

        // 匯率回落 32.25 → 31.50：損失方向
        Voucher loss = ociService.createFxTranslationDraft(
                "2026-12-31", "Amy", "USD 子公司",
                new BigDecimal("10000"), new BigDecimal("32.25"),
                new BigDecimal("31.50"), "1122", null);
        var lossEntries = entriesOf(loss.id());
        assertEntry(lossEntries, "3402", 750_000L, 0L);
        assertEntry(lossEntries, "1122", 0L, 750_000L);

        // HALF_UP 至分：1 × 0.005 × 100 = 0.5 分 → 1 分
        assertEquals(1L, OciSourceService.fxDifferenceMinor(
                BigDecimal.ONE, new BigDecimal("30.000"), new BigDecimal("30.005")));
        assertEquals(750_000L, OciSourceService.fxDifferenceMinor(
                new BigDecimal("10000"), new BigDecimal("31.50"), new BigDecimal("32.25")));
    }

    @Test
    @DisplayName("AR03: 精算損益正負方向（利益貸3403、損失借3403）")
    void actuarialDirection() throws Exception {
        Voucher gain = ociService.createActuarialDraft(
                "2026-12-31", "Amy", "確定福利計畫", 320_000L, "2122", null);
        assertTrue(gain.summary().startsWith("【OCI】精算再衡量："), gain.summary());
        var gainEntries = entriesOf(gain.id());
        assertEntry(gainEntries, "2122", 320_000L, 0L);
        assertEntry(gainEntries, "3403", 0L, 320_000L);

        Voucher loss = ociService.createActuarialDraft(
                "2026-12-31", "Amy", "確定福利計畫", -180_000L, "2122", null);
        var lossEntries = entriesOf(loss.id());
        assertEntry(lossEntries, "3403", 180_000L, 0L);
        assertEntry(lossEntries, "2122", 0L, 180_000L);
    }

    @Test
    @DisplayName("AR04: 零差額與非法輸入拒絕（不建草稿）")
    void zeroDifferenceRejected() throws Exception {
        long before = voucherDao.countAll();
        assertThrows(BusinessException.class, () -> ociService.createFvociValuationDraft(
                "2026-12-31", "Amy", "資產", 100_000L, 100_000L, "1101", null));
        assertThrows(BusinessException.class, () -> ociService.createFxTranslationDraft(
                "2026-12-31", "Amy", "USD", new BigDecimal("1000"),
                new BigDecimal("31.5"), new BigDecimal("31.5"), "1122", null));
        assertThrows(BusinessException.class, () -> ociService.createActuarialDraft(
                "2026-12-31", "Amy", "計畫", 0L, "2122", null));
        // 對方科目不得為 OCI 科目
        assertThrows(BusinessException.class, () -> ociService.createActuarialDraft(
                "2026-12-31", "Amy", "計畫", 1000L, "3401", null));
        // 標識必填、匯率須為正
        assertThrows(BusinessException.class, () -> ociService.createFvociValuationDraft(
                "2026-12-31", "Amy", " ", 100_000L, 110_000L, "1101", null));
        assertThrows(BusinessException.class, () -> ociService.createFxTranslationDraft(
                "2026-12-31", "Amy", "USD", new BigDecimal("1000"),
                BigDecimal.ZERO, new BigDecimal("31.5"), "1122", null));
        assertEquals(before, voucherDao.countAll(), "拒絕時不得建立草稿");
    }

    @Test
    @DisplayName("AR05: 職責分離（MAKER 建、CHECKER 過帳計入 OCI；CHECKER 不得建、MAKER 不得過）")
    void segregationOfDuties() throws Exception {
        // CHECKER 不得建 OCI 草稿
        assertThrows(Exception.class, () -> ociService.createActuarialDraft(
                "2026-12-31", "Bob", "計畫", 100_000L, "2122", null));

        Voucher draft = ociService.createFvociValuationDraft(
                "2026-12-31", "Amy", "FVOCI 股票 B", 5_000_000L, 5_600_000L,
                "1101", null);
        assertEquals("DRAFT", draft.status());
        assertEquals("Amy", draft.preparer());

        // MAKER（制單人）不得自行過帳
        assertThrows(Exception.class, () -> voucherService.post(draft.id(), "Amy"));

        // CHECKER 以既有 post 過帳，計入 OCI 報表
        voucherService.post(draft.id(), "Bob");
        Voucher posted = voucherDao.findById(draft.id()).orElseThrow();
        assertEquals("POSTED", posted.status());
        assertEquals("Bob", posted.reviewer());
        var equity = reportService.getEquityChanges("2026-01-01", "2026-12-31");
        long oci = equity.stream().filter(i -> "OCI".equals(i.code()))
                .mapToLong(i -> i.amountMinor()).findFirst().orElse(0L);
        assertEquals(600_000L, oci, "過帳後 OCI 應為 3401 貸方淨額 6,000 元");
    }
}
