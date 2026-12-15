package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.config.TenantSecurityService;
import com.ledger.service.AuthService;
import com.ledger.service.BackupService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * H2 連線租賃涵蓋直連＋上限／逾時回收測試（2026-12-14）。
 *
 * <p>覆蓋：同時租賃上限拒絕與釋放後可再開、逾時回收（開啟前掃描＋
 * LEASE_TIMEOUT_RECLAIMED 審計）、BACKUP 豁免逾時回收、輔助租賃
 * （TENANT_AUTH／USER_AUTH／BACKUP）記帳與三服務路徑不洩漏、輔助
 * 入口路徑邊界（不得繞過授權開啟帳套庫／系統庫）、closeCurrent／
 * closeAllTenants 不誤關輔助租賃。</p>
 *
 * <p>租賃計數為全域狀態：斷言一律用相對基準值；上限／逾時以測試接縫
 * （{@code DbManager.maxLeasesOverrideForTest}／
 * {@code leaseTimeoutOverrideForTest}，僅測試模式生效）調整，每測試
 * 於 finally／tearDown 還原；所有開啟的連線皆關閉，避免污染後續測試。</p>
 */
public class LeaseLimitTest {

    private static final String TEST_DB = "data/test_lease_limit.db";

    @BeforeEach
    void setUp() throws Exception {
        System.setProperty("ledger.test", "true");
        DbManager.maxLeasesOverrideForTest = null;
        DbManager.leaseTimeoutOverrideForTest = null;
        SessionContext.clear();
        DbManager.clearCurrentTenant();
        DbManager.closeAllTenants();
        DbManager.closeCurrent();
        deleteDbFiles(TEST_DB);
        DbManager.switchDatabase(TEST_DB);
    }

    @AfterEach
    void tearDown() throws Exception {
        DbManager.maxLeasesOverrideForTest = null;
        DbManager.leaseTimeoutOverrideForTest = null;
        SessionContext.clear();
        DbManager.clearCurrentTenant();
        DbManager.closeAllTenants();
        DbManager.closeCurrent();
        deleteDbFiles(TEST_DB);
    }

    private static void deleteDbFiles(String path) throws Exception {
        Files.deleteIfExists(Paths.get(path));
        Files.deleteIfExists(Paths.get(path + "-wal"));
        Files.deleteIfExists(Paths.get(path + "-shm"));
    }

    private static void closeQuietly(List<Connection> conns) {
        for (Connection c : conns) {
            try {
                if (c != null && !c.isClosed()) {
                    c.close();
                }
            } catch (SQLException ignored) {
            }
        }
        conns.clear();
    }

    @Test
    @DisplayName("H2: 租賃上限拒絕（訊息含目前數與上限），釋放一條後可再開")
    void leaseLimitRefusalAndRelease() throws Exception {
        int base = DbManager.getActiveLeaseCount();
        int limit = base + 2;
        List<Connection> opened = new ArrayList<>();
        DbManager.maxLeasesOverrideForTest = limit;
        try {
            opened.add(DbManager.get());
            opened.add(DbManager.get());
            assertEquals(limit, DbManager.getActiveLeaseCount());

            SQLException ex = assertThrows(SQLException.class, DbManager::get,
                    "達上限後新帳套租賃應被拒絕");
            assertTrue(ex.getMessage().contains("上限"), ex.getMessage());
            assertTrue(ex.getMessage().contains(String.valueOf(limit)), ex.getMessage());
            assertTrue(ex.getMessage().contains(String.valueOf(DbManager.getActiveLeaseCount())),
                    ex.getMessage());
            // I4：租賃拒絕攜帶結構化原因碼，呼叫端不需比對訊息措辭。
            assertTrue(ex instanceof DbManager.LeaseRejectedException, ex.toString());
            assertEquals(DbManager.LeaseRejectionReason.CAPACITY_EXCEEDED,
                    ((DbManager.LeaseRejectedException) ex).reason());

            // 輔助租賃同受上限管制（帳套＋輔助合計）。
            assertThrows(SQLException.class, () -> DbManager.openAuxiliaryLease(
                    TenantSecurityService.AUTH_DB_PATH, DbManager.LeaseKind.TENANT_AUTH));

            // 釋放一條後可再開。
            opened.remove(0).close();
            opened.add(DbManager.get());
            assertEquals(limit, DbManager.getActiveLeaseCount());
        } finally {
            DbManager.maxLeasesOverrideForTest = null;
            closeQuietly(opened);
        }
        assertEquals(base, DbManager.getActiveLeaseCount(), "全部釋放後計數應回到基準");
    }

