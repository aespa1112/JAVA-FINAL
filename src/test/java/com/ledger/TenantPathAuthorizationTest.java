package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.config.TenantSecurityService;
import com.ledger.exception.BusinessException;
import com.ledger.service.BackupService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.MethodOrderer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * B1（2026-12-12）：以檔案路徑開啟已註冊租戶庫的授權閘門。
 *
 * <p>涵蓋：legacy 租戶庫經 switchDatabase／getForDb 開啟須通過
 * tenant_acl＋user_tenants 兩層授權（ADMIN 亦須個人授權）、拒絕時不切換
 * currentDbPath 且不關閉現有連線、改檔名複製仍以 DB 內部 client_id
 * 辨識、新建檔名冒用已註冊租戶被拒且不建檔、授權撤銷後 get() 立即拒絕、
 * 非租戶本地庫與預設教學庫行為不變、備份／還原不得繞過租戶授權。</p>
 */
@TestMethodOrder(MethodOrderer.DisplayName.class)
public class TenantPathAuthorizationTest {

    private static final String HOME_DB = "data/test_tpa_home.db";
    private static final String TENANT = "b1_alpha";
    private static final String TENANT_DB = "data/b1_alpha.db";

    private static final List<String> DB_FILES = List.of(
            HOME_DB, TENANT_DB,
            "data/test_tpa_plain.db",
            "data/test_tpa_renamed.db",
            "data/b1_newtenant.db",
            "data/test_tpa_restore_target.db");

    @BeforeEach
    void setUp() throws Exception {
        System.setProperty("ledger.test", "true");
        SessionContext.clear();
        DbManager.clearCurrentTenant();
        DbManager.closeAllTenants();
        TenantSecurityService.resetForTest();
        deleteDbFiles(Paths.get(TenantSecurityService.AUTH_DB_PATH));
        TenantSecurityService.initDb();
        for (String f : DB_FILES) {
            deleteDbFiles(Paths.get(f));
        }
        // 備份金鑰庫隔離（同 BackupSecurityTest 做法，避免跨測試共用 KEK 快取）。
        Path keystoreDir = Paths.get("target/test-tpa-keystore");
        Files.createDirectories(keystoreDir);
        System.setProperty("ledger.backup.keystore.path",
                keystoreDir.resolve("backup_keys.properties").toAbsolutePath().toString());
        BackupService.clearInMemoryKeyCacheForTest();
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(HOME_DB);
    }

    @AfterEach
    void tearDown() throws Exception {
        SessionContext.clear();
        DbManager.clearCurrentTenant();
        DbManager.closeAllTenants();
        SessionContext.enableTestIdentityProvider("Amy");
        try {
            DbManager.switchDatabase(HOME_DB);
        } finally {
            SessionContext.disableTestIdentityProvider();
            System.clearProperty("ledger.backup.keystore.path");
            BackupService.clearInMemoryKeyCacheForTest();
            DbManager.closeCurrent();
            for (String f : DB_FILES) {
                deleteDbFiles(Paths.get(f));
            }
        }
    }

    private static void deleteDbFiles(Path p) throws Exception {
        Files.deleteIfExists(p);
        Files.deleteIfExists(Paths.get(p + "-wal"));
        Files.deleteIfExists(Paths.get(p + "-shm"));
    }

    /** 以已授權身分建立 legacy 租戶庫（內部 client_id = TENANT），完成後切回 HOME。 */
    private void createTenantLegacyDb() throws Exception {
        TenantSecurityService.grant(TENANT, "b1 test", "Admin");
        TenantSecurityService.grantUser("amy", TENANT, "Admin");
        DbManager.switchDatabase(TENANT_DB);
        try (Connection c = DbManager.get();
             Statement st = c.createStatement()) {
            st.execute("PRAGMA wal_checkpoint(TRUNCATE);");
        }
        DbManager.switchDatabase(HOME_DB);
    }

    @Test
    @DisplayName("B1-01 未授權使用者 switchDatabase 開已註冊租戶 legacy 庫被拒，現行帳套與連線不受影響")
    void unauthorizedSwitchDeniedAndCurrentUnchanged() throws Exception {
        createTenantLegacyDb();
        TenantSecurityService.revokeUser("amy", TENANT, "Admin");
        assertEquals(HOME_DB, DbManager.getCurrentDbPath());
        try (Connection existing = DbManager.get()) {
            SecurityException e = assertThrows(SecurityException.class,
                    () -> DbManager.switchDatabase(TENANT_DB));
            assertTrue(e.getMessage().contains(TENANT), e.getMessage());
            assertTrue(e.getMessage().contains("個人授權"), e.getMessage());
            assertEquals(HOME_DB, DbManager.getCurrentDbPath(),
                    "拒絕時不得切換 currentDbPath");
            // 現有連線未被關閉，仍可查詢。
            try (Statement st = existing.createStatement();
                 ResultSet rs = st.executeQuery("SELECT 1")) {
                assertTrue(rs.next());
            }
        }
    }

