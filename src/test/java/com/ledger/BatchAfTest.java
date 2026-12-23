package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.ReportNoteDao.NoteType;
import com.ledger.dao.VoucherDao;
import com.ledger.model.Account;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.AdjustmentService;
import com.ledger.service.ReportNoteService;
import com.ledger.service.VoucherService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Batch AF：應計收入／預收實現 UI 入口之服務路徑（1125／2135）、
 * 逾期草稿清單（>7 天、唯讀）、附註缺漏警告（必填四類、警告不阻擋、
 * 審計 NOTE_MISSING_WARNING）。
 */
public class BatchAfTest {

    private static final String TEST_DB_PATH = "data/test_batch_af.db";

    private VoucherService voucherService;
    private AdjustmentService adjustmentService;
    private ReportNoteService noteService;
    private AccountDao accountDao;

    @BeforeEach
    void setUp() throws SQLException, java.io.IOException {
        DbManager.closeCurrent();
        Path testDb = Paths.get(TEST_DB_PATH);
        if (Files.exists(testDb)) {
            Files.delete(testDb);
        }
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));

        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        accountDao = new AccountDao();
        voucherService = new VoucherService(new VoucherDao(), new FiscalPeriodDao(),
                new AuditDao(), accountDao);
        adjustmentService = new AdjustmentService(voucherService, accountDao);
        noteService = new ReportNoteService();
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    private Account account(String code) throws SQLException {
        return accountDao.findAll().stream()
                .filter(a -> code.equals(a.code())).findFirst().orElseThrow();
    }

    private Voucher simpleDraft(String date, String summary) throws SQLException {
        Account debit = account("1122");
        Account credit = account("4101");
        return voucherService.createDraft(date, summary, "Amy", List.of(
                new VoucherEntry(1, debit.id(), "借", 100_000L, 0),
                new VoucherEntry(2, credit.id(), "貸", 0, 100_000L)));
    }

    private void backdateCreatedAt(long voucherId, LocalDate created) throws SQLException {
        try (Connection conn = DbManager.get();
             var ps = conn.prepareStatement(
                     "UPDATE vouchers SET created_at = ? WHERE id = ?")) {
            ps.setString(1, created + " 09:00:00");
            ps.setLong(2, voucherId);
            ps.executeUpdate();
        }
    }

    @Test
    @DisplayName("AF01: 應計收入借 1125 合約資產建草稿，CHECKER 過帳、制單人不得自過")
    void testAF01_AccruedRevenueContractAsset() throws SQLException {
        Voucher draft = adjustmentService.createAccruedRevenueDraft(
                "2041-03-31", "Amy", AdjustmentService.DEFAULT_CONTRACT_ASSET_CODE,
                "4101", 300_000L, "勞務已提供未具無條件收款權");
        assertEquals("DRAFT", draft.status());
        assertEquals(account("1125").id(), draft.entries().get(0).accountId());
        assertThrows(Exception.class,
                () -> adjustmentService.postAdjustment(draft.id(), "Amy"),
                "制單人不得自行過帳（職責分離）");
        adjustmentService.postAdjustment(draft.id(), "Bob");
    }

    @Test
    @DisplayName("AF02: 預收實現借 2135 合約負債建草稿")
    void testAF02_UnearnedRevenueContractLiability() throws SQLException {
        Voucher draft = adjustmentService.createUnearnedRevenueDraft(
                "2041-03-31", "Amy", AdjustmentService.DEFAULT_CONTRACT_LIABILITY_CODE,
                "4101", 800_000L, "預收收入實現");
        assertEquals("DRAFT", draft.status());
        assertEquals(account("2135").id(), draft.entries().get(0).accountId());
        assertEquals(800_000L, draft.totalDebitMinor());
        assertEquals(800_000L, draft.totalCreditMinor());
    }

    @Test
    @DisplayName("AF03: 逾期草稿清單——超過 7 天列入、恰 7 天與已過帳不列、唯讀不改狀態")
    void testAF03_OverdueDrafts() throws SQLException {
        LocalDate asOf = LocalDate.of(2041, 4, 20);
        Voucher overdue = simpleDraft("2041-04-01", "逾期草稿");
        Voucher boundary = simpleDraft("2041-04-02", "恰七天草稿");
        Voucher postedOld = simpleDraft("2041-04-03", "已過帳舊草稿");
        backdateCreatedAt(overdue.id(), asOf.minusDays(8));
        backdateCreatedAt(boundary.id(), asOf.minusDays(7));
        backdateCreatedAt(postedOld.id(), asOf.minusDays(30));
        voucherService.post(postedOld.id(), "Bob");

        List<VoucherService.OverdueDraft> list = voucherService.listOverdueDrafts(asOf);
        assertEquals(1, list.size());
        assertEquals(overdue.id(), list.get(0).voucher().id());
        assertEquals(8, list.get(0).ageDays());
        assertEquals("DRAFT", list.get(0).voucher().status(), "唯讀查詢不改變狀態");
    }

    @Test
    @DisplayName("AF04: 附註全缺時必填四類全列缺漏，警告明示清單")
    void testAF04_MissingNotesAll() {
        List<NoteType> missing = noteService.missingRequiredNoteTypes(2041);
        assertEquals(ReportNoteService.REQUIRED_NOTE_TYPES, missing);
        String warning = noteService.missingNoteWarning(2041).orElseThrow();
        for (NoteType type : ReportNoteService.REQUIRED_NOTE_TYPES) {
            assertTrue(warning.contains(type.label()), "警告應明示 " + type.label());
        }
        assertTrue(warning.contains("不阻擋"));
    }

    @Test
    @DisplayName("AF05: 補齊必填四類後無警告；事項型四類缺漏不警告")
    void testAF05_RequiredSavedNoWarning() {
        for (NoteType type : ReportNoteService.REQUIRED_NOTE_TYPES) {
            noteService.saveNote(2041, type.code(), type.label(), "附註內容。", "Amy");
        }
        assertTrue(noteService.missingRequiredNoteTypes(2041).isEmpty());
        assertTrue(noteService.missingNoteWarning(2041).isEmpty(),
                "或有負債／期後事項／OCI／其他未填不應警告");
    }

    @Test
    @DisplayName("AF06: 缺漏警告寫入審計 NOTE_MISSING_WARNING，齊全時不寫")
    void testAF06_MissingNoteWarningAudit() throws SQLException {
        assertTrue(noteService.recordMissingNoteWarning(2041, "Amy", "年結").isPresent());
        assertEquals(1, countAudit("NOTE_MISSING_WARNING"));
        for (NoteType type : ReportNoteService.REQUIRED_NOTE_TYPES) {
            noteService.saveNote(2041, type.code(), type.label(), "附註內容。", "Amy");
        }
        assertTrue(noteService.recordMissingNoteWarning(2041, "Amy", "報表匯出").isEmpty());
        assertEquals(1, countAudit("NOTE_MISSING_WARNING"), "齊全時不新增審計");
    }

    private int countAudit(String action) throws SQLException {
        try (Connection conn = DbManager.get();
             var ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM audit_log WHERE action = ?")) {
            ps.setString(1, action);
            try (var rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }
}
