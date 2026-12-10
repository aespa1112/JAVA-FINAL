package com.ledger.config;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class DbManager {

    public static final int CURRENT_SCHEMA_VERSION = 6;

    private static final String[] PRAGMAS = {
            "PRAGMA journal_mode = WAL;",     // 讀寫並行，查報表時不阻塞寫入
            "PRAGMA foreign_keys = ON;",      // SQLite 預設關閉，必須手動開啟
            "PRAGMA synchronous = FULL;",     // 財務資料優先確保耐久性，不犧牲安全換效能
            "PRAGMA busy_timeout = 5000;",
            "PRAGMA cache_size = -8000;"      // 約 8MB 分頁快取
    };

    private static String currentDbPath = "data/client_A.db";
    private static Connection currentConnection;
    private static final Map<String, Connection> tenantConnections = new ConcurrentHashMap<>();
    private static final ThreadLocal<String> currentTenant = new ThreadLocal<>();

    private DbManager() {
    }

    public static synchronized Connection get() throws SQLException {
        String tenant = currentTenant.get();
        if (tenant != null && !tenant.isBlank()) {
            return getForTenant(tenant);
        }
        if (currentConnection == null || currentConnection.isClosed()) {
            openConnection(currentDbPath);
        }
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("close".equals(method.getName())) {
                        return null; // 保持單一連線開啟，忽略外層 try-with-resources 的關閉請求
                    }
                    if ("isClosed".equals(method.getName())) {
                        return currentConnection == null || currentConnection.isClosed();
                    }
                    try {
                        return method.invoke(currentConnection, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                }
        );
    }

    public static void setCurrentTenant(String tenantId) {
        currentTenant.set(tenantId);
    }

    public static String getCurrentTenant() {
        return currentTenant.get();
    }

    public static void clearCurrentTenant() {
        currentTenant.remove();
    }

    public static synchronized Connection getForTenant(String tenantId) throws SQLException {
        if (tenantId == null || tenantId.isBlank()) {
            return get();
        }
        String dbPath = resolveTenantDbPath(tenantId);
        return getForDb(dbPath);
    }

    public static synchronized Connection getForDb(String dbPath) throws SQLException {
        Connection conn = tenantConnections.get(dbPath);
        if (conn == null || conn.isClosed()) {
            conn = createRawConnection(dbPath);
            tenantConnections.put(dbPath, conn);
        }
        final Connection targetConn = conn;
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    if ("close".equals(method.getName())) {
                        return null; // 保持租戶連線持續有效，忽略 try-with-resources 關閉
                    }
                    if ("isClosed".equals(method.getName())) {
                        return targetConn == null || targetConn.isClosed();
                    }
                    try {
                        return method.invoke(targetConn, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                }
        );
    }

    public static String resolveTenantDbPath(String tenantId) {
        String clean = tenantId.trim().replaceAll("[^a-zA-Z0-9_.-]", "_");
        return "data/" + clean + ".db";
    }

    public static synchronized void closeTenant(String tenantId) {
        String dbPath = resolveTenantDbPath(tenantId);
        Connection conn = tenantConnections.remove(dbPath);
        if (conn != null) {
            try {
                if (!conn.isClosed()) conn.close();
            } catch (SQLException ignored) {}
        }
    }

    public static synchronized void closeAllTenants() {
        for (Connection conn : tenantConnections.values()) {
            if (conn != null) {
                try {
                    if (!conn.isClosed()) conn.close();
                } catch (SQLException ignored) {}
            }
        }
        tenantConnections.clear();
        closeCurrent();
    }

    public static synchronized void switchDatabase(String dbPath) throws SQLException {
        closeCurrent();
        currentDbPath = dbPath;
        openConnection(dbPath);
    }

    public static synchronized String getCurrentDbPath() {
        return currentDbPath;
    }

    public static synchronized void closeCurrent() {
        if (currentConnection != null) {
            try {
                if (!currentConnection.isClosed()) {
                    currentConnection.close();
                }
            } catch (SQLException ignored) {
            }
            currentConnection = null;
        }
    }

    private static void openConnection(String dbPath) throws SQLException {
        currentConnection = createRawConnection(dbPath);
    }

    public static Connection createRawConnection(String dbPath) throws SQLException {
        boolean isMemory = ":memory:".equalsIgnoreCase(dbPath);
        if (!isMemory) {
            Path path = Paths.get(dbPath);
            Path parent = path.getParent();
            if (parent != null && !Files.exists(parent)) {
                try {
                    Files.createDirectories(parent);
                } catch (Exception e) {
                    throw new SQLException("無法建立資料庫目錄: " + parent, e);
                }
            }
        }

        String url = "jdbc:sqlite:" + dbPath;
        Connection conn = DriverManager.getConnection(url);
        applyPragmas(conn);
        migrateSchema(conn);
        return conn;
    }

    public static void applyPragmas(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            for (String pragma : PRAGMAS) {
                st.execute(pragma);
            }
        }
    }

    public static void migrateSchema(Connection conn) throws SQLException {
        boolean tablesExist = false;
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT count(*) FROM sqlite_master WHERE type='table' AND name='accounts'")) {
            if (rs.next() && rs.getInt(1) > 0) {
                tablesExist = true;
            }
        }

        if (!tablesExist) {
            // 全新資料庫，執行全套建表腳本
            initFullSchema(conn);
            setSchemaVersion(conn, CURRENT_SCHEMA_VERSION);
            getOrInitClientId(conn, currentDbPath);
            return;
        }

        int version = getSchemaVersion(conn);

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
                    getOrInitClientId(conn, currentDbPath);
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
                // 寫入 system_meta（在交易內，若遷移拋出例外，版本號隨事務 100% 回滾）
                setSchemaVersion(conn, CURRENT_SCHEMA_VERSION);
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
