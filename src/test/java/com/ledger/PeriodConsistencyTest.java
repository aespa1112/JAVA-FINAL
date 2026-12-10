package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.VoucherDao;
import com.ledger.model.Account;
import com.ledger.model.FiscalPeriod;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.ClosingService;
import com.ledger.service.VoucherService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 期間一致性觸發器測試（v6）：資料庫層直接攔截
 * (1) 將傳票移入已結帳期間；(2) 傳票日期與所屬期間年月不一致。
 * 皆以原生 SQL 操作，驗證觸發器本身（不經服務層）即拒絕。
 */
public class PeriodConsistencyTest {

    private static final String TEST_DB_PATH = "data/test_period_consistency.db";

    private VoucherService voucherService;
    private VoucherDao voucherDao;
    private AccountDao accountDao;
    private FiscalPeriodDao periodDao;
    private ClosingService closingService;

    @BeforeEach
    void setUp() throws SQLException, IOException {
        DbManager.closeCurrent();
        Path testDb = Paths.get(TEST_DB_PATH);
        Files.deleteIfExists(testDb);
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));

        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        voucherDao = new VoucherDao();
        accountDao = new AccountDao();
        periodDao = new FiscalPeriodDao();
        AuditDao auditDao = new AuditDao();
        voucherService = new VoucherService(voucherDao, periodDao, auditDao, accountDao);
        closingService = new ClosingService(periodDao, auditDao);
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    private VoucherEntry entry(String accountCode, String debitStr, String creditStr) throws SQLException {
        Account acc = accountDao.findByCode(accountCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account: " + accountCode));
        return new VoucherEntry(0, acc.id(), "測試分錄",
                new BigDecimal(debitStr), new BigDecimal(creditStr));
    }

    private long periodId(int year, int month) throws SQLException {
        try (Connection conn = DbManager.get()) {
            FiscalPeriod p = periodDao.findByYearMonth(conn, year, month).orElseThrow();
            return p.id();
        }
    }

    /** 在 2026-11 過帳一張傳票後結帳該期間；另在 2026-12 留一張草稿。 */
    private Voucher prepareClosedNovember() throws SQLException {
        Voucher nov = voucherService.createDraft("2026-11-05", "十一月傳票", "Amy", List.of(
                entry("1101", "1000.00", "0"),
                entry("4101", "0", "1000.00")));
        voucherService.post(nov.id(), "Bob");
        Voucher dec = voucherService.createDraft("2026-12-05", "十二月草稿", "Amy", List.of(
                entry("1101", "2000.00", "0"),
                entry("4101", "0", "2000.00")));
        closingService.closePeriod(2026, 11, "Bob");
        return dec;
    }

    private boolean triggerExists(String name) throws SQLException {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM sqlite_master WHERE type='trigger' AND name=?")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) == 1;
            }
        }
    }

    @Test
    @DisplayName("P01: v6 期間一致性觸發器存在於資料庫")
    void testP01_TriggersExist() throws SQLException {
        assertTrue(triggerExists("trg_period_locked_update"), "應有 trg_period_locked_update");
        assertTrue(triggerExists("trg_voucher_date_period_insert"), "應有 trg_voucher_date_period_insert");
        assertTrue(triggerExists("trg_voucher_date_period_update"), "應有 trg_voucher_date_period_update");
    }

    @Test
    @DisplayName("P02: 將草稿傳票移入已結帳期間（UPDATE period_id）遭資料庫層拒絕")
    void testP02_MoveIntoClosedPeriodRejected() throws SQLException {
        Voucher decDraft = prepareClosedNovember();
        long closedNovId = periodId(2026, 11);

        // 同步改日期為 11 月，使日期／期間一致，只剩「移入已結帳期間」可攔截。
        SQLException ex = assertThrows(SQLException.class, () -> {
            try (Connection conn = DbManager.get();
                 PreparedStatement ps = conn.prepareStatement(
                         "UPDATE vouchers SET period_id = ?, voucher_date = '2026-11-20' WHERE id = ?")) {
                ps.setLong(1, closedNovId);
                ps.setLong(2, decDraft.id());
                ps.executeUpdate();
            }
        });
        assertTrue(ex.getMessage().contains("已結帳鎖定"),
                "應為期間鎖定觸發器拒絕，實際訊息: " + ex.getMessage());
        // 草稿仍在原期間，未被搬移
        assertEquals("DRAFT", voucherDao.findById(decDraft.id()).orElseThrow().status());
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT period_id FROM vouchers WHERE id = ?")) {
            ps.setLong(1, decDraft.id());
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(periodId(2026, 12), rs.getLong(1), "傳票應仍屬 2026-12 期間");
            }
        }
    }

    @Test
    @DisplayName("P03: 傳票日期與期間年月不一致的 INSERT 遭資料庫層拒絕")
    void testP03_CrossPeriodInsertRejected() throws SQLException {
        prepareClosedNovember();
        long decPeriodId = periodId(2026, 12);

        SQLException ex = assertThrows(SQLException.class, () -> {
            try (Connection conn = DbManager.get();
                 PreparedStatement ps = conn.prepareStatement(
                         "INSERT INTO vouchers (period_id, voucher_no, voucher_date, summary, status, preparer)"
                                 + " VALUES (?, '202612-TEST', '2026-11-20', '跨期傳票', 'DRAFT', 'Amy')")) {
                ps.setLong(1, decPeriodId);
                ps.executeUpdate();
            }
        });
        assertTrue(ex.getMessage().contains("傳票日期"),
                "應為日期／期間一致性觸發器拒絕，實際訊息: " + ex.getMessage());
    }

    @Test
    @DisplayName("P04: 傳票日期改為另一期間（UPDATE voucher_date）遭資料庫層拒絕")
    void testP04_CrossPeriodDateUpdateRejected() throws SQLException {
        Voucher decDraft = prepareClosedNovember();

        SQLException ex = assertThrows(SQLException.class, () -> {
            try (Connection conn = DbManager.get();
                 PreparedStatement ps = conn.prepareStatement(
                         "UPDATE vouchers SET voucher_date = '2026-11-20' WHERE id = ?")) {
                ps.setLong(1, decDraft.id());
                ps.executeUpdate();
            }
        });
        assertTrue(ex.getMessage().contains("傳票日期"),
                "應為日期／期間一致性觸發器拒絕，實際訊息: " + ex.getMessage());
    }

    @Test
    @DisplayName("P05: 日期與期間一致的 INSERT／UPDATE 正常通過，不誤攔合法傳票")
    void testP05_ConsistentInsertAndUpdatePass() throws SQLException {
        prepareClosedNovember();
        long decPeriodId = periodId(2026, 12);

        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO vouchers (period_id, voucher_no, voucher_date, summary, status, preparer)"
                             + " VALUES (?, '202612-OK', '2026-12-15', '合法傳票', 'DRAFT', 'Amy')")) {
            ps.setLong(1, decPeriodId);
            assertEquals(1, ps.executeUpdate(), "日期與期間一致的 INSERT 應成功");
        }
        // 同期間內改日期亦應通過。注意：UPDATE 的 executeUpdate 回傳值會把
        // FTS 觸發器（trg_vouchers_fts_au）對 vouchers_fts 的寫入也計入，
        // 故不以回傳值斷言，改以查詢驗證只有該張傳票的日期被改動。
        try (Connection conn = DbManager.get();
             Statement st = conn.createStatement()) {
            st.executeUpdate(
                    "UPDATE vouchers SET voucher_date = '2026-12-20' WHERE voucher_no = '202612-OK'");
        }
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT voucher_date FROM vouchers WHERE voucher_no = '202612-OK'")) {
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "應找得到該張傳票");
                assertEquals("2026-12-20", rs.getString(1), "同期間內改日期應成功");
                assertFalse(rs.next(), "voucher_no 應唯一");
            }
        }
    }
}
