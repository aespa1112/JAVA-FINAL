package com.ledger.config;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 資料庫管理中心（port 自 r10–r13 鏈，依 main 現況調整）。
 *
 * <ul>
 *   <li>租戶路徑：{@link TenantPathResolver}（UUID v3 衍生、遍歷／符號連結防護）取代
 *       舊的 naive {@code "data/" + sanitized + ".db"}；既有 {@code data/<name>.db}
 *       租戶庫仍可經 legacy bridge 開啟（見 {@link #getForTenant}）。</li>
 *   <li>租戶授權：{@link TenantSecurityService} fail-closed 閘門（{@code data/system/tenant_auth.db}）。
 *       以檔案路徑開啟帳套（{@link #switchDatabase}／{@link #getForDb}）時，若目標為
 *       已註冊租戶的資料庫（依 DB 內部 {@code system_meta.client_id} 優先、路徑檔名次之
 *       判定，見 {@link #registeredTenantsRequiringAuthorization}），同樣須通過
 *       tenant_acl＋user_tenants 兩層授權，ADMIN 亦須個人授權；非租戶本地庫
 *       （含預設教學庫 {@code data/client_A.db}）維持原行為。備份還原／備份路徑
 *       另由 BackupService 以操作者身分做相同檢查。</li>
 *   <li>連線生命週期：<b>逐次租用（lease）制</b>（port 自 r13）——每次
 *       {@code DbManager.get()}／{@code getForTenant()} 皆回傳一條專屬租用連線，
 *       {@code close()} 即真正釋放（關閉底層連線並自租用登記移除）。
 *       交易內部的巢狀寫入不得再以 {@code DbManager.get()} 取得第二條連線
 *       （SQLite 單一寫入者會 BUSY，且原子性遭破壞）；交易範圍內的所有工作
 *       必須共用外層傳入的同一條 {@code Connection}（conn overload／conn 傳遞，
 *       見下方約定）。診斷 API {@link #getActiveLeaseCount()} 回傳目前開啟中的
 *       租用連線數。</li>
 *   <li>遷移：schema v10；{@link #verifyAndRepairSchemaIntegrity} 完整性檢查。</li>
 * </ul>
 *
 * <p><b>Lease 語意與交易約定（2026-12-10，leftover-r13-items）</b>：舊版 main 維持
 * 共用連線語意，因為 {@code FixedAssetService.acquireAsset} 開啟交易後呼叫
 * {@code AdjustmentService.registerAsset}、而後者以自己的 {@code DbManager.get()}
 * 寫入固定資產主檔。該依賴已於本次移除：{@code registerAsset}、
 * {@code accumulatedDepreciationPosted}、{@code createDepreciationAmountDraft}
 * 皆新增 Connection overload，交易流程改為 conn 傳遞（稽核見
 * docs/ACCOUNTING_OPERATIONS.md「連線租用（lease）制」一節）。
 * 自此 {@code DbManager.get()} 在交易內被再次呼叫時，回傳的是另一條獨立連線，
 * 其寫入不會加入外層交易、且可能因 SQLite 單一寫入鎖而 BUSY——服務層不得如此使用。
 * 唯讀／非交易流程每次呼叫取得獨立租用連線，用畢即以 try-with-resources 釋放；
 * {@link #closeCurrent()}／{@link #closeTenant(String)}／{@link #closeAllTenants()}
 * 會強制關閉該範圍內所有未釋放的租用連線（測試 setUp 與切換帳套時的安全網）。
 */
public final class DbManager {

    public static final int CURRENT_SCHEMA_VERSION = 11;

    private static final String[] PRAGMAS = {
            "PRAGMA journal_mode = WAL;",     // 讀寫並行，查報表時不阻塞寫入
            "PRAGMA foreign_keys = ON;",      // SQLite 預設關閉，必須手動開啟
            "PRAGMA synchronous = FULL;",     // 財務資料優先確保耐久性，不犧牲安全換效能
            "PRAGMA busy_timeout = 5000;",
            "PRAGMA cache_size = -8000;"      // 約 8MB 分頁快取
    };

    /** 預設教學帳套路徑；其內部 client_id（client_a）為 legacy default 種子。 */
    public static final String DEFAULT_DB_PATH = "data/client_A.db";
    /** 預設教學帳套的內部身分（tenant_acl 種子 'client_a'，legacy default）。 */
    public static final String DEFAULT_CLIENT_ID = "client_a";

    private static String currentDbPath = DEFAULT_DB_PATH;

    /**
     * 目前帳套（currentDbPath）經 switchDatabase 判定須受租戶授權管制的
     * 已註冊租戶集合（預設教學庫豁免的 client_a 不列入）。{@link #get()}
     * 每次開啟預設庫連線前以目前使用者重新驗證此集合，使授權撤銷／使用者
     * 變更立即生效；非租戶帳套為空集合，不增加每次 get() 的探測成本。
     */
    private static volatile Set<String> currentDbRegisteredTenants = Set.of();
    private static final ThreadLocal<String> currentTenant = new ThreadLocal<>();

    /**
     * 租用登記：底層實體連線 -&gt; 租用資訊（正規化 dbPath、租戶 id；
     * 預設庫／getForDb 的租戶 id 為 null）。每次 get()／getForTenant()／
     * getForDb() 皆新建一條實體連線並登記；Proxy close() 時移除登記並關閉
     * 底層連線；closeCurrent()／closeTenant()／closeAllTenants() 強制關閉
     * 範圍內所有仍登記的租用連線。
     */
    private static final Map<Connection, LeaseInfo> activeLeases = new ConcurrentHashMap<>();

    private record LeaseInfo(String dbPath, String tenantId) {
    }

    private DbManager() {
    }

    /**
     * 取得一條專屬租用連線（逐次租用制）：每次呼叫皆新建一條獨立的底層
     * SQLite 連線；呼叫端以 try-with-resources 關閉 Proxy 即真正釋放租用。
     * 兩次 get() 絕不共用底層連線——交易內不得以 get() 取得第二條連線，
     * 交易範圍內的工作必須共用外層傳入的同一條 Connection。
     */
    public static synchronized Connection get() throws SQLException {
        String tenant = currentTenant.get();
        if (tenant != null && !tenant.isBlank()) {
            return getForTenant(tenant);
        }
        String sessionTenant = SessionContext.getTenantId();
        if (sessionTenant != null && !sessionTenant.isBlank()) {
            return getForTenant(sessionTenant);
        }
        // 目前帳套若為已註冊租戶庫（switchDatabase 時判定），每次取連線皆以
        // 目前使用者重新驗證兩層授權：授權撤銷或登入使用者變更後立即拒絕，
        // 不得沿用切換當下的授權結果。
        for (String tenantId : currentDbRegisteredTenants) {
            requireTenantAuthorizationForCurrentUser(tenantId, currentDbPath);
        }
        return openLease(currentDbPath, null);
    }

    /**
     * 開啟一條租用連線：新建底層連線、登記租用、回傳 Proxy。
     * Proxy 的 close() 真正關閉底層連線並移除登記（可重複呼叫）；
     * isClosed() 反映底層連線狀態；其餘方法直接委派到底層連線。
     */
    private static Connection openLease(String dbPath, String tenantId) throws SQLException {
        Connection raw = createRawConnection(dbPath);
        String norm = normalizeDbPath(dbPath);
        activeLeases.put(raw, new LeaseInfo(norm, tenantId));
        final Connection target = raw;
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("close".equals(method.getName())) {
                        releaseLease(target);
                        return null;
                    }
                    if ("isClosed".equals(method.getName())) {
                        return target.isClosed();
                    }
                    try {
                        return method.invoke(target, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                }
        );
    }

    /** 釋放一條租用連線（自登記移除並關閉底層連線；未登記或已關閉者為 no-op）。 */
    private static void releaseLease(Connection raw) {
        if (raw == null) {
            return;
        }
        activeLeases.remove(raw);
        try {
            if (!raw.isClosed()) {
                raw.close();
            }
        } catch (SQLException ignored) {
        }
    }

    /** 關閉所有符合條件的租用連線（由 closeCurrent／closeTenant／closeAllTenants 使用）。 */
    private static void closeLeases(java.util.function.Predicate<LeaseInfo> filter) {
        List<Connection> toClose = new ArrayList<>();
        for (Map.Entry<Connection, LeaseInfo> e : activeLeases.entrySet()) {
            if (filter.test(e.getValue())) {
                toClose.add(e.getKey());
            }
        }
        for (Connection raw : toClose) {
            releaseLease(raw);
        }
    }

    private static String normalizeDbPath(String dbPath) {
        return dbPath == null ? "" : dbPath.trim().replace('\\', '/');
    }

    public static void setCurrentTenant(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            currentTenant.remove();
            return;
        }
        // 租戶選擇即為開啟該租戶庫：與 getForTenant 相同，須同時通過
        // 租戶 ACL 與目前使用者的 user_tenants 授權（fail-closed）。
        TenantSecurityService.requireAuthorizedForCurrentUser(tenantId);
        String canonical = TenantPathResolver.normalizeTenantId(tenantId);
        currentTenant.set(canonical);
        SessionContext.setTenantId(canonical);
    }

    public static String getCurrentTenant() {
        String t = currentTenant.get();
        if (t != null) return t;
        return SessionContext.getTenantId();
    }

    public static void clearCurrentTenant() {
        currentTenant.remove();
        SessionContext.setTenantId(null);
    }

    /**
     * 依租戶授權＋安全路徑開啟租戶資料庫。
     * 既有 legacy 租戶庫（{@code data/<sanitized>.db}，r13 之前建立者）若檔案已存在，
     * 仍以該路徑開啟（migration bridge）；否則使用 {@link TenantPathResolver}
     * 衍生的 {@code data/tenants/<uuid>.db} 新路徑。
     */
    public static synchronized Connection getForTenant(String tenantId) throws SQLException {
        if (tenantId == null || tenantId.isBlank()) {
            throw new SecurityException("tenantId must not be blank");
        }
        // 租戶 ACL＋目前使用者的 user_tenants 授權，兩者缺一即拒絕（fail-closed）。
        TenantSecurityService.requireAuthorizedForCurrentUser(tenantId);
        String canonical = TenantPathResolver.normalizeTenantId(tenantId);
        String dbPath = resolveTenantDbPath(canonical);
        Path legacy = Paths.get(resolveLegacyTenantDbPath(canonical));
        String actualPath = (Files.exists(legacy) && !Files.exists(Paths.get(dbPath)))
                ? legacy.toString().replace('\\', '/')
                : dbPath;
        // 檔案內容身分核對：若實際檔案內部 client_id 另屬其他已註冊租戶
        // （例如把租戶 B 的庫複製到租戶 A 的 legacy 路徑），開啟者亦須持有
        // 該租戶的兩層授權，不得借 A 的授權讀取 B 的資料。
        for (String fileTenant : registeredTenantsRequiringAuthorization(Paths.get(actualPath), actualPath)) {
            requireTenantAuthorizationForCurrentUser(fileTenant, actualPath);
        }
        return openLease(actualPath, canonical);
    }

    public static synchronized Connection getForDb(String dbPath) throws SQLException {
        TenantPathResolver.assertSafePath(dbPath);
        String norm = dbPath.trim().replace('\\', '/');
        if (norm.startsWith(TenantPathResolver.TENANT_ROOT + "/")) {
            throw new SecurityException(
                    "Tenant databases must be opened via getForTenant(tenantId), not by path");
        }
        assertNotSystemDatabasePath(norm);
        // 與 switchDatabase 相同閘門：已註冊租戶的 legacy 庫以路徑開啟時
        // 亦須通過兩層授權，不得經 getForDb 繞過。
        for (String tenantId : registeredTenantsRequiringAuthorization(Paths.get(dbPath), dbPath)) {
            requireTenantAuthorizationForCurrentUser(tenantId, dbPath);
        }
        return openLease(dbPath, null);
    }

    /** 租戶資料庫正規路徑（r13：{@code data/tenants/<uuid-v3>.db}）。 */
    public static String resolveTenantDbPath(String tenantId) {
        return TenantPathResolver.resolveDbPath(tenantId);
    }

    /** r13 之前的 legacy 租戶路徑（{@code data/<sanitized>.db}），僅供既有庫 bridge 使用。 */
    public static String resolveLegacyTenantDbPath(String tenantId) {
        String clean = tenantId.trim().replaceAll("[^a-zA-Z0-9_.-]", "_");
        return "data/" + clean + ".db";
    }

    /**
     * 診斷 API（r13 逐次租用語意）：回傳目前開啟中的租用連線數
     * （預設庫＋各租戶庫的未釋放租用合計）。
     */
    public static int getActiveLeaseCount() {
        int total = 0;
        for (Connection raw : activeLeases.keySet()) {
            try {
                if (raw != null && !raw.isClosed()) {
                    total++;
                }
            } catch (SQLException ignored) {
            }
        }
        return total;
    }

    /** 指定租戶目前開啟中的租用連線數（正規路徑與 legacy 路徑皆納入計算）。 */
    public static int getActiveLeaseCountForTenant(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return 0;
        }
        java.util.Set<String> paths = new java.util.HashSet<>();
        try {
            paths.add(normalizeDbPath(resolveTenantDbPath(tenantId)));
        } catch (Exception ignored) {
        }
        paths.add(normalizeDbPath(resolveLegacyTenantDbPath(tenantId)));
        int count = 0;
        for (LeaseInfo info : activeLeases.values()) {
            if (paths.contains(info.dbPath())) {
                count++;
            }
        }
        return count;
    }

    public static synchronized void closeTenant(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            clearCurrentTenant();
            return;
        }
        String canonical;
        try {
            canonical = TenantPathResolver.normalizeTenantId(tenantId);
        } catch (IllegalArgumentException e) {
            clearCurrentTenant();
            return;
        }
        if (canonical.equals(currentTenant.get())) {
            currentTenant.remove();
        }
        java.util.Set<String> paths = new java.util.HashSet<>();
        paths.add(normalizeDbPath(resolveTenantDbPath(canonical)));
        paths.add(normalizeDbPath(resolveLegacyTenantDbPath(canonical)));
        closeLeases(info -> paths.contains(info.dbPath()));
    }

    public static synchronized void closeAllTenants() {
        closeLeases(info -> info.tenantId() != null);
        closeCurrent();
    }

    /**
     * 切換目前帳套至指定路徑的資料庫檔案。
     *
     * <p><b>租戶授權閘門（B1，2026-12-12）</b>：目標若為「已註冊租戶的資料庫」
     * （判定方式見 {@link #registeredTenantsRequiringAuthorization}：DB 內部
     * {@code system_meta.client_id} 優先、路徑檔名次之，任一對應已註冊租戶即
     * 受管制），目前使用者須同時通過 tenant_acl 與 user_tenants 個人授權
     * （與 {@link #getForTenant} 相同，ADMIN 亦須個人授權，fail-closed）。
     * 授權判斷在關閉現有連線／變更 currentDbPath 之前完成，拒絕時現行帳套
     * 與其連線完全不受影響；探測開庫（遷移）亦在授權通過後才執行，未授權者
     * 不會觸發目標庫的任何寫入。非租戶本地庫（預設教學庫、未註冊的
     * {@code data/*.db}、新建帳套）維持原行為；惟新建帳套檔名若對應已註冊
     * 租戶（例如 {@code data/tenant_alpha.db} 尚不存在），仍須授權——不得
     * 以建立新檔方式冒用已註冊租戶身分。</p>
     */
    public static synchronized void switchDatabase(String dbPath) throws SQLException {
        // 先驗證路徑（在關閉現有連線之前）：租戶庫須走 getForTenant；遍歷／絕對路徑拒絕。
        TenantPathResolver.assertSafePath(dbPath);
        String norm = dbPath.trim().replace('\\', '/');
        if (norm.startsWith(TenantPathResolver.TENANT_ROOT + "/")) {
            throw new SecurityException("Use setCurrentTenant / getForTenant for tenant databases");
        }
        if (SessionContext.isProduction() && ":memory:".equalsIgnoreCase(norm)) {
            throw new SecurityException("正式環境禁止使用 :memory: 測試資料庫");
        }
        assertNotSystemDatabasePath(norm);
        // 租戶授權閘門（探測開庫／關閉現有連線之前；拒絕時不切換、不關閉）。
        Set<String> tenantsToAuthorize = ":memory:".equalsIgnoreCase(norm)
                ? Set.of()
                : registeredTenantsRequiringAuthorization(Paths.get(dbPath), dbPath);
        for (String tenantId : tenantsToAuthorize) {
            requireTenantAuthorizationForCurrentUser(tenantId, dbPath);
        }
        closeCurrent();
        String previous = currentDbPath;
        Set<String> previousTenants = currentDbRegisteredTenants;
        currentDbPath = dbPath;
        try {
            // 探測開庫（驗證路徑、執行遷移；租用制下不保留共用連線，
            // 探測連線立即關閉，後續 get() 再按需租用）。
            Connection probe = createRawConnection(dbPath);
            try {
                if (!probe.isClosed()) {
                    probe.close();
                }
            } catch (SQLException ignored) {
            }
            currentDbRegisteredTenants = Set.copyOf(tenantsToAuthorize);
        } catch (SQLException | RuntimeException e) {
            currentDbPath = previous;
            currentDbRegisteredTenants = previousTenants;
            throw e;
        }
    }

    /** 系統資料庫（租戶授權庫、帳號庫）不得作為帳套開啟，避免遷移寫入破壞授權資料。 */
    private static void assertNotSystemDatabasePath(String normPath) {
        if (normPath.startsWith("data/system/")) {
            throw new SecurityException("系統資料庫不得作為帳套開啟: " + normPath);
        }
    }

    /** 以目前使用者驗證單一租戶的兩層授權，拒絕時給明確訊息（fail-closed）。 */
    private static void requireTenantAuthorizationForCurrentUser(String tenantId, String dbPath) {
        try {
            TenantSecurityService.requireAuthorizedForCurrentUser(tenantId);
        } catch (SecurityException e) {
            throw new SecurityException("帳套 [" + dbPath + "] 為已註冊租戶 [" + tenantId
                    + "] 的資料庫，須同時通過租戶授權（tenant_acl）與個人授權（user_tenants）"
                    + "方可開啟（ADMIN 亦須個人授權）：" + e.getMessage(), e);
        }
    }

    /**
     * 判定某資料庫檔案「須受租戶授權管制」的已註冊租戶集合。
     *
     * <p>候選身分來自兩處，任一對應已註冊租戶（tenant_acl 存在，不論啟用
     * 與否）即列入：</p>
     * <ol>
     *   <li><b>DB 內部身分（優先）</b>：以唯讀連線讀取
     *       {@code system_meta.client_id}（不執行遷移、不寫入）。client_id
     *       於建庫時由路徑推導寫入後即固定，複製／改檔名不改變內部值，
     *       故改名複製的租戶庫仍被辨識。</li>
     *   <li><b>路徑檔名</b>：{@link #extractClientIdFromPath} 推導（去除備份
     *       時間戳後綴）。涵蓋檔案尚不存在（新建冒用已註冊租戶名）、空檔、
     *       無 system_meta 的舊庫等內部身分缺失情境。</li>
     * </ol>
     *
     * <p><b>預設教學庫豁免（窄幅）</b>：{@code data/client_A.db} 為預設／
     * 教學帳套，其 client_a 為 legacy default 種子而非正式租戶註冊；當
     * namePath 正是預設路徑時，client_a 不列入管制（維持既有登入選帳套
     * 行為），但若該檔內部身分另含其他已註冊租戶（例如把租戶庫複製覆蓋
     * 預設路徑），該租戶仍受管制。反之，client_A 庫複製到其他路徑開啟時
     * client_a 即受管制，須持有個人授權。</p>
     *
     * <p>授權庫不健康／查詢失敗時由
     * {@link TenantSecurityService#isRegisteredTenant} 拋 SecurityException
     * （fail-closed：無法確認是否為租戶庫時不放行）；惟候選身分僅有預設
     * 教學庫 client_a 且路徑為預設路徑時，不需查詢授權庫即可豁免。</p>
     *
     * @param contentFile 實際內容檔案（讀內部 client_id；可不存在）
     * @param namePath    用於檔名推導與預設路徑判定的路徑字串
     *                    （備份還原時內容檔為暫存檔，檔名身分以目標／備份檔名為準）
     */
    public static Set<String> registeredTenantsRequiringAuthorization(Path contentFile, String namePath) {
        Set<String> candidates = new LinkedHashSet<>();
        addTenantCandidate(candidates, readInternalClientIdReadOnly(contentFile));
        if (namePath != null && !":memory:".equalsIgnoreCase(namePath.trim())) {
            addTenantCandidate(candidates, extractClientIdFromPath(namePath));
        }
        String normName = namePath == null ? "" : namePath.trim().replace('\\', '/');
        while (normName.startsWith("./")) {
            normName = normName.substring(2);
        }
        boolean isDefaultPath = DEFAULT_DB_PATH.equals(normName);
        Set<String> result = new LinkedHashSet<>();
        for (String candidate : candidates) {
            if (isDefaultPath && DEFAULT_CLIENT_ID.equals(candidate)) {
                continue;
            }
            if (TenantSecurityService.isRegisteredTenant(candidate)) {
                result.add(candidate);
            }
        }
        return result;
    }

    /** 候選身分正規化：格式不合法者不可能為已註冊租戶，直接忽略。 */
    private static void addTenantCandidate(Set<String> candidates, String rawId) {
        if (rawId == null || rawId.isBlank()) {
            return;
        }
        try {
            candidates.add(TenantPathResolver.normalizeTenantId(rawId.trim()));
        } catch (IllegalArgumentException ignored) {
            // 非租戶 id 格式（例如中文帳套名）：不可能對應已註冊租戶。
        }
    }

    /**
     * 以唯讀連線讀取 DB 內部 {@code system_meta.client_id}。
     * 檔案不存在／空檔／非 DB／無 system_meta／無 client_id 列時回傳 null
     * （交由路徑檔名判定）；絕不建立檔案、不執行遷移、不寫入目標庫。
     * 符號連結檔案不跟隨（回傳 null，路徑檢查另行拒絕符號連結）。
     */
    static String readInternalClientIdReadOnly(Path dbFile) {
        if (dbFile == null) {
            return null;
        }
        try {
            if (!Files.isRegularFile(dbFile, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(dbFile) == 0) {
                return null;
            }
        } catch (Exception e) {
            return null;
        }
        // SQLite URI 唯讀模式；toUri() 負責空白／特殊字元的百分號編碼。
        String url = "jdbc:sqlite:" + dbFile.toAbsolutePath().normalize().toUri() + "?mode=ro";
        try (Connection conn = DriverManager.getConnection(url);
             Statement st = conn.createStatement()) {
            st.execute("PRAGMA busy_timeout = 2000;");
            st.execute("PRAGMA query_only = ON;");
            try (ResultSet rs = st.executeQuery(
                    "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='system_meta'")) {
                if (!rs.next() || rs.getInt(1) == 0) {
                    return null;
                }
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT meta_value FROM system_meta WHERE meta_key = 'client_id'")) {
                if (rs.next()) {
                    String val = rs.getString(1);
                    if (val != null && !val.isBlank()) {
                        return val.trim();
                    }
                }
            }
        } catch (Exception ignored) {
            // 非 DB／損毀／WAL 無法唯讀開啟等：視為內部身分缺失，交由路徑判定；
            // 真正開庫時仍會由 createRawConnection 驗證並拒絕損毀檔案。
        }
        return null;
    }

    public static synchronized String getCurrentDbPath() {
        return currentDbPath;
    }

    /** 關閉目前預設庫的所有未釋放租用連線（切換帳套與測試 setUp 的安全網）。 */
    public static synchronized void closeCurrent() {
        String current = normalizeDbPath(currentDbPath);
        closeLeases(info -> info.dbPath().equals(current));
    }

    /**
     * 開啟一條原始 JDBC 連線並執行 pragmas＋遷移。
     * Port 自 r13：改為 package-private（外部不得繞過授權／路徑檢查直接開庫）；
     * 檔案庫在開庫前後以 {@link TenantPathResolver} 驗證實體路徑（防 TOCTOU 替換），
     * 並以正確的 dbPath 綁定 client_id（r11 修正：不再以全域 currentDbPath 推導）。
     * 非受管路徑（不在 {@code data/} 下的外部檔案，例如使用者挑選的備份檔）仍可開啟，
     * 但僅以其父目錄為邊界做符號連結檢查，不適用租戶根目錄限制。
     */
    static Connection createRawConnection(String dbPath) throws SQLException {
        boolean isMemory = ":memory:".equalsIgnoreCase(dbPath);
        Path allowedRoot = null;
        Path preReal = null;
        String url = "jdbc:sqlite:" + dbPath;
        Connection conn;

        if (!isMemory) {
            String norm = dbPath.trim().replace('\\', '/');
            boolean managed = norm.startsWith(TenantPathResolver.TENANT_ROOT + "/")
                    || norm.startsWith("data/");
            allowedRoot = norm.startsWith(TenantPathResolver.TENANT_ROOT + "/")
                    ? Paths.get(TenantPathResolver.TENANT_ROOT)
                    : Paths.get("data");
            synchronized (TenantPathResolver.PATH_GUARD_LOCK) {
                if (managed) {
                    preReal = TenantPathResolver.prepareAndVerifyDatabaseFile(dbPath, allowedRoot);
                } else {
                    preReal = prepareAndVerifyUnmanagedDatabaseFile(dbPath);
                    allowedRoot = preReal.getParent();
                }
                conn = DriverManager.getConnection(url);
                try {
                    TenantPathResolver.verifyOpenedSqliteConnection(conn, preReal, allowedRoot);
                    applyPragmas(conn);
                    TenantPathResolver.verifyOpenedSqliteConnection(conn, preReal, allowedRoot);
                } catch (Throwable t) {
                    closeUnderlyingQuietly(conn);
                    if (t instanceof SQLException se) throw se;
                    if (t instanceof RuntimeException re) throw re;
                    if (t instanceof Error err) throw err;
                    throw new SQLException(t);
                }
            }
        } else {
            conn = DriverManager.getConnection(url);
            try {
                applyPragmas(conn);
            } catch (Throwable t) {
                closeUnderlyingQuietly(conn);
                if (t instanceof SQLException se) throw se;
                if (t instanceof RuntimeException re) throw re;
                if (t instanceof Error err) throw err;
                throw new SQLException(t);
            }
        }

        try {
            migrateSchema(conn, dbPath);
            if (!isMemory) {
                TenantPathResolver.verifyOpenedSqliteConnection(conn, preReal, allowedRoot);
            }
            return conn;
        } catch (SQLException e) {
            closeUnderlyingQuietly(conn);
            throw e;
        } catch (Exception | Error e) {
            closeUnderlyingQuietly(conn);
            if (e instanceof SecurityException se) throw se;
            if (e instanceof RuntimeException re) throw re;
            if (e instanceof Error err) throw err;
            throw new SQLException(e);
        }
    }

    /** 非受管路徑的開庫前驗證：建父目錄、原子建檔、符號連結檢查（不套用 data/ 根限制）。 */
    private static Path prepareAndVerifyUnmanagedDatabaseFile(String dbPath) throws SQLException {
        Path absTarget = Paths.get(dbPath).toAbsolutePath().normalize();
        Path parent = absTarget.getParent();
        if (parent == null) {
            throw new SQLException("無效的資料庫路徑: " + dbPath);
        }
        try {
            if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(parent);
            }
            TenantPathResolver.assertNoSymlinkOrJunction(absTarget, parent);
            if (!Files.exists(absTarget, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.newByteChannel(absTarget,
                            java.nio.file.StandardOpenOption.CREATE_NEW,
                            java.nio.file.StandardOpenOption.WRITE,
                            LinkOption.NOFOLLOW_LINKS).close();
                } catch (java.nio.file.FileAlreadyExistsException ignored) {
                }
            }
            TenantPathResolver.assertNoSymlinkOrJunction(absTarget, parent);
            return absTarget.toRealPath(LinkOption.NOFOLLOW_LINKS);
        } catch (SecurityException se) {
            throw se;
        } catch (java.io.IOException ioe) {
            throw new SQLException("無法準備／驗證資料庫路徑: " + ioe.getMessage(), ioe);
        }
    }

    private static void closeUnderlyingQuietly(Connection conn) {
        if (conn == null) return;
        try {
            if (!conn.isClosed()) {
                try {
                    if (!conn.getAutoCommit()) {
                        conn.rollback();
                        conn.setAutoCommit(true);
                    }
                } catch (SQLException ignored) {
                }
                conn.close();
            }
        } catch (SQLException ignored) {
        }
    }

    public static void applyPragmas(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            for (String pragma : PRAGMAS) {
                st.execute(pragma);
            }
        }
    }

    public static void migrateSchema(Connection conn) throws SQLException {
        migrateSchema(conn, currentDbPath);
    }

    /**
     * 遷移至 {@link #CURRENT_SCHEMA_VERSION}。dbPath 用於正確綁定 client_id
     *（租戶庫不得以全域 currentDbPath 推導，r11 修正）。
     * 損毀的版本中繼資料（負值／高於程式支援版本）直接拒絕開啟，不靜默修復。
     */
    public static void migrateSchema(Connection conn, String dbPath) throws SQLException {
        boolean tablesExist = false;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM sqlite_master WHERE type='table' AND name='accounts'")) {
            if (rs.next() && rs.getInt(1) > 0) {
                tablesExist = true;
            }
        }

        if (!tablesExist) {
            // 全新資料庫，執行全套建表腳本（schema.sql 已為完整 v11，含全部
            // v9／v10／v11 新表／新欄位／種子資料與 7a 節收納的服務層建表）
            initFullSchema(conn);
            // v7 結構（更正歷程表；destruction_log／voucher_attachments 由各服務
            // ensureTable 建立時即含 v7 欄位與 UNIQUE 索引）。schema.sql 既已
            // 內含 v7／v9／v10／v11 物件，此四遷移皆為冪等補齊，確保新鮮庫與升級庫一致。
            migrateToV7(conn);
            migrateToV9(conn);
            migrateToV10(conn);
            migrateToV11(conn);
            setSchemaVersion(conn, CURRENT_SCHEMA_VERSION);
            recordMigrationAudit(conn, 0, CURRENT_SCHEMA_VERSION);
            getOrInitClientId(conn, dbPath);
            verifyAndRepairSchemaIntegrity(conn);
            return;
        }

        int version = getSchemaVersion(conn);

        if (version < 0) {
            throw new SQLException("不合法的 schema_version: " + version);
        }
        if (version > CURRENT_SCHEMA_VERSION) {
            throw new SQLException("資料庫 schema_version (" + version +
                    ") 高於本程式支援版本 (" + CURRENT_SCHEMA_VERSION + ")，拒絕開啟");
        }

        if (version < CURRENT_SCHEMA_VERSION) {
            // 升級舊資料庫：包覆於交易中以保證結構遷移原子性（版本號寫入 system_meta 隨交易回滾）
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                if (version < 2) {
                    upgradeTriggers(conn);
                }
                if (version < 3) {
                    ensureSystemTables(conn);
                    upgradeTriggers(conn);
                    getOrInitClientId(conn, dbPath);
                }
                if (version < 4) {
                    migrateToV4(conn);
                }
                if (version < 5) {
                    migrateToV5(conn);
                }
                if (version < 6) {
                    migrateToV6(conn);
                }
                if (version < 7) {
                    migrateToV7(conn);
                }
                if (version < 8) {
                    migrateToV8(conn);
                }
                if (version < 9) {
                    migrateToV9(conn);
                }
                if (version < 10) {
                    migrateToV10(conn);
                }
                if (version < 11) {
                    migrateToV11(conn);
                }
                // 寫入 system_meta（在交易內，若遷移拋出例外，版本號隨事務 100% 回滾）
                setSchemaVersion(conn, CURRENT_SCHEMA_VERSION);
                recordMigrationAudit(conn, version, CURRENT_SCHEMA_VERSION);
                verifyAndRepairSchemaIntegrity(conn);
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                throw new SQLException("資料庫升級遷移失敗，已安全回滾: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /**
     * Port 自 r13：遷移後完整性檢查／修復驗證（檢查用，不做破壞性修復）。
     * 核心表缺失或版本號與預期不符時拋錯，呼叫端交易隨之回滾。
     */
    public static void verifyAndRepairSchemaIntegrity(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT name FROM sqlite_master WHERE type='table' AND name IN ('accounts','vouchers','voucher_entries','system_meta')")) {
            int found = 0;
            while (rs.next()) found++;
            if (found < 4) {
                throw new SQLException("Schema integrity check failed: missing core tables");
            }
        }
        int v = getSchemaVersion(conn);
        if (v != CURRENT_SCHEMA_VERSION) {
            throw new SQLException("Schema version mismatch after migration: expected "
                    + CURRENT_SCHEMA_VERSION + " got " + v);
        }
    }

    /**
     * 調整分錄＋EAS 報表遷移（MIGRATION-v4-adjust-eas.sql 的 Java 對等實作，冪等）。
     *
     * <p>內容：accounts.classification 欄位（流動／非流動分類）＋代號區間回填、
     * fixed_assets 最小固定資產登記簿。科目由工作流程 A 的 v4 科目表統一提供
     * （累計折舊 1511／1512、累計攤銷 1711、備抵呆帳 1123、呆帳費用 5210、
     * 攤銷費用 5211），本方法不再插入暫定科目 1402／1501／1502。</p>
     *
     * <p>由 {@link #migrateToV4} 在 v4 升級交易內呼叫；亦可單獨呼叫（此時本方法
     * 自行管理交易）。若呼叫端已在交易內（autoCommit=false），本方法不提交、
     * 不回滾，交由呼叫端統一提交。</p>
     */
    public static void applyAdjustmentEasMigration(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            // 1. accounts.classification 欄位（若不存在才加）
            boolean hasClassification = false;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("PRAGMA table_info(accounts)")) {
                while (rs.next()) {
                    if ("classification".equalsIgnoreCase(rs.getString("name"))) {
                        hasClassification = true;
                    }
                }
            }
            try (Statement st = conn.createStatement()) {
                if (!hasClassification) {
                    st.execute("ALTER TABLE accounts ADD COLUMN classification TEXT "
                            + "CHECK (classification IS NULL OR classification IN ('CURRENT', 'NON_CURRENT'))");
                }
                // 2. 代號區間回填（僅補空值，不覆寫人工已設分類）
                st.execute("UPDATE accounts SET classification = 'CURRENT' "
                        + "WHERE classification IS NULL AND (code LIKE '11%' OR code LIKE '12%' OR code LIKE '21%')");
                st.execute("UPDATE accounts SET classification = 'NON_CURRENT' "
                        + "WHERE classification IS NULL AND (code LIKE '14%' OR code LIKE '15%' "
                        + "OR code LIKE '16%' OR code LIKE '17%' OR code LIKE '18%' "
                        + "OR code LIKE '22%' OR code LIKE '23%' OR code LIKE '25%')");
                // 3. 固定資產登記簿
                st.execute("CREATE TABLE IF NOT EXISTS fixed_assets ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                        + "asset_code TEXT NOT NULL UNIQUE, "
                        + "name TEXT NOT NULL, "
                        + "asset_account_code TEXT NOT NULL, "
                        + "cost_minor INTEGER NOT NULL CHECK (cost_minor > 0), "
                        + "useful_life_months INTEGER NOT NULL CHECK (useful_life_months > 0), "
                        + "accumulated_depreciation_account_code TEXT NOT NULL, "
                        + "depreciation_expense_account_code TEXT NOT NULL, "
                        + "start_date TEXT NOT NULL, "
                        + "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','DISPOSED')))");
                // 4. 科目：不插入暫定科目。累計折舊 1511／1512、累計攤銷 1711、
                // 備抵呆帳 1123、呆帳費用 5210、攤銷費用 5211 皆由 migrateToV4
                // 的稅務＋科目遷移（工作流程 A）統一 INSERT OR IGNORE 補齊。
            }
            if (manageTransaction) {
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("調整分錄／EAS 遷移失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    public static int getSchemaVersion(Connection conn) throws SQLException {
        // 優先從 system_meta 查詢（支援 100% 事務回滾）
        try {
            ensureSystemTables(conn);
            String sql = "SELECT meta_value FROM system_meta WHERE meta_key = 'schema_version'";
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(sql)) {
                if (rs.next()) {
                    return Integer.parseInt(rs.getString(1).trim());
                }
            }
        } catch (Exception ignored) {
            // 尚未建立 system_meta 或舊版資料庫時 fallback 至 PRAGMA user_version
        }

        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA user_version;")) {
            if (rs.next()) {
                return rs.getInt(1);
            }
        }
        return 0;
    }

    public static void setSchemaVersion(Connection conn, int v) throws SQLException {
        ensureSystemTables(conn);
        String sql = "INSERT INTO system_meta (meta_key, meta_value) VALUES ('schema_version', ?) " +
                     "ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, String.valueOf(v));
            ps.executeUpdate();
        }
        setUserVersion(conn, v);
    }

    public static void initFullSchema(Connection conn) throws SQLException {
        List<String> statements = loadSchemaStatements();
        try (Statement st = conn.createStatement()) {
            for (String sql : statements) {
                if (!sql.trim().isEmpty()) {
                    st.execute(sql);
                }
            }
        }
    }

    private static void setUserVersion(Connection conn, int v) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA user_version = " + v + ";");
        }
    }

    public static void ensureSystemTables(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS system_meta (meta_key TEXT PRIMARY KEY, meta_value TEXT NOT NULL);");
            st.execute("CREATE TABLE IF NOT EXISTS voucher_sequences (prefix TEXT PRIMARY KEY, last_seq INTEGER NOT NULL);");
        }
    }

    public static String getClientId(Connection conn) throws SQLException {
        ensureSystemTables(conn);
        String sql = "SELECT meta_value FROM system_meta WHERE meta_key = 'client_id'";
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            if (rs.next()) {
                return rs.getString(1);
            }
        }
        return null;
    }

    public static void setClientId(Connection conn, String clientId) throws SQLException {
        ensureSystemTables(conn);
        String sql = "INSERT INTO system_meta (meta_key, meta_value) VALUES ('client_id', ?) " +
                     "ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, clientId);
            ps.executeUpdate();
        }
    }

    public static String getOrInitClientId(Connection conn, String fallbackDbPath) throws SQLException {
        String existing = getClientId(conn);
        if (existing != null && !existing.trim().isEmpty()) {
            return existing;
        }
        String derived = extractClientIdFromPath(fallbackDbPath);
        if (derived != null && !derived.trim().isEmpty()) {
            setClientId(conn, derived);
            return derived;
        }
        return null;
    }

    public static String extractClientIdFromPath(String pathStr) {
        if (pathStr == null || pathStr.trim().isEmpty() || ":memory:".equalsIgnoreCase(pathStr.trim())) {
            return "memory";
        }
        String fileName;
        try {
            fileName = Paths.get(pathStr).getFileName().toString();
        } catch (Exception e) {
            int slashIdx = Math.max(pathStr.lastIndexOf('/'), pathStr.lastIndexOf('\\'));
            fileName = slashIdx >= 0 ? pathStr.substring(slashIdx + 1) : pathStr;
        }
        int dotIdx = fileName.lastIndexOf('.');
        String baseName = dotIdx > 0 ? fileName.substring(0, dotIdx) : fileName;

        // 若帶有備份檔時間戳格式（如 client_A_20261107_174034 或 client_A_1_20261107_174034），以正則精確去除時間戳
        // 如此可精確區分 client_A_1 與 client_A_2，避免只截斷前兩段造成的 ID 衝突
        return baseName.replaceAll("_\\d{8}_\\d{6}$", "");
    }

    /**
     * v3 → v4 遷移（workstream C；與 MIGRATION-v4-audit-retention.sql 相同內容）。
     * 僅加法：audit_log 加 prev_hash/hash、voucher_attachments 加 sha256_hex、
     * destruction_log 加 fiscal_year/retention_years。SQLite 的 ALTER TABLE
     * ADD COLUMN 無 IF NOT EXISTS，故先以 PRAGMA table_info 檢查再補欄；
     * voucher_attachments / destruction_log 由各 Service 延遲建表，表不存在時跳過
     * （首次使用時由 ensure* 以含新欄位的建表語句建立）。
     * 注意：其他 workstream 亦可能提案 v4 遷移，協調者合併時須合併為同一 v4。
     * 舊版 audit_log 列升級後 hash 為 ''，驗證時列為 LEGACY_NO_HASH，不回填。
     */
    public static void migrateToV4(Connection conn) throws SQLException {
        if (tableExists(conn, "audit_log")) {
            if (!columnExists(conn, "audit_log", "prev_hash")) {
                try (Statement st = conn.createStatement()) {
                    st.execute("ALTER TABLE audit_log ADD COLUMN prev_hash TEXT NOT NULL DEFAULT 'GENESIS'");
                }
            }
            if (!columnExists(conn, "audit_log", "hash")) {
                try (Statement st = conn.createStatement()) {
                    st.execute("ALTER TABLE audit_log ADD COLUMN hash TEXT NOT NULL DEFAULT ''");
                }
            }
        }
        if (tableExists(conn, "voucher_attachments") && !columnExists(conn, "voucher_attachments", "sha256_hex")) {
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE voucher_attachments ADD COLUMN sha256_hex TEXT");
            }
        }
        if (tableExists(conn, "destruction_log")) {
            if (!columnExists(conn, "destruction_log", "fiscal_year")) {
                try (Statement st = conn.createStatement()) {
                    st.execute("ALTER TABLE destruction_log ADD COLUMN fiscal_year INTEGER");
                }
            }
            if (!columnExists(conn, "destruction_log", "retention_years")) {
                try (Statement st = conn.createStatement()) {
                    st.execute("ALTER TABLE destruction_log ADD COLUMN retention_years INTEGER");
                }
            }
        }
        // v4 稅務＋科目階層化（工作流 A）：僅新增科目，冪等 INSERT OR IGNORE。
        // 新建庫由 schema.sql 直接建立相同科目；舊庫升級在此補齊，否則 TaxService
        // 會因缺少 1142/2126 等科目而拒絕入帳。
        if (tableExists(conn, "accounts")) {
            try (Statement st = conn.createStatement()) {
                st.execute("INSERT OR IGNORE INTO accounts (code, name, type, normal_side, parent_id, is_leaf, enabled) VALUES "
                        + "('1100', '流動資產', 'ASSET', 'DEBIT', NULL, 0, 1),"
                        + "('1120', '應收帳款（統制）', 'ASSET', 'DEBIT', NULL, 0, 1),"
                        + "('1200', '存貨（統制）', 'ASSET', 'DEBIT', NULL, 0, 1),"
                        + "('1500', '不動產、廠房及設備（統制）', 'ASSET', 'DEBIT', NULL, 0, 1),"
                        + "('1700', '無形資產（統制）', 'ASSET', 'DEBIT', NULL, 0, 1),"
                        + "('2120', '應付稅捐（統制）', 'LIABILITY', 'CREDIT', NULL, 0, 1),"
                        + "('6100', '製造成本（統制）', 'EXPENSE', 'DEBIT', NULL, 0, 1)");
                st.execute("INSERT OR IGNORE INTO accounts (code, name, type, normal_side, parent_id, is_leaf, enabled) VALUES "
                        + "('1142', '進項稅額', 'ASSET', 'DEBIT', NULL, 1, 1),"
                        + "('1143', '留抵稅額', 'ASSET', 'DEBIT', NULL, 1, 1),"
                        + "('1144', '預付租金', 'ASSET', 'DEBIT', NULL, 1, 1),"
                        + "('1145', '預付保險費', 'ASSET', 'DEBIT', NULL, 1, 1),"
                        + "('1146', '暫付款', 'ASSET', 'DEBIT', NULL, 1, 1),"
                        + "('2126', '銷項稅額', 'LIABILITY', 'CREDIT', NULL, 1, 1),"
                        + "('2127', '應付營業稅', 'LIABILITY', 'CREDIT', NULL, 1, 1),"
                        + "('2128', '應付所得稅', 'LIABILITY', 'CREDIT', NULL, 1, 1),"
                        + "('2129', '應付費用', 'LIABILITY', 'CREDIT', NULL, 1, 1),"
                        + "('2130', '預收款項', 'LIABILITY', 'CREDIT', NULL, 1, 1),"
                        + "('1123', '備抵呆帳', 'ASSET', 'CREDIT', NULL, 1, 1),"
                        + "('1202', '備抵存貨跌價損失', 'ASSET', 'CREDIT', NULL, 1, 1),"
                        + "('1511', '累計折舊—不動產、廠房及設備', 'ASSET', 'CREDIT', NULL, 1, 1),"
                        + "('1512', '累計折舊—運輸設備', 'ASSET', 'CREDIT', NULL, 1, 1),"
                        + "('1701', '電腦軟體', 'ASSET', 'DEBIT', NULL, 1, 1),"
                        + "('1711', '累計攤銷—電腦軟體', 'ASSET', 'CREDIT', NULL, 1, 1),"
                        + "('5102', '存貨跌價損失', 'EXPENSE', 'DEBIT', NULL, 1, 1),"
                        + "('5209', '所得稅費用', 'EXPENSE', 'DEBIT', NULL, 1, 1),"
                        + "('5210', '呆帳費用', 'EXPENSE', 'DEBIT', NULL, 1, 1),"
                        + "('5211', '攤銷費用', 'EXPENSE', 'DEBIT', NULL, 1, 1),"
                        + "('6101', '製造成本—直接材料', 'EXPENSE', 'DEBIT', NULL, 1, 1),"
                        + "('6102', '製造成本—直接人工', 'EXPENSE', 'DEBIT', NULL, 1, 1),"
                        + "('6103', '製造費用', 'EXPENSE', 'DEBIT', NULL, 1, 1),"
                        + "('6201', '勞務成本', 'EXPENSE', 'DEBIT', NULL, 1, 1)");
                st.execute("UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '1120') WHERE code = '1123'");
                st.execute("UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '1200') WHERE code = '1202'");
                st.execute("UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '1500') WHERE code IN ('1511', '1512')");
                st.execute("UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '1700') WHERE code IN ('1701', '1711')");
                st.execute("UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '2120') WHERE code IN ('2126', '2127', '2128')");
                st.execute("UPDATE accounts SET parent_id = (SELECT id FROM accounts WHERE code = '6100') WHERE code IN ('6101', '6102', '6103')");
            }
        }
        // v4 EAS 部分（須在科目補齊之後執行，否則 classification 回填
        // 會漏掉本次新增的科目）：classification 欄位＋回填、fixed_assets 登記簿。
        // （本方法由 migrateSchema 在交易內呼叫；applyAdjustmentEasMigration
        // 偵測到 autoCommit=false 時不自行提交，交由外層統一提交。）
        applyAdjustmentEasMigration(conn);
    }

    /**
     * v4 → v5 遷移（固定資產處分／報廢；與 MIGRATION-v5-fixed-assets.sql 相同內容，冪等）。
     * 僅加法＋結構重建：fixed_assets 新增 disposal_date／disposal_proceeds_minor／
     * retired_date／disposal_voucher_id，並將 status CHECK 擴充為
     * ('ACTIVE','DISPOSED','RETIRED')。SQLite 無法以 ALTER 修改 CHECK，故以
     * 「更名 → 建新表 → 複製 → 刪舊表」重建；重建前先以 PRAGMA table_info
     * 補欄（若表為 v4 定義但遷移中途已補欄，仍可續行），再以 sqlite_master.sql
     * 檢查是否已含 RETIRED，未含才重建。表不存在時跳過（首次使用時由
     * AdjustmentService.ensureFixedAssetTable 以含新欄位的建表語句建立）。
     * 本方法不管理交易：由 migrateSchema 在升級交易內呼叫。
     */
    public static void migrateToV5(Connection conn) throws SQLException {
        if (!tableExists(conn, "fixed_assets")) {
            return;
        }
        if (!columnExists(conn, "fixed_assets", "disposal_date")) {
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE fixed_assets ADD COLUMN disposal_date TEXT");
            }
        }
        if (!columnExists(conn, "fixed_assets", "disposal_proceeds_minor")) {
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE fixed_assets ADD COLUMN disposal_proceeds_minor INTEGER");
            }
        }
        if (!columnExists(conn, "fixed_assets", "retired_date")) {
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE fixed_assets ADD COLUMN retired_date TEXT");
            }
        }
        if (!columnExists(conn, "fixed_assets", "disposal_voucher_id")) {
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER TABLE fixed_assets ADD COLUMN disposal_voucher_id INTEGER REFERENCES vouchers(id)");
            }
        }
        String tableSql = null;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name='fixed_assets'")) {
            if (rs.next()) {
                tableSql = rs.getString(1);
            }
        }
        if (tableSql != null && !tableSql.contains("RETIRED")) {
            try (Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS fixed_assets_v4");
                st.execute("ALTER TABLE fixed_assets RENAME TO fixed_assets_v4");
                st.execute("CREATE TABLE fixed_assets ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                        + "asset_code TEXT NOT NULL UNIQUE, "
                        + "name TEXT NOT NULL, "
                        + "asset_account_code TEXT NOT NULL, "
                        + "cost_minor INTEGER NOT NULL CHECK (cost_minor > 0), "
                        + "useful_life_months INTEGER NOT NULL CHECK (useful_life_months > 0), "
                        + "accumulated_depreciation_account_code TEXT NOT NULL, "
                        + "depreciation_expense_account_code TEXT NOT NULL, "
                        + "start_date TEXT NOT NULL, "
                        + "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','DISPOSED','RETIRED')), "
                        + "disposal_date TEXT, "
                        + "disposal_proceeds_minor INTEGER, "
                        + "retired_date TEXT, "
                        + "disposal_voucher_id INTEGER REFERENCES vouchers(id))");
                st.execute("INSERT INTO fixed_assets ("
                        + "id, asset_code, name, asset_account_code, cost_minor, useful_life_months, "
                        + "accumulated_depreciation_account_code, depreciation_expense_account_code, "
                        + "start_date, status, disposal_date, disposal_proceeds_minor, retired_date, "
                        + "disposal_voucher_id) SELECT "
                        + "id, asset_code, name, asset_account_code, cost_minor, useful_life_months, "
                        + "accumulated_depreciation_account_code, depreciation_expense_account_code, "
                        + "start_date, status, disposal_date, disposal_proceeds_minor, retired_date, "
                        + "disposal_voucher_id FROM fixed_assets_v4");
                st.execute("DROP TABLE fixed_assets_v4");
            }
        }
    }

    /**
     * v5 → v6 遷移（五項優化；與 MIGRATION-v6-optimization.sql 等價、冪等）。
     *
     * <p>內容：營業外損益科目 7201／7202（INSERT OR IGNORE）、fixed_assets
     * 重建為 v6 定義（新增 salvage_value_minor 殘值欄位，預設 0；既有資產
     * 殘值 0，與舊版全額攤提完全一致）、retention_closing 決算終了日表、
     * 期間一致性觸發器（經 upgradeTriggers 由 schema.sql 重建全部觸發器）。</p>
     *
     * <p>由 {@link #migrateSchema} 在 v6 升級交易內呼叫；亦可單獨呼叫（此時本方法
     * 自行管理交易）。若呼叫端已在交易內（autoCommit=false），本方法不提交、
     * 不回滾，交由呼叫端統一提交。</p>
     */
    public static void migrateToV6(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            // 1. 營業外損益科目 7201／7202（可重複執行）
            try (Statement st = conn.createStatement()) {
                st.execute("INSERT OR IGNORE INTO accounts (code, name, type, normal_side, is_leaf, enabled, classification) VALUES "
                        + "('7201', '處分不動產、廠房及設備利益', 'REVENUE', 'CREDIT', 1, 1, NULL), "
                        + "('7202', '處分不動產、廠房及設備損失', 'EXPENSE', 'DEBIT', 1, 1, NULL)");
            }
            // 2. fixed_assets：補殘值欄位；若 CHECK 約束尚未到位則重建為 v6 定義
            if (tableExists(conn, "fixed_assets")) {
                if (!columnExists(conn, "fixed_assets", "salvage_value_minor")) {
                    try (Statement st = conn.createStatement()) {
                        st.execute("ALTER TABLE fixed_assets ADD COLUMN salvage_value_minor INTEGER NOT NULL DEFAULT 0");
                    }
                }
                String tableSql = null;
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name='fixed_assets'")) {
                    if (rs.next()) {
                        tableSql = rs.getString(1);
                    }
                }
                if (tableSql != null && !tableSql.contains("salvage_value_minor < cost_minor")) {
                    try (Statement st = conn.createStatement()) {
                        st.execute("DROP TABLE IF EXISTS fixed_assets_v5");
                        st.execute("ALTER TABLE fixed_assets RENAME TO fixed_assets_v5");
                        st.execute("CREATE TABLE fixed_assets ("
                                + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                                + "asset_code TEXT NOT NULL UNIQUE, "
                                + "name TEXT NOT NULL, "
                                + "asset_account_code TEXT NOT NULL, "
                                + "cost_minor INTEGER NOT NULL CHECK (cost_minor > 0), "
                                + "useful_life_months INTEGER NOT NULL CHECK (useful_life_months > 0), "
                                + "salvage_value_minor INTEGER NOT NULL DEFAULT 0 "
                                + "CHECK (salvage_value_minor >= 0 AND salvage_value_minor < cost_minor), "
                                + "accumulated_depreciation_account_code TEXT NOT NULL, "
                                + "depreciation_expense_account_code TEXT NOT NULL, "
                                + "start_date TEXT NOT NULL, "
                                + "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','DISPOSED','RETIRED')), "
                                + "disposal_date TEXT, "
                                + "disposal_proceeds_minor INTEGER, "
                                + "retired_date TEXT, "
                                + "disposal_voucher_id INTEGER REFERENCES vouchers(id))");
                        st.execute("INSERT INTO fixed_assets ("
                                + "id, asset_code, name, asset_account_code, cost_minor, useful_life_months, "
                                + "salvage_value_minor, accumulated_depreciation_account_code, "
                                + "depreciation_expense_account_code, start_date, status, disposal_date, "
                                + "disposal_proceeds_minor, retired_date, disposal_voucher_id) SELECT "
                                + "id, asset_code, name, asset_account_code, cost_minor, useful_life_months, "
                                + "salvage_value_minor, accumulated_depreciation_account_code, "
                                + "depreciation_expense_account_code, start_date, status, disposal_date, "
                                + "disposal_proceeds_minor, retired_date, disposal_voucher_id FROM fixed_assets_v5");
                        st.execute("DROP TABLE fixed_assets_v5");
                    }
                }
            }
            // 3. retention_closing：每會計年度之決算程序終了日（商業會計法第 38 條起算日）
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS retention_closing ("
                        + "fiscal_year INTEGER PRIMARY KEY, "
                        + "closing_completed_date TEXT NOT NULL)");
            }
            // 4. 期間一致性觸發器：由 schema.sql 重建全部觸發器（含 v6 新增三個）
            upgradeTriggers(conn);
            if (manageTransaction) {
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v6 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /**
     * 遷移至 v7（port r8–r13：銷毀批次／更正歷程／附件 HMAC 欄位）。
     * <ul>
     *   <li>新增 {@code annual_closing_completion_history}：年度決算終了日更正歷程（P7）。</li>
     *   <li>{@code destruction_log} 補 {@code batch_id}/{@code record_date}/
     *       {@code closing_completion_date}/{@code status} 欄位，並對
     *       {@code (data_type, target_ref)} 建 UNIQUE 索引（重複銷毀核准防護，P7；
     *       既有重複資料存在時索引建立改為 best-effort，不阻斷升級）。</li>
     *   <li>{@code voucher_attachments} 補 HMAC／作廢欄位（P5）。</li>
     * </ul>
     * 由 {@link #migrateSchema} 在 v7 升級交易內呼叫；亦可單獨呼叫（自行管理交易）。
     */
    public static void migrateToV7(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            // 1. 年度決算終了日更正歷程
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS annual_closing_completion_history ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                        + "fiscal_year INTEGER NOT NULL, "
                        + "old_completion_date TEXT NOT NULL, "
                        + "new_completion_date TEXT NOT NULL, "
                        + "reason TEXT NOT NULL, "
                        + "corrected_by TEXT NOT NULL, "
                        + "corrected_at TEXT NOT NULL DEFAULT (datetime('now','localtime')))");
            }
            // 2. destruction_log 批次／狀態欄位（既有表若不存在則略過）
            if (tableExists(conn, "destruction_log")) {
                if (!columnExists(conn, "destruction_log", "batch_id")) {
                    try (Statement st = conn.createStatement()) {
                        st.execute("ALTER TABLE destruction_log ADD COLUMN batch_id TEXT NOT NULL DEFAULT 'LEGACY-BATCH'");
                    }
                }
                if (!columnExists(conn, "destruction_log", "record_date")) {
                    try (Statement st = conn.createStatement()) {
                        st.execute("ALTER TABLE destruction_log ADD COLUMN record_date TEXT");
                    }
                }
                if (!columnExists(conn, "destruction_log", "closing_completion_date")) {
                    try (Statement st = conn.createStatement()) {
                        st.execute("ALTER TABLE destruction_log ADD COLUMN closing_completion_date TEXT");
                    }
                }
                if (!columnExists(conn, "destruction_log", "status")) {
                    try (Statement st = conn.createStatement()) {
                        st.execute("ALTER TABLE destruction_log ADD COLUMN status TEXT NOT NULL DEFAULT 'APPROVED_PENDING_EXECUTION'");
                    }
                }
                // UNIQUE(data_type, target_ref)：重複核准防護；既有重複資料時 best-effort
                try (Statement st = conn.createStatement()) {
                    st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_unique_target "
                            + "ON destruction_log (data_type, target_ref)");
                } catch (SQLException ignored) {
                    // 既有重複資料：索引無法建立，程式層 pre-check 仍可防護，升級不中斷
                }
            }
            // 3. voucher_attachments HMAC／作廢欄位（既有表若不存在則略過）
            if (tableExists(conn, "voucher_attachments")) {
                String[] cols = {
                        "doc_no TEXT",
                        "doc_date TEXT",
                        "digital_signature TEXT",
                        "key_version TEXT NOT NULL DEFAULT 'v1'",
                        "status TEXT NOT NULL DEFAULT 'ACTIVE'",
                        "void_reason TEXT",
                        "voided_by TEXT",
                        "voided_at TEXT"
                };
                for (String col : cols) {
                    String colName = col.split(" ")[0];
                    if (!columnExists(conn, "voucher_attachments", colName)) {
                        try (Statement st = conn.createStatement()) {
                            st.execute("ALTER TABLE voucher_attachments ADD COLUMN " + col);
                        }
                    }
                }
            }
            if (manageTransaction) {
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v7 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /**
     * 遷移至 v8（leftover-r13-items，port 自 r13）：補入 r13 種子科目
     * 1103 零用金、1104 約當現金、2123 應付設備款、2201 長期借款
     * （代號／名稱／類別／正常方向／末級／啟用皆照 r13 原值；
     * classification 依 main 慣例：1103／1104／2123 為 CURRENT，
     * 2201 長期借款為 NON_CURRENT，與 v4 代號區間回填規則一致）。
     * INSERT OR IGNORE，冪等；若舊庫曾自行建立同代號科目，不覆寫。
     * 由 {@link #migrateSchema} 在 v8 升級交易內呼叫；亦可單獨呼叫（自行管理交易）。
     */
    public static void migrateToV8(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            try (Statement st = conn.createStatement()) {
                st.execute("INSERT OR IGNORE INTO accounts (code, name, type, normal_side, is_leaf, enabled, classification) VALUES "
                        + "('1103', '零用金', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'), "
                        + "('1104', '約當現金', 'ASSET', 'DEBIT', 1, 1, 'CURRENT'), "
                        + "('2123', '應付設備款', 'LIABILITY', 'CREDIT', 1, 1, 'CURRENT'), "
                        + "('2201', '長期借款', 'LIABILITY', 'CREDIT', 1, 1, 'NON_CURRENT')");
            }
            if (manageTransaction) {
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v8 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /**
     * 遷移至 v9（驗收改善，MIGRATION-v9-acceptance.sql 的 Java 對等執行器，冪等）。
     *
     * <p>內容：vouchers.voucher_name、voucher_signatures、custody_records／
     * custody_access_log、backup_records／restore_drill_records、
     * schema_migrations、fixed_assets.depreciation_method＋
     * depreciation_method_history、report_notes、tax_rate_versions（含 5 筆
     * 種子稅率）、regulation_versions（含 4 筆法規 v1 登記）、OCI 科目
     * 3401／3402／3403。</p>
     *
     * <p>執行方式：讀取 classpath 資源 {@code /sql/MIGRATION-v9-acceptance.sql}
     * 並逐句執行。SQLite 的 ALTER TABLE ADD COLUMN 不支援 IF NOT EXISTS，
     * 故執行器在執行 ALTER 句前以 PRAGMA table_info 檢查、欄位已存在時跳過
     * （等效於 YearEndSchema.safeAddColumn；其餘語句本身即為 IF NOT EXISTS／
     * INSERT OR IGNORE／NOT EXISTS，天然冪等）。由 {@link #migrateSchema}
     * 在 v9 升級交易內呼叫；亦可單獨呼叫（自行管理交易）。</p>
     */
    public static void migrateToV9(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            List<String> statements = loadMigrationStatements("/sql/MIGRATION-v9-acceptance.sql");
            try (Statement st = conn.createStatement()) {
                for (String sql : statements) {
                    if (isRedundantAddColumn(conn, sql)) {
                        continue;
                    }
                    st.execute(sql);
                }
            }
            if (manageTransaction) {
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v9 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /**
     * 遷移至 v10（用量型折舊，MIGRATION-v10-usage-depreciation.sql 的 Java
     * 對等執行器，冪等）。
     *
     * <p>內容：fixed_assets.estimated_total_units／estimated_total_hours
     * （用量型方法預估總量持久化，既有資產為 NULL、不臆測總量）、
     * depreciation_usage_history 每月用量歷史表（含索引與不可竄改觸發器，
     * 僅允許 voucher_id 由 NULL 補連結）。只含加法，不移除既有觸發器。</p>
     *
     * <p>執行方式與 {@link #migrateToV9} 相同：讀取 classpath 資源
     * {@code /sql/MIGRATION-v10-usage-depreciation.sql} 逐句執行，ALTER
     * 句先以 PRAGMA table_info 檢查、欄位已存在時跳過。由
     * {@link #migrateSchema} 在 v10 升級交易內呼叫；亦可單獨呼叫
     * （自行管理交易）。</p>
     */
    public static void migrateToV10(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            List<String> statements = loadMigrationStatements("/sql/MIGRATION-v10-usage-depreciation.sql");
            try (Statement st = conn.createStatement()) {
                for (String sql : statements) {
                    if (isRedundantAddColumn(conn, sql)) {
                        continue;
                    }
                    st.execute(sql);
                }
            }
            if (manageTransaction) {
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v10 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /**
     * 遷移至 v11（公司名稱逐張快照，MIGRATION-v11-voucher-company-name.sql
     * 的 Java 對等執行器，冪等）。
     *
     * <p>內容：vouchers.company_name（建立傳票時自 system_meta.company_name
     * 快照寫入；舊傳票以目前 system_meta 值回填，未設定時維持 NULL、
     * 不發明名稱）。回填已過帳傳票須暫時移除 trg_voucher_no_update，
     * 於同一交易內以與 schema.sql 逐字相同的定義重建，失敗整體回滾；
     * 遷移完成後觸發器保護範圍不變。只含加法，不移除既有保護。</p>
     *
     * <p>執行方式與 {@link #migrateToV10} 相同：讀取 classpath 資源
     * {@code /sql/MIGRATION-v11-voucher-company-name.sql} 逐句執行，ALTER
     * 句先以 PRAGMA table_info 檢查、欄位已存在時跳過。由
     * {@link #migrateSchema} 在 v11 升級交易內呼叫；亦可單獨呼叫
     * （自行管理交易）。</p>
     */
    public static void migrateToV11(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            List<String> statements = loadMigrationStatements("/sql/MIGRATION-v11-voucher-company-name.sql");
            try (Statement st = conn.createStatement()) {
                for (String sql : statements) {
                    if (isRedundantAddColumn(conn, sql)) {
                        continue;
                    }
                    st.execute(sql);
                }
            }
            if (manageTransaction) {
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v11 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /**
     * 讀取一支遷移 SQL 資源檔並切分為逐句清單（與 {@link #loadSchemaStatements}
     * 相同切分規則：跳過 {@code --} 註解行與空行；觸發器以 BEGIN ... END;
     * 為句界，其餘以行尾 {@code ;} 為句界——v10 遷移檔含觸發器）。
     */
    private static List<String> loadMigrationStatements(String resourcePath) throws SQLException {
        List<String> list = new ArrayList<>();
        InputStream is = DbManager.class.getResourceAsStream(resourcePath);
        if (is == null) {
            Path fallback = Paths.get("src/main/resources" + resourcePath);
            if (Files.exists(fallback)) {
                try {
                    is = Files.newInputStream(fallback);
                } catch (Exception e) {
                    throw new SQLException("無法讀取遷移檔案 " + resourcePath, e);
                }
            }
        }
        if (is == null) {
            throw new SQLException("找不到遷移資源檔案 " + resourcePath);
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            boolean inTrigger = false;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.startsWith("--") || trimmed.isEmpty()) {
                    continue;
                }
                if (trimmed.toUpperCase().contains("CREATE TRIGGER")) {
                    inTrigger = true;
                }
                sb.append(line).append("\n");
                if (!inTrigger) {
                    if (trimmed.endsWith(";")) {
                        list.add(sb.toString().trim());
                        sb.setLength(0);
                    }
                } else if (trimmed.equalsIgnoreCase("END;")) {
                    list.add(sb.toString().trim());
                    sb.setLength(0);
                    inTrigger = false;
                }
            }
            if (!sb.toString().trim().isEmpty()) {
                list.add(sb.toString().trim());
            }
        } catch (Exception e) {
            throw new SQLException("解析遷移檔案失敗 " + resourcePath + ": " + e.getMessage(), e);
        }
        return list;
    }

    /** 冪等 ALTER 守衛：ALTER TABLE ... ADD COLUMN 句，若欄位已存在即跳過執行。 */
    private static final Pattern ADD_COLUMN_PATTERN =
            Pattern.compile("(?i)^ALTER\\s+TABLE\\s+(\\S+)\\s+ADD\\s+COLUMN\\s+(\\S+).*", Pattern.DOTALL);

    private static boolean isRedundantAddColumn(Connection conn, String sql) throws SQLException {
        Matcher m = ADD_COLUMN_PATTERN.matcher(sql.trim());
        if (!m.matches()) {
            return false;
        }
        String table = m.group(1).replace("\"", "").replace("`", "");
        String column = m.group(2).replace("\"", "").replace("`", "");
        return columnExists(conn, table, column);
    }

    /**
     * 寫入 schema 遷移稽核紀錄（每次執行 schema 遷移時呼叫，由呼叫端交易包覆，
     * 遷移失敗即隨事務回滾）。
     *
     * <ul>
     *   <li>{@code schema_migrations}：寫入目標版本、執行時間（本地時間）與操作人
     *       （目前登入使用者，未登入時為 SYSTEM）；同一版本重複寫入時更新時間／操作人。</li>
     *   <li>{@code audit_log}：寫入一筆 {@code SCHEMA_MIGRATE}，target 為
     *       {@code schema}、record_id 為目標版本、old_data／new_data 為
     *       {@code v<舊版>}／{@code v<新版>}。雜湊鏈格式與
     *       {@code AuditDao} 完全相同（canonical 字串以 {@code |} 連接
     *       prevHash／action／target／recordId／operator／oldData／newData／
     *       createdAt，SHA-256 小寫十六進位；本類別不依賴 dao 層，故在此
     *       內聯實作，與 AuditDao.computeHash 相同格式）。</li>
     * </ul>
     */
    public static void recordMigrationAudit(Connection conn, int fromVersion, int toVersion) throws SQLException {
        String operator = SessionContext.getUser();
        if (operator == null || operator.isBlank()) {
            operator = "SYSTEM";
        }
        String appliedAt = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS schema_migrations ("
                    + "version INTEGER PRIMARY KEY, "
                    + "applied_at TEXT NOT NULL, "
                    + "operator TEXT)");
        }
        String upsert = "INSERT INTO schema_migrations (version, applied_at, operator) VALUES (?, ?, ?) "
                + "ON CONFLICT(version) DO UPDATE SET applied_at = excluded.applied_at, "
                + "operator = excluded.operator";
        try (PreparedStatement ps = conn.prepareStatement(upsert)) {
            ps.setInt(1, toVersion);
            ps.setString(2, appliedAt);
            ps.setString(3, operator);
            ps.executeUpdate();
        }
        if (!tableExists(conn, "audit_log")) {
            return;
        }
        ensureAuditHashColumns(conn);
        String prevHash = "GENESIS";
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT hash FROM audit_log ORDER BY id DESC LIMIT 1")) {
            if (rs.next()) {
                String h = rs.getString(1);
                if (h != null && !h.isBlank()) {
                    prevHash = h;
                }
            }
        }
        String action = "SCHEMA_MIGRATE";
        String target = "schema";
        String oldData = "v" + fromVersion;
        String newData = "v" + toVersion;
        String hash = computeAuditHash(prevHash, action, target, (long) toVersion, operator, oldData, newData, appliedAt);
        String sql = "INSERT INTO audit_log (action, target, record_id, operator, old_data, new_data, "
                + "created_at, prev_hash, hash) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, action);
            ps.setString(2, target);
            ps.setLong(3, toVersion);
            ps.setString(4, operator);
            ps.setString(5, oldData);
            ps.setString(6, newData);
            ps.setString(7, appliedAt);
            ps.setString(8, prevHash);
            ps.setString(9, hash);
            ps.executeUpdate();
        }
    }

    /** 冪等補欄：舊版 audit_log 若缺少 prev_hash/hash 欄位，在此補上（與 AuditDao.ensureHashColumns 相同語意）。 */
    private static void ensureAuditHashColumns(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            if (!columnExists(conn, "audit_log", "prev_hash")) {
                st.execute("ALTER TABLE audit_log ADD COLUMN prev_hash TEXT NOT NULL DEFAULT 'GENESIS'");
            }
            if (!columnExists(conn, "audit_log", "hash")) {
                st.execute("ALTER TABLE audit_log ADD COLUMN hash TEXT NOT NULL DEFAULT ''");
            }
        }
    }

    /** 雜湊鏈雜湊：與 AuditDao.computeHash 相同的 canonical 格式與 SHA-256。 */
    private static String computeAuditHash(String prevHash, String action, String target, Long recordId,
                                           String operator, String oldData, String newData, String createdAt) throws SQLException {
        String canonical = nullToEmpty(prevHash) + "|"
                + nullToEmpty(action) + "|"
                + nullToEmpty(target) + "|"
                + (recordId == null ? "" : recordId.toString()) + "|"
                + nullToEmpty(operator) + "|"
                + nullToEmpty(oldData) + "|"
                + nullToEmpty(newData) + "|"
                + nullToEmpty(createdAt);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new SQLException("遷移稽核雜湊計算失敗: " + e.getMessage(), e);
        }
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static boolean tableExists(Connection conn, String table) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT count(*) FROM sqlite_master WHERE type='table' AND name=?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }

    private static boolean columnExists(Connection conn, String table, String column) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) {
                    return true;
                }
            }
        }
        return false;
    }

    public static void upgradeTriggers(Connection conn) throws SQLException {
        // 先刪除舊有或過時的 Trigger
        String[] dropTriggers = {
                "trg_voucher_no_delete",
                "trg_voucher_no_update",
                "trg_voucher_status_lock",
                "trg_voucher_balance_on_post",
                "trg_entry_no_insert_on_posted",
                "trg_entry_no_update_on_posted",
                "trg_entry_no_delete_on_posted",
                "trg_period_locked",
                "trg_period_locked_update",
                "trg_voucher_date_period_insert",
                "trg_voucher_date_period_update",
                "trg_audit_immutable",
                "trg_audit_immutable_update",
                "trg_audit_immutable_delete",
                "trg_vouchers_fts_ai",
                "trg_vouchers_fts_ad",
                "trg_vouchers_fts_au"
        };

        try (Statement st = conn.createStatement()) {
            for (String trg : dropTriggers) {
                st.execute("DROP TRIGGER IF EXISTS " + trg + ";");
            }

            // 重新建立最新安全 Trigger
            List<String> statements = loadSchemaStatements();
            for (String sql : statements) {
                String upper = sql.trim().toUpperCase();
                if (upper.startsWith("CREATE TRIGGER")) {
                    st.execute(sql);
                }
            }
        }
    }

    private static List<String> loadSchemaStatements() throws SQLException {
        List<String> list = new ArrayList<>();
        InputStream is = DbManager.class.getResourceAsStream("/sql/schema.sql");
        if (is == null) {
            Path fallback = Paths.get("src/main/resources/sql/schema.sql");
            if (Files.exists(fallback)) {
                try {
                    is = Files.newInputStream(fallback);
                } catch (Exception e) {
                    throw new SQLException("無法讀取 schema.sql 檔案", e);
                }
            }
        }
        if (is == null) {
            throw new SQLException("找不到 schema.sql 資源檔案");
        }

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            boolean inTrigger = false;

            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.startsWith("--") || trimmed.isEmpty()) {
                    continue;
                }

                if (trimmed.toUpperCase().contains("CREATE TRIGGER")) {
                    inTrigger = true;
                }

                sb.append(line).append("\n");

                if (!inTrigger) {
                    if (trimmed.endsWith(";")) {
                        list.add(sb.toString().trim());
                        sb.setLength(0);
                    }
                } else {
                    if (trimmed.equalsIgnoreCase("END;")) {
                        list.add(sb.toString().trim());
                        sb.setLength(0);
                        inTrigger = false;
                    }
                }
            }
            if (!sb.toString().trim().isEmpty()) {
                list.add(sb.toString().trim());
            }
        } catch (Exception e) {
            throw new SQLException("解析 schema.sql 失敗: " + e.getMessage(), e);
        }
        return list;
    }
}