    @Test
    @DisplayName("B1-02 已授權（tenant_acl＋user_tenants）可經 switchDatabase 開啟；撤銷後 get() 立即拒絕")
    void authorizedSwitchAndRevocationRecheckedOnGet() throws Exception {
        createTenantLegacyDb();
        DbManager.switchDatabase(TENANT_DB);
        assertEquals(TENANT_DB, DbManager.getCurrentDbPath());
        try (Connection c = DbManager.get()) {
            assertFalse(c.isClosed());
        }
        // 撤銷個人授權後，即使帳套已切換，後續 get() 亦須拒絕。
        TenantSecurityService.revokeUser("amy", TENANT, "Admin");
        assertThrows(SecurityException.class, DbManager::get);
        // 重新核發後恢復。
        TenantSecurityService.grantUser("amy", TENANT, "Admin");
        try (Connection c = DbManager.get()) {
            assertFalse(c.isClosed());
        }
        DbManager.switchDatabase(HOME_DB);
    }

    @Test
    @DisplayName("B1-03 ADMIN 無個人授權 switchDatabase 開租戶庫被拒（無後門）")
    void adminWithoutPersonalGrantDenied() throws Exception {
        createTenantLegacyDb();
        SessionContext.enableTestIdentityProvider("Admin");
        SecurityException e = assertThrows(SecurityException.class,
                () -> DbManager.switchDatabase(TENANT_DB));
        assertTrue(e.getMessage().contains(TENANT), e.getMessage());
        assertEquals(HOME_DB, DbManager.getCurrentDbPath());
        // ADMIN 取得個人授權後即可開啟（與一般使用者相同規則）。
        TenantSecurityService.grantUser("admin", TENANT, "Admin");
        DbManager.switchDatabase(TENANT_DB);
        assertEquals(TENANT_DB, DbManager.getCurrentDbPath());
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(HOME_DB);
    }

    @Test
    @DisplayName("B1-04 非租戶本地庫與預設教學庫行為不變（無個人授權亦可開啟）")
    void nonTenantAndDefaultDbUnchanged() throws Exception {
        DbManager.switchDatabase("data/test_tpa_plain.db");
        assertEquals("data/test_tpa_plain.db", DbManager.getCurrentDbPath());
        try (Connection c = DbManager.get()) {
            assertFalse(c.isClosed());
        }
        // 預設教學庫 data/client_A.db（client_a 為 legacy default 種子）維持原行為。
        DbManager.switchDatabase(DbManager.DEFAULT_DB_PATH);
        assertEquals(DbManager.DEFAULT_DB_PATH, DbManager.getCurrentDbPath());
        try (Connection c = DbManager.get()) {
            assertFalse(c.isClosed());
        }
        DbManager.switchDatabase(HOME_DB);
    }

    @Test
    @DisplayName("B1-05 改檔名複製租戶庫仍以內部 client_id 辨識並拒絕未授權開啟")
    void renamedCopyStillDenied() throws Exception {
        createTenantLegacyDb();
        Path renamed = Paths.get("data/test_tpa_renamed.db");
        Files.copy(Paths.get(TENANT_DB), renamed);
        TenantSecurityService.revokeUser("amy", TENANT, "Admin");
        SecurityException e = assertThrows(SecurityException.class,
                () -> DbManager.switchDatabase(renamed.toString()));
        assertTrue(e.getMessage().contains(TENANT),
                "應以內部 client_id 辨識出租戶：" + e.getMessage());
        assertEquals(HOME_DB, DbManager.getCurrentDbPath());
        // 取得授權後改名複本可開啟。
        TenantSecurityService.grantUser("amy", TENANT, "Admin");
        DbManager.switchDatabase(renamed.toString());
        assertEquals(renamed.toString(), DbManager.getCurrentDbPath());
        DbManager.switchDatabase(HOME_DB);
    }

