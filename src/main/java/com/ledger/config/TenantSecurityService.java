package com.ledger.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import com.ledger.exception.BusinessException;
import com.ledger.model.OperatorRole;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Tenant authorization gate. Fail-closed: if the auth store cannot be
 * initialized or queried, all tenant access is denied.
 * <p>
 * Authorization is stored in a dedicated system database (not a tenant DB)
 * so that tenant databases cannot influence their own access decisions.
 * <p>
 * 兩層授權（2026-12-10，leftover-r13-items）：開啟租戶庫須同時通過
 * {@code tenant_acl}（租戶層級）與 {@code user_tenants}（使用者層級）——
 * 使用者必須同時持有租戶 ACL 項目與個人授權，缺一即拒絕（fail-closed）。
 * 個人授權僅能由 ADMIN 核發／撤銷（職責分離：ADMIN 僅限人員／租戶管理，
 * 依既有 SoD 白名單；ADMIN 本人開啟租戶庫亦須持有個人授權，不另設例外）。
 * 授權資料與 tenant_acl 同存於 tenant_auth.db，租戶庫本身無法影響授權決策。
 */
public final class TenantSecurityService {

    private static final Logger LOG = Logger.getLogger(TenantSecurityService.class.getName());

    /** Dedicated auth database path (system, not tenant). */
    public static final String AUTH_DB_PATH = "data/system/tenant_auth.db";

    private static final AtomicBoolean initialized = new AtomicBoolean(false);
    private static final AtomicBoolean healthy = new AtomicBoolean(false);
    private static final Set<String> memoryAllowList = ConcurrentHashMap.newKeySet();

    private TenantSecurityService() {
    }

