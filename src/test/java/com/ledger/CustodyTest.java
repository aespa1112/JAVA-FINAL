package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.CustodyDao.CustodyRecord;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.CustodyService;
import com.ledger.service.VoucherService;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P0-02 另行保管索引測試：登記保管、編號唯一、調閱登記。
 */
public class CustodyTest {

    private static final String TEST_DB_PATH = "data/test_custody.db";

    private CustodyService custodyService;
    private VoucherService voucherService;
    private AccountDao accountDao;

    @BeforeEach
    void setUp() throws SQLException, IOException {
        DbManager.closeCurrent();
        Files.deleteIfExists(Paths.get(TEST_DB_PATH));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));
        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        accountDao = new AccountDao();
        voucherService = new VoucherService(
                new com.ledger.dao.VoucherDao(), new FiscalPeriodDao(), new AuditDao(), accountDao);
        custodyService = new CustodyService();
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    private Voucher draftVoucher() throws SQLException {
        Account cash = accountDao.findByCode("1101").orElseThrow();
        Account rev = accountDao.findByCode("4101").orElseThrow();
        return voucherService.createDraft(LocalDate.now().toString(), "保管測試傳票", "Amy", List.of(
                new VoucherEntry(0, cash.id(), "測試分錄", new BigDecimal("1000.00"), BigDecimal.ZERO),
                new VoucherEntry(0, rev.id(), "測試分錄", BigDecimal.ZERO, new BigDecimal("1000.00"))));
    }

    @Test
    @DisplayName("CU-01: 登記保管成功，欄位完整往返")
    void testCu01_RegisterCustody() throws SQLException {
        Voucher v = draftVoucher();
        CustodyRecord rec = custodyService.registerCustody(
                v.id(), null, "Amy", "憑證櫃 A-3", LocalDate.now().toString(),
                "CUS-2026-0001", "發票正本另存", "Amy");
        assertTrue(rec.id() > 0);
        assertEquals(v.id(), rec.voucherId());
        assertEquals("Amy", rec.custodian());
        assertEquals("憑證櫃 A-3", rec.storageLocation());
        assertEquals("CUS-2026-0001", rec.custodyNo());

        List<CustodyRecord> byVoucher = custodyService.listByVoucher(v.id());
        assertEquals(1, byVoucher.size());
        assertEquals("CUS-2026-0001", byVoucher.get(0).custodyNo());
    }

    @Test
    @DisplayName("CU-02: 保管編號重複登記報錯")
    void testCu02_DuplicateCustodyNoRejected() throws SQLException {
        Voucher v = draftVoucher();
        custodyService.registerCustody(v.id(), null, "Amy", "憑證櫃 A-3",
                LocalDate.now().toString(), "CUS-2026-0002", null, "Amy");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> custodyService.registerCustody(v.id(), null, "Bob", "憑證櫃 B-1",
                        LocalDate.now().toString(), "CUS-2026-0002", null, "Bob"));
        assertTrue(ex.getMessage().contains("已存在"), ex.getMessage());
    }

    @Test
    @DisplayName("CU-03: 必填欄位缺失報錯；未對應傳票或附件報錯；AUDITOR 不可登記")
    void testCu03_RegisterValidation() throws SQLException {
        Voucher v = draftVoucher();
        String today = LocalDate.now().toString();
        assertThrows(BusinessException.class,
                () -> custodyService.registerCustody(null, null, "Amy", "櫃", today, "CUS-2026-0003", null, "Amy"));
        assertThrows(BusinessException.class,
                () -> custodyService.registerCustody(v.id(), null, " ", "櫃", today, "CUS-2026-0003", null, "Amy"));
        assertThrows(BusinessException.class,
                () -> custodyService.registerCustody(v.id(), null, "Amy", " ", today, "CUS-2026-0003", null, "Amy"));
        assertThrows(BusinessException.class,
                () -> custodyService.registerCustody(v.id(), null, "Amy", "櫃", "2026/01/01", "CUS-2026-0003", null, "Amy"));
        assertThrows(BusinessException.class,
                () -> custodyService.registerCustody(v.id(), null, "Amy", "櫃", today, " ", null, "Amy"));
        assertThrows(BusinessException.class,
                () -> custodyService.registerCustody(v.id(), null, "Amy", "櫃", today, "CUS-2026-0003", null, "Charlie"),
                "AUDITOR 不可登記保管");
    }

    @Test
    @DisplayName("CU-04: 調閱登記寫入調閱紀錄，事由必填、未知保管紀錄報錯")
    void testCu04_RecordAccess() throws SQLException {
        Voucher v = draftVoucher();
        CustodyRecord rec = custodyService.registerCustody(
                v.id(), null, "Amy", "憑證櫃 A-3", LocalDate.now().toString(),
                "CUS-2026-0004", null, "Amy");

        var access = custodyService.recordAccess(rec.id(), "Charlie", "年度查核調閱", "Charlie");
        assertTrue(access.id() > 0);
        assertEquals("Charlie", access.accessedBy());
        assertEquals("年度查核調閱", access.purpose());
        assertNotNull(access.accessedAt());

        var history = custodyService.listAccess(rec.id());
        assertEquals(1, history.size());
        assertEquals("年度查核調閱", history.get(0).purpose());

        assertThrows(BusinessException.class,
                () -> custodyService.recordAccess(rec.id(), "Charlie", " ", "Charlie"));
        assertThrows(BusinessException.class,
                () -> custodyService.recordAccess(999999L, "Charlie", "查無此紀錄", "Charlie"));
    }
}