    @Test
    @DisplayName("H2: 逾時租賃於下一次開啟前掃描回收，並寫入 LEASE_TIMEOUT_RECLAIMED 審計")
    void timeoutReclaimOnNextOpen() throws Exception {
        int backupBase = DbManager.getActiveLeaseCountByKind(DbManager.LeaseKind.BACKUP);
        List<Connection> opened = new ArrayList<>();
        // 負值逾時：所有非豁免租賃於下一次開啟前掃描即視為逾時（免 sleep）。
        DbManager.leaseTimeoutOverrideForTest = -1L;
        try {
            Connection stale = DbManager.get();
            opened.add(stale);
            assertFalse(stale.isClosed());

            Connection fresh = DbManager.get();
            opened.add(fresh);
            assertTrue(stale.isClosed(), "逾時未歸還的租賃應被強制回收");
            assertFalse(fresh.isClosed(), "新租賃本身不應被回收");
            assertEquals(backupBase + 1, DbManager.getActiveLeaseCount(),
                    "回收後僅剩豁免的 BACKUP 租賃與新租賃");

            try (Statement st = fresh.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT COUNT(*) FROM audit_log WHERE action = 'LEASE_TIMEOUT_RECLAIMED'")) {
                assertTrue(rs.next());
                assertTrue(rs.getInt(1) >= 1, "回收應寫入 LEASE_TIMEOUT_RECLAIMED 審計");
            }
        } finally {
            DbManager.leaseTimeoutOverrideForTest = null;
            closeQuietly(opened);
        }
    }

    @Test
    @DisplayName("H2: BACKUP 輔助租賃豁免逾時回收（計入上限但不強制回收）")
    void backupLeaseExemptFromTimeout() throws Exception {
        int backupBase = DbManager.getActiveLeaseCountByKind(DbManager.LeaseKind.BACKUP);
        List<Connection> opened = new ArrayList<>();
        DbManager.leaseTimeoutOverrideForTest = -1L;
        try {
            Connection backup = DbManager.openAuxiliaryLease(
                    Paths.get(TEST_DB).toAbsolutePath().toString(), DbManager.LeaseKind.BACKUP);
            opened.add(backup);
            Connection ledger1 = DbManager.get();
            opened.add(ledger1);
            assertFalse(backup.isClosed(), "開啟帳套租賃的回收掃描不得回收 BACKUP 租賃");

            Connection ledger2 = DbManager.get();
            opened.add(ledger2);
            assertTrue(ledger1.isClosed(), "一般帳套租賃逾時應被回收");
            assertFalse(backup.isClosed(), "BACKUP 租賃逾時不回收");
            assertEquals(backupBase + 1,
                    DbManager.getActiveLeaseCountByKind(DbManager.LeaseKind.BACKUP));

            // 豁免連線仍可用。
            try (Statement st = backup.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM system_meta")) {
                assertTrue(rs.next());
            }
        } finally {
            DbManager.leaseTimeoutOverrideForTest = null;
            closeQuietly(opened);
        }
        assertEquals(backupBase, DbManager.getActiveLeaseCountByKind(DbManager.LeaseKind.BACKUP));
    }