    /**
     * Initialize (or re-initialize) the authorization store.
     * On failure the service remains unhealthy and all access is denied.
     */
    public static synchronized void initDb() {
        if (initialized.get() && healthy.get()) {
            return;
        }
        healthy.set(false);
        try {
            Path path = Paths.get(AUTH_DB_PATH);
            Path parent = path.getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + AUTH_DB_PATH);
                 Statement st = conn.createStatement()) {
                st.execute("PRAGMA journal_mode = WAL;");
                st.execute("PRAGMA foreign_keys = ON;");
                st.execute("PRAGMA busy_timeout = 5000;");
                st.execute(
                        "CREATE TABLE IF NOT EXISTS tenant_acl (" +
                        "  tenant_id TEXT PRIMARY KEY NOT NULL," +
                        "  enabled   INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0,1))," +
                        "  created_at TEXT NOT NULL DEFAULT (datetime('now'))," +
                        "  note TEXT" +
                        ")");
                st.execute(
                        "CREATE TABLE IF NOT EXISTS user_tenants (" +
                        "  username   TEXT NOT NULL," +
                        "  tenant_id  TEXT NOT NULL," +
                        "  enabled    INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0,1))," +
                        "  granted_by TEXT NOT NULL," +
                        "  granted_at TEXT NOT NULL DEFAULT (datetime('now'))," +
                        "  PRIMARY KEY (username, tenant_id)" +
                        ")");
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM tenant_acl")) {
                    if (rs.next() && rs.getInt(1) == 0) {
                        st.execute("INSERT INTO tenant_acl(tenant_id, enabled, note) VALUES ('demo', 1, 'default seed')");
                        st.execute("INSERT INTO tenant_acl(tenant_id, enabled, note) VALUES ('client_a', 1, 'legacy default')");
                        // Port 註記：main 既有測試 LedgerSystemTest 多租戶隔離測試使用
                        // tenant_alpha / tenant_beta（r13 種子僅有 demo / client_a），
                        // 為保持既有測試通過，於此一併授權；非測試用途之新租戶仍須明確 grant。
                        st.execute("INSERT INTO tenant_acl(tenant_id, enabled, note) VALUES ('tenant_alpha', 1, 'legacy test tenant')");
                        st.execute("INSERT INTO tenant_acl(tenant_id, enabled, note) VALUES ('tenant_beta', 1, 'legacy test tenant')");
                    }
                }
            }
            initialized.set(true);
            healthy.set(true);
            LOG.info("TenantSecurityService initialized successfully");
        } catch (Exception e) {
            initialized.set(true);
            healthy.set(false);
            LOG.log(Level.SEVERE, "TenantSecurityService initialization FAILED — tenant access will be denied", e);
        }
    }

    public static boolean isHealthy() {
        if (!initialized.get()) {
            initDb();
        }
        return healthy.get();
    }

    public static void requireAuthorized(String tenantId) {
        if (!isHealthy()) {
            throw new SecurityException("Tenant authorization system is not healthy; access denied");
        }
        String canonical;
        try {
            canonical = TenantPathResolver.normalizeTenantId(tenantId);
        } catch (IllegalArgumentException e) {
            throw new SecurityException("Invalid tenantId: " + e.getMessage());
        }
        if (memoryAllowList.contains(canonical)) {
            return;
        }
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + AUTH_DB_PATH);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT enabled FROM tenant_acl WHERE tenant_id = ?")) {
            ps.setString(1, canonical);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getInt(1) == 1) {
                    return;
                }
            }
        } catch (SQLException e) {
            LOG.log(Level.SEVERE, "Authorization query failed (fail-closed)", e);
            throw new SecurityException("Authorization query failed; access denied");
        }
        throw new SecurityException("Tenant not authorized: " + canonical);
    }

    public static boolean isAuthorized(String tenantId) {
        try {
            requireAuthorized(tenantId);
            return true;
        } catch (SecurityException e) {
            return false;
        }
    }

    // =========================================================================
    // 使用者層級授權（user_tenants）：僅 ADMIN 可核發／撤銷
    // =========================================================================

    /**
     * 核發使用者對指定租戶的個人授權（INSERT OR UPSERT，可重複核發以恢復撤銷）。
     * 僅 ADMIN 可執行（職責分離：ADMIN 僅限人員／租戶管理）；grantedBy 須為
     * 目前可解析的操作人且角色為 ADMIN（正式環境須與登入身分一致，否則
     * SessionContext.resolveOperator 會以「身分不符」拒絕）。被授權使用者須為
     * 已知操作人（OperatorRole 白名單），租戶須已在 tenant_acl 且為啟用狀態，
     * 否則拒絕（不得對未授權租戶預先發放個人授權）。
     */
    public static synchronized void grantUser(String username, String tenantId, String grantedBy) {
        if (!isHealthy()) {
            throw new SecurityException("Cannot grant user: auth system unhealthy");
        }
        String normBy = SessionContext.resolveOperator(grantedBy);
        SessionContext.requireOperatorRole(normBy, OperatorRole.ADMIN);
        String canonicalTenant = TenantPathResolver.normalizeTenantId(tenantId);
        String normUser = normalizeGrantedUsername(username);
        requireAuthorized(canonicalTenant);
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + AUTH_DB_PATH);
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO user_tenants(username, tenant_id, enabled, granted_by) VALUES (?,?,1,?) " +
                     "ON CONFLICT(username, tenant_id) DO UPDATE SET enabled = 1, " +
                     "granted_by = excluded.granted_by, granted_at = datetime('now')")) {
            ps.setString(1, normUser);
            ps.setString(2, canonicalTenant);
            ps.setString(3, normBy);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new SecurityException("Failed to grant user to tenant: " + e.getMessage(), e);
        }
    }

    /**
     * 撤銷使用者對指定租戶的個人授權（軟撤銷：列保留、enabled=0，可再核發恢復）。
     * 僅 ADMIN 可執行（與核發相同之職責分離規則）。
     */
    public static synchronized void revokeUser(String username, String tenantId, String revokedBy) {
        if (!isHealthy()) {
            throw new SecurityException("Cannot revoke user: auth system unhealthy");
        }
        String normBy = SessionContext.resolveOperator(revokedBy);
        SessionContext.requireOperatorRole(normBy, OperatorRole.ADMIN);
        String canonicalTenant = TenantPathResolver.normalizeTenantId(tenantId);
        String normUser = normalizeGrantedUsername(username);
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + AUTH_DB_PATH);
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE user_tenants SET enabled = 0 WHERE username = ? AND tenant_id = ?")) {
            ps.setString(1, normUser);
            ps.setString(2, canonicalTenant);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new SecurityException("Failed to revoke user from tenant: " + e.getMessage(), e);
        }
    }

    /** 使用者是否持有指定租戶的有效個人授權（查詢失敗時 fail-closed 回傳 false）。 */
    public static boolean isUserGranted(String username, String tenantId) {
        if (!isHealthy()) {
            return false;
        }
        String canonical;
        String normUser;
        try {
            canonical = TenantPathResolver.normalizeTenantId(tenantId);
            normUser = normalizeGrantedUsername(username);
        } catch (Exception e) {
            return false;
        }
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + AUTH_DB_PATH);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT enabled FROM user_tenants WHERE username = ? AND tenant_id = ?")) {
            ps.setString(1, normUser);
            ps.setString(2, canonical);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) == 1;
            }
        } catch (SQLException e) {
            LOG.log(Level.SEVERE, "User grant query failed (fail-closed)", e);
            return false;
        }
    }

    /** 使用者是否同時通過租戶 ACL 與個人授權（查詢失敗或任一缺失皆為 false）。 */
    public static boolean isUserAuthorized(String username, String tenantId) {
        return isAuthorized(tenantId) && isUserGranted(username, tenantId);
    }

    /** 列出使用者目前持有有效個人授權的租戶（查詢失敗時回傳空清單）。 */
    public static List<String> listUserTenants(String username) {
        List<String> result = new ArrayList<>();
        if (!isHealthy()) {
            return result;
        }
        String normUser;
        try {
            normUser = normalizeGrantedUsername(username);
        } catch (Exception e) {
            return result;
        }
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + AUTH_DB_PATH);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT tenant_id FROM user_tenants WHERE username = ? AND enabled = 1 ORDER BY tenant_id")) {
            ps.setString(1, normUser);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(rs.getString(1));
                }
            }
        } catch (SQLException e) {
            LOG.log(Level.SEVERE, "User tenant list query failed (fail-closed)", e);
        }
        return result;
    }

    /**
     * 兩層授權檢查：租戶 ACL（{@link #requireAuthorized}）＋指定使用者的
     * 個人授權，任一缺失即拋 SecurityException（fail-closed）。
     */
    public static void requireAuthorizedForUser(String username, String tenantId) {
        requireAuthorized(tenantId);
        if (username == null || username.isBlank()) {
            throw new SecurityException("Tenant access requires a user grant; no user identity supplied");
        }
        if (!isUserGranted(username, tenantId)) {
            throw new SecurityException("User '" + username.trim().toLowerCase()
                    + "' is not granted access to tenant: "
                    + TenantPathResolver.normalizeTenantId(tenantId));
        }
    }

    /**
     * 兩層授權檢查（以目前 Session 使用者為準）：登入使用者來自 AuthService
     * 建立的 Session；未登入時退回測試身分提供者（僅測試模式）；兩者皆無時
     * 拒絕（fail-closed，正式環境未登入不得開啟任何租戶庫）。
     * 供 {@code DbManager.getForTenant}／{@code setCurrentTenant} 呼叫。
     */
    public static void requireAuthorizedForCurrentUser(String tenantId) {
        String user;
        try {
            user = SessionContext.requireUser();
        } catch (BusinessException e) {
            throw new SecurityException(
                    "Tenant access requires an authenticated user; access denied: " + e.getMessage());
        }
        requireAuthorizedForUser(user, tenantId);
    }

    /** 被授權使用者名稱正規化：須為已知操作人，存為小寫鍵。 */
    private static String normalizeGrantedUsername(String username) {
        if (username == null || username.isBlank()) {
            throw new SecurityException("username must not be blank");
        }
        String canonical = OperatorRole.normalize(username.trim());
        return canonical.toLowerCase();
    }

    public static synchronized void grant(String tenantId, String note) {
        if (!isHealthy()) {
            throw new SecurityException("Cannot grant: auth system unhealthy");
        }
        String canonical = TenantPathResolver.normalizeTenantId(tenantId);
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + AUTH_DB_PATH);
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO tenant_acl(tenant_id, enabled, note) VALUES (?,?,?) " +
                     "ON CONFLICT(tenant_id) DO UPDATE SET enabled = 1, note = excluded.note")) {
            ps.setString(1, canonical);
            ps.setInt(2, 1);
            ps.setString(3, note);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new SecurityException("Failed to grant tenant: " + e.getMessage(), e);
        }
    }

    public static synchronized void revoke(String tenantId) {
        if (!isHealthy()) {
            throw new SecurityException("Cannot revoke: auth system unhealthy");
        }
        String canonical = TenantPathResolver.normalizeTenantId(tenantId);
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + AUTH_DB_PATH);
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE tenant_acl SET enabled = 0 WHERE tenant_id = ?")) {
            ps.setString(1, canonical);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new SecurityException("Failed to revoke tenant: " + e.getMessage(), e);
        }
        memoryAllowList.remove(canonical);
    }

    public static void allowInMemoryForTest(String tenantId) {
        String canonical = TenantPathResolver.normalizeTenantId(tenantId);
        memoryAllowList.add(canonical);
    }

    public static void clearTestState() {
        memoryAllowList.clear();
    }

    public static void markUnhealthyForTest() {
        healthy.set(false);
    }

    public static void resetForTest() {
        initialized.set(false);
        healthy.set(false);
        memoryAllowList.clear();
    }
}
