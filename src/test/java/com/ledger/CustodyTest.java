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
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P0-02 另行保管索引測試：登記保管、編號唯一、調閱登記；
 * v12 H1 作廢更正（CU-05 起）：原列 VOID 保留、新列 supersedes、
 * CHECKER-only、沿用編號、VOID 列不可調閱。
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

    private int auditCount(String action, long recordId) throws SQLException {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT COUNT(*) FROM audit_log WHERE action = ? AND record_id = ?")) {
            ps.setString(1, action);
            ps.setLong(2, recordId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    @Test
    @DisplayName("CU-05: 作廢更正成功，原列 VOID 保留、新列 supersedes，預設查詢僅見新列、歷史見兩列、審計有紀錄")
    void testCu05_CorrectCustodySuccess() throws SQLException {
        Voucher v = draftVoucher();
        String today = LocalDate.now().toString();
        CustodyRecord original = custodyService.registerCustody(
                v.id(), null, "Amy", "憑證櫃 A-3", today, "CUS-2026-0005", "原備註", "Amy");
        assertEquals("ACTIVE", original.status());
        assertNull(original.supersedesId());

        CustodyRecord created = custodyService.correctCustody(
                original.id(), "保管處所誤植", "Amy", "憑證櫃 B-1", today,
                "CUS-2026-0005B", "更正後備註", "Bob");
        assertTrue(created.id() > original.id());
        assertEquals("ACTIVE", created.status());
        assertEquals(original.id(), created.supersedesId());
        assertEquals(v.id(), created.voucherId(), "對應傳票沿用原列");
        assertEquals("憑證櫃 B-1", created.storageLocation());

        List<CustodyRecord> active = custodyService.listByVoucher(v.id());
        assertEquals(1, active.size(), "預設查詢僅回 ACTIVE 列");
        assertEquals(created.id(), active.get(0).id());
        assertEquals(1, custodyService.listAll().size());

        List<CustodyRecord> history = custodyService.listByVoucherIncludingVoid(v.id());
        assertEquals(2, history.size(), "歷史查詢見 ACTIVE＋VOID 兩列");
        CustodyRecord voided = history.stream()
                .filter(r -> r.id() == original.id()).findFirst().orElseThrow();
        assertEquals("VOID", voided.status());
        assertEquals("保管處所誤植", voided.voidReason());
        assertEquals("Bob", voided.voidedBy());
        assertNotNull(voided.voidedAt());
        assertEquals(2, custodyService.listAllIncludingVoid().size());
        assertEquals(1, auditCount("CUSTODY_VOID_CORRECT", created.id()));
    }

    @Test
    @DisplayName("CU-06: 作廢更正僅 CHECKER，MAKER／AUDITOR／ADMIN 拒絕；理由必填")
    void testCu06_CorrectCustodyCheckerOnly() throws SQLException {
        Voucher v = draftVoucher();
        String today = LocalDate.now().toString();
        CustodyRecord original = custodyService.registerCustody(
                v.id(), null, "Amy", "憑證櫃 A-3", today, "CUS-2026-0006", null, "Amy");
        for (String operator : new String[]{"Amy", "Charlie", "Admin"}) {
            assertThrows(BusinessException.class,
                    () -> custodyService.correctCustody(original.id(), "誤植",
                            "Amy", "憑證櫃 B-1", today, "CUS-2026-0006", null, operator),
                    operator + " 不可作廢更正保管");
        }
        assertThrows(BusinessException.class,
                () -> custodyService.correctCustody(original.id(), " ",
                        "Amy", "憑證櫃 B-1", today, "CUS-2026-0006", null, "Bob"),
                "作廢理由必填");
        assertEquals(1, custodyService.listByVoucher(v.id()).size(), "拒絕後原列仍有效");
        assertEquals(original.id(), custodyService.listByVoucher(v.id()).get(0).id());
    }

    @Test
    @DisplayName("CU-07: 已作廢紀錄不可重複作廢更正")
    void testCu07_CorrectVoidedCustodyRejected() throws SQLException {
        Voucher v = draftVoucher();
        String today = LocalDate.now().toString();
        CustodyRecord original = custodyService.registerCustody(
                v.id(), null, "Amy", "憑證櫃 A-3", today, "CUS-2026-0007", null, "Amy");
        custodyService.correctCustody(original.id(), "誤植", "Amy", "憑證櫃 B-1",
                today, "CUS-2026-0007B", null, "Bob");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> custodyService.correctCustody(original.id(), "再次更正",
                        "Amy", "憑證櫃 C-1", today, "CUS-2026-0007C", null, "Bob"));
        assertTrue(ex.getMessage().contains("已作廢"), ex.getMessage());
    }

    @Test
    @DisplayName("CU-08: 作廢更正沿用同一保管編號重登成功（partial unique 僅擋 ACTIVE）")
    void testCu08_CorrectCustodyReusesCustodyNo() throws SQLException {
        Voucher v = draftVoucher();
        String today = LocalDate.now().toString();
        CustodyRecord original = custodyService.registerCustody(
                v.id(), null, "Amy", "憑證櫃 A-3", today, "CUS-2026-0008", null, "Amy");
        CustodyRecord created = custodyService.correctCustody(
                original.id(), "保管人誤植", "Bob", "憑證櫃 A-3", today,
                "CUS-2026-0008", null, "Bob");
        assertEquals("CUS-2026-0008", created.custodyNo());
        assertEquals("Bob", created.custodian());
        assertEquals(1, custodyService.listByVoucher(v.id()).size());
        assertEquals(2, custodyService.listByVoucherIncludingVoid(v.id()).size());
    }

    @Test
    @DisplayName("CU-09: 作廢更正新編號與其他 ACTIVE 列衝突拒絕，原列仍有效")
    void testCu09_CorrectCustodyConflictRejected() throws SQLException {
        Voucher v = draftVoucher();
        String today = LocalDate.now().toString();
        CustodyRecord first = custodyService.registerCustody(
                v.id(), null, "Amy", "憑證櫃 A-3", today, "CUS-2026-0009A", null, "Amy");
        custodyService.registerCustody(
                v.id(), null, "Amy", "憑證櫃 B-1", today, "CUS-2026-0009B", null, "Amy");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> custodyService.correctCustody(first.id(), "誤植",
                        "Amy", "憑證櫃 C-1", today, "CUS-2026-0009B", null, "Bob"));
        assertTrue(ex.getMessage().contains("已存在"), ex.getMessage());
        assertEquals(2, custodyService.listByVoucher(v.id()).size(), "衝突拒絕後兩列皆仍有效");
    }

    @Test
    @DisplayName("CU-10: 已作廢紀錄不可登記調閱，更正後紀錄可調閱")
    void testCu10_RecordAccessOnVoidRejected() throws SQLException {
        Voucher v = draftVoucher();
        String today = LocalDate.now().toString();
        CustodyRecord original = custodyService.registerCustody(
                v.id(), null, "Amy", "憑證櫃 A-3", today, "CUS-2026-0010", null, "Amy");
        CustodyRecord created = custodyService.correctCustody(
                original.id(), "誤植", "Amy", "憑證櫃 B-1", today,
                "CUS-2026-0010", null, "Bob");
        BusinessException ex = assertThrows(BusinessException.class,
                () -> custodyService.recordAccess(original.id(), "Charlie", "年度查核調閱", "Charlie"));
        assertTrue(ex.getMessage().contains("已作廢"), ex.getMessage());
        var access = custodyService.recordAccess(created.id(), "Charlie", "年度查核調閱", "Charlie");
        assertTrue(access.id() > 0);
        assertEquals(1, custodyService.listAccess(created.id()).size());
        assertEquals(0, custodyService.listAccess(original.id()).size());
    }
}