    @Test
    @DisplayName("H2: 輔助租賃記帳（依 kind 計數），三服務路徑開啟後不洩漏")
    void auxiliaryAccountingAndServicePaths() throws Exception {
        int totalBase = DbManager.getActiveLeaseCount();
        int tenantAuthBase = DbManager.getActiveLeaseCountByKind(DbManager.LeaseKind.TENANT_AUTH);
        int userAuthBase = DbManager.getActiveLeaseCountByKind(DbManager.LeaseKind.USER_AUTH);
        int backupBase = DbManager.getActiveLeaseCountByKind(DbManager.LeaseKind.BACKUP);

        // 直接輔助租賃：開啟時 kind 計數與總數反映，關閉後歸還。
        try (Connection c = DbManager.openAuxiliaryLease(
                TenantSecurityService.AUTH_DB_PATH, DbManager.LeaseKind.TENANT_AUTH)) {
            assertFalse(c.isClosed());
            assertEquals(tenantAuthBase + 1,
                    DbManager.getActiveLeaseCountByKind(DbManager.LeaseKind.TENANT_AUTH));
            assertEquals(totalBase + 1, DbManager.getActiveLeaseCount());
        }
        assertEquals(tenantAuthBase,
                DbManager.getActiveLeaseCountByKind(DbManager.LeaseKind.TENANT_AUTH));

        try (Connection c = DbManager.openAuxiliaryLease(
                DbManager.USER_AUTH_DB_PATH, DbManager.LeaseKind.USER_AUTH)) {
            assertEquals(userAuthBase + 1,
                    DbManager.getActiveLeaseCountByKind(DbManager.LeaseKind.USER_AUTH));
        }
        assertEquals(userAuthBase,
                DbManager.getActiveLeaseCountByKind(DbManager.LeaseKind.USER_AUTH));

        try (Connection c = DbManager.openAuxiliaryLease(
                Paths.get(TEST_DB).toAbsolutePath().toString(), DbManager.LeaseKind.BACKUP)) {
            assertEquals(backupBase + 1,
                    DbManager.getActiveLeaseCountByKind(DbManager.LeaseKind.BACKUP));
        }
        assertEquals(backupBase, DbManager.getActiveLeaseCountByKind(DbManager.LeaseKind.BACKUP));
        assertEquals(totalBase, DbManager.getActiveLeaseCount());

        // 服務路徑：輔助連線為短暫持有，操作後計數回到基準（不洩漏）。
        String tenantId = "lease_aux_tenant";
        TenantSecurityService.grant(tenantId, "lease_test", "Admin");
        try {
            assertTrue(TenantSecurityService.isAuthorized(tenantId));
        } finally {
            TenantSecurityService.revoke(tenantId, "Admin");
        }
        assertEquals(tenantAuthBase,
                DbManager.getActiveLeaseCountByKind(DbManager.LeaseKind.TENANT_AUTH),
                "TenantSecurityService 路徑不得洩漏輔助租賃");

        new AuthService();
        assertEquals(userAuthBase,
                DbManager.getActiveLeaseCountByKind(DbManager.LeaseKind.USER_AUTH),
                "AuthService 初始化不得洩漏輔助租賃");

        BackupService backupService = new BackupService();
        // I4 三態：正常檔案回通過。
        assertEquals(BackupService.FileIntegrityStatus.PASSED,
                backupService.checkFileIntegrity(Paths.get(TEST_DB)).status());
        assertNotNull(backupService.readClientIdFromDbFile(Paths.get(TEST_DB)));
        assertEquals(backupBase, DbManager.getActiveLeaseCountByKind(DbManager.LeaseKind.BACKUP),
                "BackupService 路徑不得洩漏輔助租賃");

        // 不存在檔案：I4 三態回無法檢查（FILE_NOT_FOUND）／null，且不建立檔案。
        Path missing = Paths.get("target/test-lease-limit-missing.db");
        Files.deleteIfExists(missing);
        var missingResult = backupService.checkFileIntegrity(missing);
        assertEquals(BackupService.FileIntegrityStatus.UNABLE_TO_CHECK, missingResult.status());
        assertEquals(BackupService.FileIntegrityReason.FILE_NOT_FOUND, missingResult.reason());
        assertFalse(missingResult.passed());
        assertNull(backupService.readClientIdFromDbFile(missing));
        assertFalse(Files.exists(missing), "完整性檢查／client_id 讀取不得建立檔案");
        assertEquals(totalBase, DbManager.getActiveLeaseCount());
    }