    @Test
    @DisplayName("B1-06 新建帳套檔名對應已註冊租戶時未授權被拒且不建立檔案")
    void newFileWithRegisteredTenantNameDenied() {
        TenantSecurityService.grant("b1_newtenant", "b1 test", "Admin");
        Path target = Paths.get("data/b1_newtenant.db");
        assertFalse(Files.exists(target));
        assertThrows(SecurityException.class,
                () -> DbManager.switchDatabase(target.toString()));
        assertFalse(Files.exists(target), "拒絕時不得建立新檔案冒用租戶身分");
        assertEquals(HOME_DB, DbManager.getCurrentDbPath());
    }

    @Test
    @DisplayName("B1-07 getForDb 開已註冊租戶 legacy 庫同受兩層授權管制")
    void getForDbGated() throws Exception {
        createTenantLegacyDb();
        TenantSecurityService.revokeUser("amy", TENANT, "Admin");
        assertThrows(SecurityException.class, () -> DbManager.getForDb(TENANT_DB));
        TenantSecurityService.grantUser("amy", TENANT, "Admin");
        try (Connection c = DbManager.getForDb(TENANT_DB)) {
            assertFalse(c.isClosed());
        }
    }

    @Test
    @DisplayName("B1-08 tenant_acl 已停用的租戶庫仍受管制（不得降格為非租戶庫放行）")
    void disabledTenantStillGated() throws Exception {
        createTenantLegacyDb();
        TenantSecurityService.revoke(TENANT, "Admin");
        // 即使 Amy 仍持有個人授權，tenant_acl 停用即拒絕。
        assertThrows(SecurityException.class, () -> DbManager.switchDatabase(TENANT_DB));
        assertEquals(HOME_DB, DbManager.getCurrentDbPath());
    }

    @Test
    @DisplayName("B1-09 系統資料庫不得作為帳套開啟")
    void systemDatabasePathDenied() {
        assertThrows(SecurityException.class,
                () -> DbManager.switchDatabase(TenantSecurityService.AUTH_DB_PATH));
        assertEquals(HOME_DB, DbManager.getCurrentDbPath());
    }

    @Test
    @DisplayName("B1-10 備份／還原已註冊租戶庫須操作者持有兩層授權，還原不得繞過")
    void backupRestoreTenantAuthorization() throws Exception {
        createTenantLegacyDb();
        BackupService backupService = new BackupService();
        Path backupDir = Paths.get("target/test-tpa-backup");
        Files.createDirectories(backupDir);

        // 目前帳套切至租戶庫（Amy 已授權）；Bob（CHECKER）無租戶授權 → 備份拒絕。
        DbManager.switchDatabase(TENANT_DB);
        BusinessException be = assertThrows(BusinessException.class,
                () -> backupService.backup(Paths.get(TENANT_DB), backupDir, "Bob"));
        assertTrue(be.getMessage().contains(TENANT), be.getMessage());

        // Bob 取得授權後備份成功。
        TenantSecurityService.grantUser("bob", TENANT, "Admin");
        Path backupFile = backupService.backup(Paths.get(TENANT_DB), backupDir, "Bob");
        assertTrue(Files.exists(backupFile));
        DbManager.switchDatabase(HOME_DB);

        // 撤銷 Bob 授權後，還原到未註冊路徑亦被拒（來源內部身分為租戶），
        // 且在覆蓋目標前拒絕：目標檔不建立。
        TenantSecurityService.revokeUser("bob", TENANT, "Admin");
        Path target = Paths.get("data/test_tpa_restore_target.db");
        assertFalse(Files.exists(target));
        BusinessException be2 = assertThrows(BusinessException.class,
                () -> backupService.restore(backupFile, target, "Bob"));
        assertTrue(be2.getMessage().contains(TENANT), be2.getMessage());
        assertFalse(Files.exists(target), "拒絕還原時不得建立／覆蓋目標庫");
        assertEquals(HOME_DB, DbManager.getCurrentDbPath());

        // Bob 重新取得授權且以 Bob 身分操作，還原成功並可開啟。
        TenantSecurityService.grantUser("bob", TENANT, "Admin");
        SessionContext.enableTestIdentityProvider("Bob");
        backupService.restore(backupFile, target, "Bob");
        assertEquals(target.toString(), DbManager.getCurrentDbPath());
        try (Connection c = DbManager.get()) {
            assertFalse(c.isClosed());
        }
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(HOME_DB);
        Files.deleteIfExists(backupFile);
        Files.deleteIfExists(BackupService.checksumSidecarPath(backupFile));
    }
}
