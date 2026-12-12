package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.BackupService;
import com.ledger.service.ClosingService;
import com.ledger.service.OpeningBalanceService;
import com.ledger.service.VoucherService;
import com.ledger.util.MoneyUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 職責分離（SoD）白名單、期初餘額雙人流程、VOID 作廢流程與 TWD 明確化測試。
 * 角色對照：Admin=ADMIN、Amy=MAKER、Bob/David=CHECKER、Charlie=AUDITOR。
 */
public class SegregationVoidTest {

    private static final String TEST_DB_PATH = "data/test_sod_void.db";
    private static final Path TEST_BACKUP_DIR = Paths.get("target/test-sod-backups");

    private VoucherService voucherService;
    private VoucherDao voucherDao;
    private AccountDao accountDao;
    private AuditDao auditDao;
    private ClosingService closingService;
    private BackupService backupService;
    private OpeningBalanceService openingBalanceService;

    @BeforeEach
    void setUp() throws SQLException, IOException {
        DbManager.closeCurrent();
        Path testDb = Paths.get(TEST_DB_PATH);
        if (Files.exists(testDb)) Files.delete(testDb);
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));
        if (!Files.exists(TEST_BACKUP_DIR)) Files.createDirectories(TEST_BACKUP_DIR);

        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        voucherDao = new VoucherDao();
        accountDao = new AccountDao();
        FiscalPeriodDao periodDao = new FiscalPeriodDao();
        auditDao = new AuditDao();
        voucherService = new VoucherService(voucherDao, periodDao, auditDao, accountDao);
        closingService = new ClosingService(periodDao, auditDao);
        backupService = new BackupService();
        openingBalanceService = new OpeningBalanceService();
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
        if (Files.exists(TEST_BACKUP_DIR)) {
            try (var stream = Files.walk(TEST_BACKUP_DIR)) {
                stream.filter(Files::isRegularFile).forEach(f -> {
                    try { Files.deleteIfExists(f); } catch (Exception ignored) {}
                });
            } catch (Exception ignored) {}
        }
    }

    private VoucherEntry entry(String accountCode, String debitStr, String creditStr) throws SQLException {
        Account acc = accountDao.findByCode(accountCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account: " + accountCode));
        return new VoucherEntry(0, acc.id(), "測試分錄",
                new BigDecimal(debitStr), new BigDecimal(creditStr));
    }

    private List<VoucherEntry> balancedEntries() throws SQLException {
        return List.of(entry("1101", "1000.00", "0"), entry("4101", "0", "1000.00"));
    }

    private Voucher draftByAmy() throws SQLException {
        return voucherService.createDraft("2026-11-05", "測試傳票", "Amy", balancedEntries());
    }

    private Voucher postedByBob() throws SQLException {
        Voucher d = draftByAmy();
        voucherService.post(d.id(), "Bob");
        return voucherDao.findById(d.id()).orElseThrow();
    }

    // ---------- ADMIN：僅人員管理，不得碰會計作業 ----------

    @Test
    @DisplayName("S01: ADMIN 不得建立草稿")
    void adminCannotCreateDraft() throws SQLException {
        assertThrows(BusinessException.class,
                () -> voucherService.createDraft("2026-11-05", "管理員制單", "Admin", balancedEntries()));
    }

    @Test
    @DisplayName("S02: ADMIN 不得修改草稿")
    void adminCannotUpdateDraft() throws SQLException {
        Voucher d = draftByAmy();
        assertThrows(BusinessException.class,
                () -> voucherService.updateDraft(d.id(), "2026-11-05", "管理員修改", "Admin", balancedEntries()));
    }

    @Test
    @DisplayName("S03: ADMIN 不得備份")
    void adminCannotBackup() {
        assertThrows(BusinessException.class,
                () -> backupService.backup(Paths.get(TEST_DB_PATH), TEST_BACKUP_DIR, "Admin"));
    }

    @Test
    @DisplayName("S04: ADMIN 不得過帳、結帳、發起沖銷")
    void adminCannotPostCloseOrReverse() throws SQLException {
        Voucher d = draftByAmy();
        assertThrows(BusinessException.class, () -> voucherService.post(d.id(), "Admin"));
        assertThrows(BusinessException.class, () -> closingService.closePeriod(2026, 11, "Admin"));
        Voucher posted = postedByBob();
        assertThrows(BusinessException.class,
                () -> voucherService.reverse(posted.id(), "管理員沖銷", "Admin"));
    }

    @Test
    @DisplayName("S05: CHECKER 備份成功（白名單對照組）")
    void checkerBackupWorks() throws IOException {
        Path target = backupService.backup(Paths.get(TEST_DB_PATH), TEST_BACKUP_DIR, "Bob");
        assertTrue(Files.exists(target));
    }

    // ---------- AUDITOR：全系統唯讀 ----------

    @Test
    @DisplayName("S06: AUDITOR 不得建立草稿")
    void auditorCannotCreateDraft() throws SQLException {
        assertThrows(BusinessException.class,
                () -> voucherService.createDraft("2026-11-05", "查帳員制單", "Charlie", balancedEntries()));
    }

    @Test
    @DisplayName("S07: AUDITOR 不得過帳、結帳、備份")
    void auditorCannotPostCloseOrBackup() throws SQLException {
        Voucher d = draftByAmy();
        assertThrows(BusinessException.class, () -> voucherService.post(d.id(), "Charlie"));
        assertThrows(BusinessException.class, () -> closingService.closePeriod(2026, 11, "Charlie"));
        assertThrows(BusinessException.class,
                () -> backupService.backup(Paths.get(TEST_DB_PATH), TEST_BACKUP_DIR, "Charlie"));
    }

    // ---------- MAKER / CHECKER 職責分離 ----------

    @Test
    @DisplayName("S08: MAKER 不得過帳自己的傳票（制單人 != 審核人）")
    void makerCannotPostOwnVoucher() throws SQLException {
        Voucher d = draftByAmy();
        assertThrows(BusinessException.class, () -> voucherService.post(d.id(), "Amy"));
    }

    @Test
    @DisplayName("S09: CHECKER 不得建立草稿、不得修改草稿")
    void checkerCannotCreateOrUpdateDraft() throws SQLException {
        assertThrows(BusinessException.class,
                () -> voucherService.createDraft("2026-11-05", "會計師制單", "Bob", balancedEntries()));
        Voucher d = draftByAmy();
        assertThrows(BusinessException.class,
                () -> voucherService.updateDraft(d.id(), "2026-11-05", "會計師修改", "Bob", balancedEntries()));
    }

    @Test
    @DisplayName("S10: MAKER 不得發起紅字沖銷（僅 CHECKER）")
    void makerCannotReverse() throws SQLException {
        Voucher posted = postedByBob();
        assertThrows(BusinessException.class,
                () -> voucherService.reverse(posted.id(), "記帳員沖銷", "Amy"));
    }

    // ---------- 期初餘額：MAKER 草稿 + 不同 CHECKER 過帳 ----------

    private List<OpeningBalanceService.OpeningLine> openingLines() {
        return List.of(
                new OpeningBalanceService.OpeningLine("1101", 10_000_000L, 0, "期初現金"),
                new OpeningBalanceService.OpeningLine("3101", 0, 10_000_000L, "期初股本"));
    }

    @Test
    @DisplayName("S11: 期初餘額 MAKER 建草稿（DRAFT）+ 不同 CHECKER 過帳才生效")
    void openingBalanceMakerDraftCheckerPosts() throws SQLException {
        long id = openingBalanceService.importOpening("2026-01-01", openingLines(), "Amy");
        Voucher draft = voucherDao.findById(id).orElseThrow();
        assertTrue(draft.isDraft(), "期初匯入後應為 DRAFT，不可直接 POSTED");
        assertTrue(draft.summary().contains("[OPENING BALANCE]"));

        // 期初傳票日期 2026-01-01 已逾兩個月登帳期限（P1-04）：
        // 不再以固定理由自動放行，CHECKER 須明確提供例外理由（A2 行為變更）。
        openingBalanceService.postOpeningBalance(id, "Bob", "系統上線期初建置，經核准補登");
        Voucher posted = voucherDao.findById(id).orElseThrow();
        assertTrue(posted.isPosted());
        assertEquals("Bob", posted.reviewer());
    }

    @Test
    @DisplayName("S12: 期初餘額 CHECKER / ADMIN 不得建立草稿；SYSTEM 身分已失效")
    void openingBalanceOnlyMakerCreatesDraft() {
        assertThrows(BusinessException.class,
                () -> openingBalanceService.importOpening("2026-01-01", openingLines(), "Bob"));
        assertThrows(BusinessException.class,
                () -> openingBalanceService.importOpening("2026-01-01", openingLines(), "Admin"));
        assertThrows(BusinessException.class,
                () -> openingBalanceService.importOpening("2026-01-01", openingLines(), "SYSTEM"));
    }

    @Test
    @DisplayName("S13: 期初餘額制單人不得自行過帳")
    void openingBalanceMakerCannotPostOwn() {
        long id = openingBalanceService.importOpening("2026-01-01", openingLines(), "Amy");
        assertThrows(BusinessException.class,
                () -> openingBalanceService.postOpeningBalance(id, "Amy"));
    }

    @Test
    @DisplayName("S14: 期初餘額借貸不平衡仍拒絕")
    void openingBalanceUnbalancedRejected() {
        var bad = List.of(
                new OpeningBalanceService.OpeningLine("1101", 10_000_000L, 0, "期初現金"),
                new OpeningBalanceService.OpeningLine("3101", 0, 9_999_999L, "期初股本"));
        assertThrows(BusinessException.class,
                () -> openingBalanceService.importOpening("2026-01-01", bad, "Amy"));
    }

    @Test
    @DisplayName("S15: 期初餘額同一日期重複匯入仍拒絕（草稿與已過帳皆擋）")
    void openingBalanceDuplicateRejected() {
        openingBalanceService.importOpening("2026-01-01", openingLines(), "Amy");
        assertThrows(BusinessException.class,
                () -> openingBalanceService.importOpening("2026-01-01", openingLines(), "Amy"));
    }

    // ---------- VOID 作廢流程 ----------

    @Test
    @DisplayName("S16: 草稿可由 CHECKER 作廢（理由必填），狀態 VOID 且有審計日誌")
    void draftVoidByCheckerWorks() throws SQLException {
        Voucher d = draftByAmy();
        voucherService.voidDraft(d.id(), "重複製單，作廢", "Bob");

        Voucher voided = voucherDao.findById(d.id()).orElseThrow();
        assertTrue(voided.isVoid());
        assertEquals("Bob", voided.reviewer());
        boolean logged = auditDao.findAll(100).stream()
                .anyMatch(a -> "VOID".equals(a.action())
                        && a.recordId() != null && a.recordId() == d.id()
                        && a.newData() != null && a.newData().contains("重複製單"));
        assertTrue(logged, "作廢應寫入 VOID 審計日誌（含原因）");
    }

    @Test
    @DisplayName("S17: 作廢無理由、MAKER / ADMIN 作廢皆拒絕")
    void voidDraftRequiresReasonAndChecker() throws SQLException {
        Voucher d = draftByAmy();
        assertThrows(BusinessException.class, () -> voucherService.voidDraft(d.id(), null, "Bob"));
        assertThrows(BusinessException.class, () -> voucherService.voidDraft(d.id(), "   ", "Bob"));
        assertThrows(BusinessException.class, () -> voucherService.voidDraft(d.id(), "記帳員作廢", "Amy"));
        assertThrows(BusinessException.class, () -> voucherService.voidDraft(d.id(), "管理員作廢", "Admin"));
        // 被拒後草稿仍為 DRAFT
        assertTrue(voucherDao.findById(d.id()).orElseThrow().isDraft());
    }

    @Test
    @DisplayName("S18: 已過帳傳票不得直接作廢，須以紅字沖銷更正")
    void postedVoucherVoidRejected() throws SQLException {
        Voucher posted = postedByBob();
        BusinessException ex = assertThrows(BusinessException.class,
                () -> voucherService.voidDraft(posted.id(), "想直接作廢已過帳", "Bob"));
        assertTrue(ex.getMessage().contains("紅字沖銷"), "拒絕訊息應指引使用紅字沖銷");
        assertTrue(voucherDao.findById(posted.id()).orElseThrow().isPosted());

        // 對照：紅字沖銷路徑仍可用（CHECKER 發起、第二位 CHECKER 過帳）
        Voucher rev = voucherService.reverse(posted.id(), "更正", "Bob");
        assertTrue(rev.isDraft());
        voucherService.post(rev.id(), "David");
        assertTrue(voucherDao.findById(rev.id()).orElseThrow().isPosted());
    }

    @Test
    @DisplayName("S19: 已作廢傳票不可再過帳、不可重複作廢（VOID 為終態）")
    void voidedDraftCannotBePostedOrRevoided() throws SQLException {
        Voucher d = draftByAmy();
        voucherService.voidDraft(d.id(), "作廢測試", "Bob");
        assertThrows(BusinessException.class, () -> voucherService.post(d.id(), "Bob"));
        assertThrows(BusinessException.class, () -> voucherService.voidDraft(d.id(), "再作廢", "David"));
    }

    // ---------- 幣別 ----------

    @Test
    @DisplayName("S20: TWD 幣別已明確宣告，且 HALF_UP 捨入至分")
    void twdConstantPresent() {
        assertEquals("TWD", MoneyUtil.CURRENCY);
        assertEquals(1L, MoneyUtil.toMinor(new BigDecimal("0.005")));
        assertEquals(100L, MoneyUtil.toMinor(new BigDecimal("1.00")));
    }
}