    @Test
    @DisplayName("H2: 輔助入口路徑邊界（不得繞過授權開啟帳套庫／系統庫／租戶庫）")
    void auxiliaryPathBoundary() throws Exception {
        assertTrue(TenantSecurityService.isHealthy());

        // 以系統 kind 開啟帳套庫路徑一律拒絕。
        assertThrows(SQLException.class, () -> DbManager.openAuxiliaryLease(
                DbManager.DEFAULT_DB_PATH, DbManager.LeaseKind.TENANT_AUTH));
        assertThrows(SQLException.class, () -> DbManager.openAuxiliaryLease(
                DbManager.DEFAULT_DB_PATH, DbManager.LeaseKind.USER_AUTH));
        // kind 與白名單路徑不符拒絕。
        assertThrows(SQLException.class, () -> DbManager.openAuxiliaryLease(
                TenantSecurityService.AUTH_DB_PATH, DbManager.LeaseKind.USER_AUTH));
        assertThrows(SQLException.class, () -> DbManager.openAuxiliaryLease(
                DbManager.USER_AUTH_DB_PATH, DbManager.LeaseKind.TENANT_AUTH));
        // BACKUP 不得開啟系統庫或租戶庫根目錄下路徑。
        SQLException pathRejected = assertThrows(SQLException.class, () -> DbManager.openAuxiliaryLease(
                DbManager.USER_AUTH_DB_PATH, DbManager.LeaseKind.BACKUP));
        // I4：路徑拒絕原因碼與上限已滿可分辨。
        assertTrue(pathRejected instanceof DbManager.LeaseRejectedException, pathRejected.toString());
        assertEquals(DbManager.LeaseRejectionReason.PATH_REJECTED,
                ((DbManager.LeaseRejectedException) pathRejected).reason());
        assertThrows(SQLException.class, () -> DbManager.openAuxiliaryLease(
                TenantSecurityService.AUTH_DB_PATH, DbManager.LeaseKind.BACKUP));
        assertThrows(SQLException.class, () -> DbManager.openAuxiliaryLease(
                "data/system/other.db", DbManager.LeaseKind.BACKUP));
        assertThrows(SQLException.class, () -> DbManager.openAuxiliaryLease(
                "data/tenants/some_tenant.db", DbManager.LeaseKind.BACKUP));
        // LEDGER／null kind、:memory:、不存在的 BACKUP 檔案拒絕且不建檔。
        assertThrows(SQLException.class, () -> DbManager.openAuxiliaryLease(
                TEST_DB, DbManager.LeaseKind.LEDGER));
        assertThrows(SQLException.class, () -> DbManager.openAuxiliaryLease(TEST_DB, null));
        assertThrows(SQLException.class, () -> DbManager.openAuxiliaryLease(
                ":memory:", DbManager.LeaseKind.BACKUP));
        Path missing = Paths.get("target/test-lease-limit-missing2.db");
        Files.deleteIfExists(missing);
        assertThrows(SQLException.class, () -> DbManager.openAuxiliaryLease(
                missing.toAbsolutePath().toString(), DbManager.LeaseKind.BACKUP));
        assertFalse(Files.exists(missing), "BACKUP 輔助租賃不得建立新檔");

        // 白名單路徑的絕對形式等價放行。
        String absAuth = Paths.get(TenantSecurityService.AUTH_DB_PATH)
                .toAbsolutePath().toString();
        try (Connection c = DbManager.openAuxiliaryLease(
                absAuth, DbManager.LeaseKind.TENANT_AUTH)) {
            assertFalse(c.isClosed());
        }
    }

    @Test
    @DisplayName("H2: closeAllTenants／closeCurrent 不誤關輔助租賃")
    void closeCurrentDoesNotCloseAuxiliary() throws Exception {
        List<Connection> opened = new ArrayList<>();
        try {
            Connection ledger = DbManager.get();
            opened.add(ledger);
            // BACKUP 輔助租賃與目前帳套同路徑（還原讀目標 client_id 情境）。
            Connection backup = DbManager.openAuxiliaryLease(
                    TEST_DB, DbManager.LeaseKind.BACKUP);
            opened.add(backup);

            DbManager.closeAllTenants();
            assertTrue(ledger.isClosed(), "closeAllTenants 應關閉目前帳套租賃");
            assertFalse(backup.isClosed(), "輔助租賃不得被 closeAllTenants／closeCurrent 誤關");
        } finally {
            closeQuietly(opened);
        }
    }
}
