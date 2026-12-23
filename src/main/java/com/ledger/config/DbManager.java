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
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.ledger.dao.AuditDao;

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
 *       租用連線數（含輔助租賃，見下）。</li>
 *   <li>輔助租賃／上限／逾時回收（H2，2026-12-14）：系統型直連（租戶授權庫
 *       {@code tenant_auth.db}、使用者庫 {@code system_users.db}、備份檔／演練
 *       暫存庫）經 {@link #openAuxiliaryLease(String, LeaseKind)} 納入同一租賃
 *       登記記帳，但<b>不</b>執行帳套 schema 遷移、<b>不</b>經租戶授權閘門
 *       （授權檢查本身即使用授權庫，經閘門會遞迴）；入口以 kind＋路徑白名單
 *       ＋呼叫端檢查限制用途，不得用來繞過授權開啟帳套庫。同時租賃總數
 *       （帳套＋輔助）上限 {@link #MAX_ACTIVE_LEASES}（32）條，超過拒絕新租賃；
 *       非備份租賃開啟逾 {@link #LEASE_TIMEOUT_MILLIS}（30 分鐘）未歸還者，
 *       於下一次新租賃開啟前掃描強制回收（不另開背景執行緒），回收寫入
 *       {@code LEASE_TIMEOUT_RECLAIMED} 審計（盡力而為，失敗僅 log 警告）；
 *       備份租賃（kind=BACKUP）豁免逾時回收（計入上限），避免長備份／演練
 *       中途斷連。唯讀身分探測 {@link #readInternalClientIdReadOnly} 不納入
 *       記帳（理由見該方法說明）。</li>
 *   <li>遷移：schema v17；{@link #verifyAndRepairSchemaIntegrity} 完整性檢查。</li>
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

    public static final int CURRENT_SCHEMA_VERSION = 17;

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

    private static final Logger LOG = Logger.getLogger(DbManager.class.getName());

    /**
     * 同時租賃總數上限（H2）：帳套租賃（get／getForTenant／getForDb）與
     * 輔助租賃（{@link #openAuxiliaryLease}）合計不得超過此數，超過時新
     * 租賃以 SQLException 拒絕（訊息含目前數與上限）。正常單次操作同時
     * 持有的連線數遠低於此（交易連線 1 條＋授權查詢輔助連線 1 條短暫
     * 持有、備份演練 2 條、AuthService 初始化巢狀 2 條），32 條為防
     * 連線洩漏累積的安全上限，而非正常流程會觸及的門檻；授權檢查路徑
     * 在上限已滿時被拒即 fail-closed（拒絕開啟租戶庫），不放行。
     */
    public static final int MAX_ACTIVE_LEASES = 32;

    /**
     * 租賃逾時回收門檻（H2）：非豁免租賃開啟後逾此時間（30 分鐘）仍未
     * 歸還者，於下一次新租賃開啟前掃描時強制回收（關閉底層連線、移除
     * 登記、盡力寫入 LEASE_TIMEOUT_RECLAIMED 審計）。不另開背景執行緒，
     * 避免生命週期複雜化；無新租賃開啟時逾時連線暫留至下次開啟才回收。
     * 備份租賃（kind=BACKUP）豁免回收，見 {@link LeaseKind#BACKUP}。
     */
    public static final long LEASE_TIMEOUT_MILLIS = 30L * 60L * 1000L;

    /** 使用者帳號庫路徑（AuthService 使用；非帳套庫，不得作為帳套開啟／遷移）。 */
    public static final String USER_AUTH_DB_PATH = "data/system_users.db";

    /**
     * 租賃種類（H2）。{@link #LEDGER} 為帳套租賃，僅能經
     * {@link #get()}／{@link #getForTenant(String)}／{@link #getForDb(String)}
     * 取得（經租戶授權閘門＋schema 遷移）；其餘為輔助租賃，經
     * {@link #openAuxiliaryLease(String, LeaseKind)} 取得，納入同一登記
     * 記帳與上限，但不遷移、不經授權閘門，路徑與呼叫端受嚴格限制。
     */
    public enum LeaseKind {
        /** 帳套庫租賃（授權閘門＋遷移；不豁免逾時回收）。 */
        LEDGER,
        /** 租戶授權庫（僅 {@code data/system/tenant_auth.db}，僅 TenantSecurityService）。 */
        TENANT_AUTH,
        /** 使用者帳號庫（僅 {@code data/system_users.db}，僅 AuthService）。 */
        USER_AUTH,
        /**
         * 備份檔／還原演練暫存庫（僅 BackupService，僅既有檔案）。
         * 豁免逾時回收（長備份／演練不得中途斷連），但計入租賃上限。
         */
        BACKUP
    }

    /**
     * 租賃拒絕的結構化原因碼（I4）。需要程式化判別拒絕原因的呼叫端
     * （例如 BackupService 完整性檢查區分「系統忙／路徑拒絕」與
     * 「檔案損壞」）應看 {@link LeaseRejectedException#reason()}，
     * 不得比對訊息措辭——措辭可隨文案調整，原因碼才是穩定契約
     * （比照 Batch I2 的 BusinessException.ReasonCode 慣例）。
     */
    public enum LeaseRejectionReason {
        /** 同時租賃總數已達上限（系統忙），釋放連線後可再試。 */
        CAPACITY_EXCEEDED,
        /** 路徑不符輔助租賃白名單／邊界（系統庫、租戶庫根目錄、不存在檔案等）。 */
        PATH_REJECTED,
        /** 呼叫端不符該 kind 的允許服務（防誤用檢查）。 */
        CALLER_REJECTED,
        /** 請求本身不合法（kind 為 null／LEDGER 經輔助入口等）。 */
        INVALID_REQUEST
    }

    /**
     * 租賃拒絕例外（I4）：仍為 {@link SQLException} 子類，既有呼叫端
     * 的 fail-closed catch 語意與訊息文字不變；額外攜帶結構化
     * {@link LeaseRejectionReason} 供需要區分原因的呼叫端判別。
     */
    public static class LeaseRejectedException extends SQLException {
        private final LeaseRejectionReason reason;

        public LeaseRejectedException(LeaseRejectionReason reason, String message) {
            super(message);
            this.reason = reason;
        }

        /** 結構化拒絕原因碼。 */
        public LeaseRejectionReason reason() {
            return reason;
        }
    }

    /**
     * 測試專用租賃上限覆寫（H2）。僅測試模式
     * （{@link SessionContext#isTestMode()}）生效，正式環境一律忽略；
     * 測試用畢必須還原為 {@code null}。比照
     * {@code VoucherService.todayOverrideForTest} 慣例。
     */
    public static volatile Integer maxLeasesOverrideForTest = null;

    /**
     * 測試專用租賃逾時覆寫（毫秒，H2）。僅測試模式生效，正式環境忽略；
     * 負值表示所有非豁免租賃於下一次開啟前掃描即視為逾時（供測試確定性
     * 觸發回收，免 sleep）。測試用畢必須還原為 {@code null}。
     */
    public static volatile Long leaseTimeoutOverrideForTest = null;

    private static int effectiveMaxLeases() {
        Integer override = maxLeasesOverrideForTest;
        if (override != null && SessionContext.isTestMode()) {
            return override;
        }
        return MAX_ACTIVE_LEASES;
    }

    private static long effectiveLeaseTimeoutMillis() {
        Long override = leaseTimeoutOverrideForTest;
        if (override != null && SessionContext.isTestMode()) {
            return override;
        }
        return LEASE_TIMEOUT_MILLIS;
    }

    /**
     * 租用登記：底層實體連線 -&gt; 租用資訊（正規化 dbPath、租戶 id、種類、
     * 開啟時間、逾時豁免旗標；預設庫／getForDb／輔助租賃的租戶 id 為
     * null）。每次 get()／getForTenant()／getForDb()／openAuxiliaryLease()
     * 皆新建一條實體連線並登記；Proxy close() 時移除登記並關閉底層連線；
     * closeCurrent()／closeTenant()／closeAllTenants() 強制關閉範圍內
     * 帳套租賃（不誤關輔助租賃）。
     *
     * <p>登記的上限檢查／逾時回收／新增／移除一律在 {@link #LEASE_LOCK}
     * 內原子進行；實體連線的建立與關閉、回收審計寫入在鎖外進行，避免
     * 持鎖做 IO。專用鎖（而非 DbManager class monitor）亦避免與
     * TenantSecurityService 的 synchronized 方法形成鎖序反轉：授權路徑
     * 為 DbManager monitor -&gt; TenantSecurityService monitor，輔助租賃
     * 為 TenantSecurityService monitor -&gt; LEASE_LOCK，兩者不交叉。</p>
     */
    private static final Map<Connection, LeaseInfo> activeLeases = new ConcurrentHashMap<>();

    private static final Object LEASE_LOCK = new Object();

    private static final StackWalker STACK_WALKER =
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    private record LeaseInfo(String dbPath, String tenantId, LeaseKind kind,
                             long openedAtMillis, boolean timeoutExempt) {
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
     * 開啟一條帳套租用連線：開啟前先回收逾時租賃並檢查上限，新建底層
     * 連線（pragmas＋遷移）、登記租用、回傳 Proxy。Proxy 的 close()
     * 真正關閉底層連線並移除登記（可重複呼叫）；isClosed() 反映底層
     * 連線狀態；其餘方法直接委派到底層連線。
     *
     * <p>上限檢查在登記當下於 {@link #LEASE_LOCK} 內重驗（建立連線在
     * 鎖外，競態下超限者關閉剛建立的連線並拒絕），確保同時租賃總數
     * 永不超過上限。</p>
     */
    private static Connection openLease(String dbPath, String tenantId) throws SQLException {
        reclaimExpiredLeases();
        synchronized (LEASE_LOCK) {
            assertLeaseCapacityLocked();
        }
        Connection raw = createRawConnection(dbPath);
        try {
            synchronized (LEASE_LOCK) {
                assertLeaseCapacityLocked();
                activeLeases.put(raw, new LeaseInfo(normalizeDbPath(dbPath), tenantId,
                        LeaseKind.LEDGER, System.currentTimeMillis(), false));
            }
        } catch (SQLException | RuntimeException e) {
            closeUnderlyingQuietly(raw);
            throw e;
        }
        return leaseProxy(raw);
    }

    /**
     * 開啟一條輔助租用連線（H2）：供系統型直連納入租賃記帳——租戶授權庫
     * （TenantSecurityService）、使用者帳號庫（AuthService）、備份檔／
     * 演練暫存庫（BackupService）。與帳套租賃共用同一登記、同一上限
     * （{@link #MAX_ACTIVE_LEASES}）與逾時回收（BACKUP 豁免），回傳
     * Proxy 語意與帳套租賃相同（close() 真正釋放）。
     *
     * <p><b>邊界（防濫用繞過租戶授權）</b>：輔助連線<b>不</b>執行帳套
     * schema 遷移（授權庫／帳號庫／備份檔內容與版本不得被改動），
     * <b>不</b>經租戶授權閘門（授權檢查本身即開啟授權庫，經閘門會
     * 遞迴），因此入口嚴格限制用途，違者以 SQLException 拒絕（使既有
     * 呼叫端的 fail-closed catch 語意不變）：</p>
     * <ul>
     *   <li>kind 必須為 TENANT_AUTH／USER_AUTH／BACKUP；帳套庫一律經
     *       {@link #get()}／{@link #getForTenant(String)}／
     *       {@link #getForDb(String)}。</li>
     *   <li>TENANT_AUTH 僅可開啟 {@code data/system/tenant_auth.db}、
     *       USER_AUTH 僅可開啟 {@code data/system_users.db}（相對路徑或
     *       其絕對路徑等價形式）；以此二 kind 開啟帳套庫路徑（如
     *       {@code data/client_A.db}）一律拒絕。</li>
     *   <li>BACKUP 僅可開啟既有檔案（不建立新檔，不存在即拒絕），且
     *       不得為系統庫（{@code data/system/} 下、使用者帳號庫）或租戶
     *       庫根目錄（{@code data/tenants/}）下之路徑。還原流程讀取目標
     *       帳套的 client_id 屬既有合法用途（目標路徑可為一般帳套路徑），
     *       其租戶授權由 BackupService 另行檢查。</li>
     *   <li>呼叫端檢查（正式環境）：TENANT_AUTH 僅 TenantSecurityService、
     *       USER_AUTH 僅 AuthService、BACKUP 僅 BackupService 可直接呼叫
     *       （StackWalker 驗證，比照 SessionContext.establishSession 慣例；
     *       測試模式放行以供測試直接驗證記帳／回收）。同 JVM 內程式本非
     *       信任邊界（可逕以 DriverManager 開檔），此檢查定位為防誤用／
     *       防未來程式碼無意繞過授權，而非對抗惡意同程序程式碼。</li>
     *   <li>{@code :memory:} 與帶 URI 參數（{@code ?}）之路徑一律拒絕。</li>
     * </ul>
     *
     * <p>本入口不設定任何 pragma：各呼叫端維持其現行 pragma 語意
     * （開啟後自行設定，或如 TenantSecurityService 多數查詢不設定）。</p>
     */
    public static Connection openAuxiliaryLease(String dbPath, LeaseKind kind) throws SQLException {
        validateAuxiliaryRequest(dbPath, kind);
        reclaimExpiredLeases();
        synchronized (LEASE_LOCK) {
            assertLeaseCapacityLocked();
        }
        Connection raw = DriverManager.getConnection("jdbc:sqlite:" + dbPath.trim());
        try {
            synchronized (LEASE_LOCK) {
                assertLeaseCapacityLocked();
                activeLeases.put(raw, new LeaseInfo(normalizeDbPath(dbPath), null,
                        kind, System.currentTimeMillis(), kind == LeaseKind.BACKUP));
            }
        } catch (SQLException | RuntimeException e) {
            closeUnderlyingQuietly(raw);
            throw e;
        }
        return leaseProxy(raw);
    }

    /** 輔助租賃邊界驗證（kind／路徑白名單／呼叫端）；違者 SQLException 拒絕。 */
    private static void validateAuxiliaryRequest(String dbPath, LeaseKind kind) throws SQLException {
        if (kind == null || kind == LeaseKind.LEDGER) {
            throw new LeaseRejectedException(LeaseRejectionReason.INVALID_REQUEST,
                    "輔助租賃 kind 必須為 TENANT_AUTH/USER_AUTH/BACKUP；"
                    + "帳套庫請經 get()/getForTenant()/getForDb() 開啟");
        }
        if (dbPath == null || dbPath.isBlank()
                || ":memory:".equalsIgnoreCase(dbPath.trim()) || dbPath.contains("?")) {
            throw new LeaseRejectedException(LeaseRejectionReason.PATH_REJECTED,
                    "輔助租賃路徑不合法: " + dbPath);
        }
        String trimmed = dbPath.trim();
        // 呼叫端檢查（正式環境）：僅對應服務可直接呼叫；測試模式放行。
        if (!SessionContext.isTestMode()) {
            String expectedCaller = switch (kind) {
                case TENANT_AUTH -> "com.ledger.config.TenantSecurityService";
                case USER_AUTH -> "com.ledger.service.AuthService";
                case BACKUP -> "com.ledger.service.BackupService";
                case LEDGER -> "";
            };
            String caller = STACK_WALKER.walk(frames -> frames
                    .map(StackWalker.StackFrame::getDeclaringClass)
                    .filter(c -> c != DbManager.class)
                    .findFirst()
                    .map(Class::getName)
                    .orElse(""));
            if (!expectedCaller.equals(caller)) {
                throw new LeaseRejectedException(LeaseRejectionReason.CALLER_REJECTED,
                        "輔助租賃 kind=" + kind + " 僅供 " + expectedCaller
                        + " 直接呼叫（實際呼叫端: " + caller + "）");
            }
        }
        switch (kind) {
            case TENANT_AUTH -> {
                if (!sameDbPath(trimmed, TenantSecurityService.AUTH_DB_PATH)) {
                    throw new LeaseRejectedException(LeaseRejectionReason.PATH_REJECTED,
                            "TENANT_AUTH 輔助租賃僅可開啟租戶授權庫 "
                            + TenantSecurityService.AUTH_DB_PATH + "，拒絕: " + dbPath);
                }
            }
            case USER_AUTH -> {
                if (!sameDbPath(trimmed, USER_AUTH_DB_PATH)) {
                    throw new LeaseRejectedException(LeaseRejectionReason.PATH_REJECTED,
                            "USER_AUTH 輔助租賃僅可開啟使用者帳號庫 "
                            + USER_AUTH_DB_PATH + "，拒絕: " + dbPath);
                }
            }
            case BACKUP -> {
                Path abs = Paths.get(trimmed).toAbsolutePath().normalize();
                Path systemRoot = Paths.get("data/system").toAbsolutePath().normalize();
                Path tenantRoot = Paths.get(TenantPathResolver.TENANT_ROOT)
                        .toAbsolutePath().normalize();
                if (abs.startsWith(systemRoot) || abs.startsWith(tenantRoot)
                        || sameDbPath(trimmed, USER_AUTH_DB_PATH)
                        || sameDbPath(trimmed, TenantSecurityService.AUTH_DB_PATH)) {
                    throw new LeaseRejectedException(LeaseRejectionReason.PATH_REJECTED,
                            "BACKUP 輔助租賃不得開啟系統庫或租戶庫路徑，拒絕: " + dbPath);
                }
                if (!Files.isRegularFile(Paths.get(trimmed))) {
                    throw new LeaseRejectedException(LeaseRejectionReason.PATH_REJECTED,
                            "BACKUP 輔助租賃僅可開啟既有檔案（不建立新檔），拒絕: " + dbPath);
                }
            }
            case LEDGER -> throw new LeaseRejectedException(LeaseRejectionReason.INVALID_REQUEST,
                    "帳套庫不得經輔助租賃開啟");
        }
    }

    /** 路徑等價判定：正規化字串相同，或絕對路徑正規化後相同（涵蓋 ./ 與絕對形式）。 */
    private static boolean sameDbPath(String a, String b) {
        String na = normalizeDbPath(a);
        while (na.startsWith("./")) {
            na = na.substring(2);
        }
        if (na.equals(normalizeDbPath(b))) {
            return true;
        }
        try {
            return Paths.get(a.trim()).toAbsolutePath().normalize()
                    .equals(Paths.get(b).toAbsolutePath().normalize());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 上限檢查（呼叫端須持有 {@link #LEASE_LOCK}）：先清除已關閉的殘留
     * 登記，再以登記總數（帳套＋輔助）比對上限，達上限即拒絕新租賃。
     */
    private static void assertLeaseCapacityLocked() throws SQLException {
        activeLeases.entrySet().removeIf(e -> {
            try {
                return e.getKey().isClosed();
            } catch (SQLException ex) {
                return true;
            }
        });
        int max = effectiveMaxLeases();
        int current = activeLeases.size();
        if (current >= max) {
            throw new LeaseRejectedException(LeaseRejectionReason.CAPACITY_EXCEEDED,
                    "連線租賃已達上限：目前 " + current + " 條，上限 " + max
                    + " 條，拒絕新租賃（請釋放未關閉的連線後再試）");
        }
    }

    /**
     * 逾時回收掃描（H2）：於每次新租賃（帳套或輔助）開啟前執行。非豁免
     * 租賃開啟逾 {@link #effectiveLeaseTimeoutMillis()} 未歸還者強制回收
     * （移除登記、關閉底層連線，未提交交易一併回滾）；BACKUP 豁免。
     * 已關閉的殘留登記順帶清除。回收後盡力寫入目前帳套審計
     * （LEASE_TIMEOUT_RECLAIMED），審計失敗僅 log 警告，絕不阻斷回收
     * 或新租賃。審計連線為短命直連、不納入租賃記帳（納入會遞迴觸發
     * 回收掃描且受上限影響）；目前帳套檔不存在／為 :memory: 時跳過
     * 審計（不建立檔案）。
     */
    private static void reclaimExpiredLeases() {
        long timeout = effectiveLeaseTimeoutMillis();
        long now = System.currentTimeMillis();
        List<Map.Entry<Connection, LeaseInfo>> expired = new ArrayList<>();
        synchronized (LEASE_LOCK) {
            java.util.Iterator<Map.Entry<Connection, LeaseInfo>> it =
                    activeLeases.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Connection, LeaseInfo> e = it.next();
                boolean closed;
                try {
                    closed = e.getKey().isClosed();
                } catch (SQLException ex) {
                    closed = true;
                }
                if (closed) {
                    it.remove();
                    continue;
                }
                LeaseInfo info = e.getValue();
                if (!info.timeoutExempt() && now - info.openedAtMillis() > timeout) {
                    expired.add(Map.entry(e.getKey(), info));
                    it.remove();
                }
            }
        }
        for (Map.Entry<Connection, LeaseInfo> e : expired) {
            LeaseInfo info = e.getValue();
            long heldMillis = now - info.openedAtMillis();
            closeUnderlyingQuietly(e.getKey());
            LOG.warning("連線租賃逾時回收: kind=" + info.kind() + " dbPath=" + info.dbPath()
                    + " tenantId=" + info.tenantId() + " heldMillis=" + heldMillis
                    + " timeoutMillis=" + timeout);
            auditLeaseReclaimBestEffort(info, heldMillis, timeout);
        }
    }

    /** 回收審計（盡力而為）：寫入目前帳套 audit_log；任何失敗僅 log，不拋出。 */
    private static void auditLeaseReclaimBestEffort(LeaseInfo info, long heldMillis, long timeout) {
        try {
            String path = currentDbPath;
            if (path == null || ":memory:".equalsIgnoreCase(path.trim())) {
                return;
            }
            Path file = Paths.get(path);
            if (!Files.isRegularFile(file) || Files.size(file) == 0) {
                return;
            }
            String operator = SessionContext.getUser();
            if (operator == null || operator.isBlank()) {
                operator = "SYSTEM";
            }
            try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + path);
                 Statement st = conn.createStatement()) {
                st.execute("PRAGMA busy_timeout = 1000;");
                new AuditDao().log(conn, "LEASE_TIMEOUT_RECLAIMED", "database", null, operator,
                        null, "kind=" + info.kind() + "; dbPath=" + info.dbPath()
                                + "; tenantId=" + info.tenantId()
                                + "; heldMillis=" + heldMillis
                                + "; timeoutMillis=" + timeout);
            }
        } catch (Exception e) {
            LOG.log(Level.WARNING,
                    "租賃逾時回收審計寫入失敗（回收本身不受影響）: " + e.getMessage(), e);
        }
    }

    /** 租用 Proxy：close() 真正釋放（可重複呼叫），其餘方法委派底層連線。 */
    private static Connection leaseProxy(Connection raw) {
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
        synchronized (LEASE_LOCK) {
            activeLeases.remove(raw);
        }
        closeUnderlyingQuietly(raw);
    }

    /** 關閉所有符合條件的租用連線（由 closeCurrent／closeTenant／closeAllTenants 使用）。 */
    private static void closeLeases(java.util.function.Predicate<LeaseInfo> filter) {
        List<Connection> toClose = new ArrayList<>();
        synchronized (LEASE_LOCK) {
            java.util.Iterator<Map.Entry<Connection, LeaseInfo>> it =
                    activeLeases.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Connection, LeaseInfo> e = it.next();
                if (filter.test(e.getValue())) {
                    toClose.add(e.getKey());
                    it.remove();
                }
            }
        }
        for (Connection raw : toClose) {
            closeUnderlyingQuietly(raw);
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
     * 診斷 API（r13 逐次租用語意；H2 擴大記帳範圍）：回傳目前開啟中的
     * 租用連線總數（帳套租賃＋輔助租賃合計，與上限
     * {@link #MAX_ACTIVE_LEASES} 的計算範圍一致）。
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

    /** 指定種類目前開啟中的租用連線數（H2 診斷／測試用）。 */
    public static int getActiveLeaseCountByKind(LeaseKind kind) {
        if (kind == null) {
            return 0;
        }
        int count = 0;
        for (Map.Entry<Connection, LeaseInfo> e : activeLeases.entrySet()) {
            if (e.getValue().kind() != kind) {
                continue;
            }
            try {
                if (!e.getKey().isClosed()) {
                    count++;
                }
            } catch (SQLException ignored) {
            }
        }
        return count;
    }

    /** 指定租戶目前開啟中的帳套租用連線數（正規路徑與 legacy 路徑皆納入；輔助租賃不計）。 */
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
            if (info.kind() == LeaseKind.LEDGER && paths.contains(info.dbPath())) {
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
        // 僅關閉該租戶的帳套租賃；輔助租賃（tenantId 為 null）不在範圍。
        closeLeases(info -> info.kind() == LeaseKind.LEDGER && paths.contains(info.dbPath()));
    }

    public static synchronized void closeAllTenants() {
        // 僅關閉租戶帳套租賃＋目前帳套租賃；輔助租賃不在範圍（H2）。
        closeLeases(info -> info.kind() == LeaseKind.LEDGER && info.tenantId() != null);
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
     * 租戶（例如 {@code data/client_b.db} 尚不存在），仍須授權——不得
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
     *
     * <p><b>不納入租賃記帳（H2 決定）</b>：此探測為唯讀（mode=ro）、
     * 短命（單一查詢即關閉），且位於租戶授權判定路徑上頻繁呼叫；若
     * 納入記帳，上限已滿時探測失敗回傳 null 會改變授權判定面（內部
     * 身分缺失改由檔名判定，可能誤拒或弱化改名複製的辨識）。故維持
     * 未登記直連，僅以唯讀＋不建檔＋短命控制其風險；回收審計的短命
     * 直連同理（見 reclaimExpiredLeases 說明）。</p>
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

    /**
     * 關閉目前預設庫的所有未釋放帳套租用連線（切換帳套與測試 setUp 的
     * 安全網）。輔助租賃即使路徑與目前帳套相同（如備份流程讀取目標
     * 帳套 client_id 的 BACKUP 連線）亦不誤關（H2）。
     */
    public static synchronized void closeCurrent() {
        String current = normalizeDbPath(currentDbPath);
        closeLeases(info -> info.kind() == LeaseKind.LEDGER && info.dbPath().equals(current));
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
            // 全新資料庫，執行全套建表腳本（schema.sql 已為完整 v17，含全部
            // v9／v10／v11／v12／v13／v14／v15／v16／v17 新表／新欄位／種子資料與 7a 節收納的服務層建表）
            initFullSchema(conn);
            // AG 批：全新帳套預設啟用必要附件規則與備份排程（寫入明確
            // system_meta 值）；既有帳套走下方升級／現行版本路徑、完全
            // 不寫入，維持未設定時的舊預設回傳，須由 CHECKER 自行啟用。
            seedNewDatabaseDefaults(conn);
            // v7 結構（更正歷程表；destruction_log／voucher_attachments 由各服務
            // ensureTable 建立時即含 v7 欄位與 UNIQUE 索引）。schema.sql 既已
            // 內含 v7／v9／v10／v11／v12／v13／v14／v15／v16／v17 物件，此十遷移皆為冪等補齊，確保新鮮庫與升級庫一致。
            migrateToV7(conn);
            migrateToV9(conn);
            migrateToV10(conn);
            migrateToV11(conn);
            migrateToV12(conn);
            migrateToV13(conn);
            migrateToV14(conn);
            migrateToV15(conn);
            migrateToV16(conn);
            migrateToV17(conn);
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
            // v12／v13／v17 含表重建（custody_records 被 custody_access_log
            // 外鍵參照；v17 destruction_batches 被項目／證明表參照）：
            // 依 SQLite 官方重建程序，foreign_keys 須於交易外關閉、提交前
            // foreign_key_check、提交後還原原設定。呼叫端已在交易內時無法
            // 切換（PRAGMA 在交易內為 no-op），改由各遷移以
            // legacy_alter_table＋defer_foreign_keys 完成重建。
            boolean originForeignKeys = foreignKeysEnabled(conn);
            boolean toggleForeignKeys = originAutoCommit && version < 17;
            if (toggleForeignKeys) {
                setForeignKeys(conn, false);
            }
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
                if (version < 12) {
                    migrateToV12(conn);
                }
                if (version < 13) {
                    migrateToV13(conn);
                }
                if (version < 14) {
                    migrateToV14(conn);
                }
                if (version < 15) {
                    migrateToV15(conn);
                }
                if (version < 16) {
                    migrateToV16(conn);
                }
                if (version < 17) {
                    migrateToV17(conn);
                }
                // L5 守衛：已先升 v15（僅區段 1、2）而未跑區段 3 的帳套
                // 升版時不重跑 migrateToV15，於升級交易內冪等補齊區段 3，
                // 使守衛保證不因升版而失效（已是區段 3 結構時僅唯讀檢查）。
                ensureSignatureDestructionSchema(conn);
                if (toggleForeignKeys) {
                    assertForeignKeyCheck(conn);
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
                if (toggleForeignKeys) {
                    setForeignKeys(conn, originForeignKeys);
                }
            }
        }

        if (version == CURRENT_SCHEMA_VERSION) {
            // L5：已先升 v15（僅區段 1、2）而未跑區段 3 的帳套不會重跑
            // v15 遷移，開庫時以冪等守衛補齊區段 3 結構（簽名銷毀標記
            // 欄位、trigger 調整、批次類型、SIGNATURE 項目 CHECK 與索引）。
            ensureSignatureDestructionSchema(conn);
            // AQ 守衛：版本號已是 v17 但 destruction 表 CHECK 未擴充
            // LEDGER／VOUCHER 的部分升級帳套，開庫時冪等補齊表重建
            // （已是 v17 結構時僅唯讀檢查、不改寫資料）。
            migrateToV17(conn);
        }
    }

    /** 讀取目前連線的 PRAGMA foreign_keys 設定（1＝開啟）。 */
    private static boolean foreignKeysEnabled(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA foreign_keys")) {
            return rs.next() && rs.getInt(1) != 0;
        }
    }

    /** 設定 PRAGMA foreign_keys（交易內呼叫為 no-op，呼叫端須於交易外切換）。 */
    private static void setForeignKeys(Connection conn, boolean enabled) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA foreign_keys = " + (enabled ? "ON" : "OFF"));
        }
    }

    /** PRAGMA foreign_key_check：有任一違規即拋錯（呼叫端交易隨之回滾）。 */
    private static void assertForeignKeyCheck(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA foreign_key_check")) {
            if (rs.next()) {
                throw new SQLException("foreign_key_check 違規：table=" + rs.getString(1)
                        + " rowid=" + rs.getString(2) + " parent=" + rs.getString(3));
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

    /**
     * AG 批：全新帳套（{@link #migrateSchema} 的 {@code !tablesExist} 路徑）
     * 初始化時寫入明確的 {@code system_meta} 預設值，使新帳套開箱即啟用：
     * <ul>
     *   <li>必要附件規則：{@code WARN} 模式、適用收款傳票與付款傳票、
     *       金額門檻 0 分（無附件過帳須 CHECKER 填例外理由，見
     *       {@code VoucherService.getAttachmentRule}）；</li>
     *   <li>備份排程：啟用、間隔 24 小時、保留 14 份（模式未寫入，
     *       沿用讀取端預設 {@code INTERVAL}；排程仍僅程式開啟且 CHECKER
     *       登入時執行，不開 session 後門，見
     *       {@code BackupService.getScheduleSettings}）。</li>
     * </ul>
     * 既有帳套不經本方法、完全不寫入：未設定者維持舊預設回傳（附件
     * 規則種類為空未啟用、排程停用），須由 CHECKER 自行啟用，不自動
     * 改變既有帳套行為。以 {@code INSERT OR IGNORE} 寫入為冪等，且不
     * 覆寫 schema.sql 或其他初始化步驟可能已種入的同鍵值。不升 schema
     * 版本（僅 system_meta 資料列）。
     *
     * <p>AJ 批：公司名稱過帳強制（{@code company_name} 空白拒絕過帳）
     * 後，<b>僅測試模式</b>（{@link SessionContext#isTestMode()}，即
     * {@code ledger.test} 或 {@code LEDGER_ENV=TEST}）的新帳套種入
     * {@code company_name='測試公司（TEST）'}，使既有測試不因未設定
     * 公司名稱而全數無法過帳；<b>正式新帳套不種入</b>，維持空白待填
     * （帳套選擇畫面輸入公司名稱初始化，或 CHECKER 於系統設定補填），
     * 未填前過帳一律拒絕。此測試種子為揭露的測試相容措施，非正式
     * 預設值。</p>
     */
    private static void seedNewDatabaseDefaults(Connection conn) throws SQLException {
        java.util.List<String[]> defaultList = new java.util.ArrayList<>(java.util.List.of(
                new String[]{"attachment_rule_mode", "WARN"},
                new String[]{"attachment_rule_types", "收款傳票,付款傳票"},
                new String[]{"attachment_rule_threshold_minor", "0"},
                new String[]{"backup_schedule_enabled", "true"},
                new String[]{"backup_schedule_interval_hours", "24"},
                new String[]{"backup_retention_count", "14"}));
        if (SessionContext.isTestMode()) {
            // AJ 批測試相容種子（揭露見上方 javadoc）：正式環境不種入。
            defaultList.add(new String[]{"company_name", "測試公司（TEST）"});
        }
        String[][] defaults = defaultList.toArray(new String[0][]);
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT OR IGNORE INTO system_meta (meta_key, meta_value) VALUES (?, ?)")) {
            for (String[] kv : defaults) {
                ps.setString(1, kv[0]);
                ps.setString(2, kv[1]);
                ps.executeUpdate();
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

    /** v12 兩張重建表的結構狀態（逐表守衛，見 {@link #migrateToV12}）。 */
    private enum V12TableState {
        /** 表不存在：以 v12 定義直接建表。 */
        MISSING,
        /** v11 結構（無作廢欄位）：執行遷移檔該表重建段。 */
        LEGACY,
        /** 部分新欄位或新欄位齊全但舊 UNIQUE 仍在：Java 動態重建並保留既有作廢欄位值。 */
        PARTIAL,
        /** 已是 v12 結構：跳過重建，僅補建索引／更新觸發器定義。 */
        CURRENT
    }

    /**
     * 遷移至 v12（保管索引／用量歷史作廢更正，H1＋H3，
     * MIGRATION-v12-custody-usage-correction.sql 的 Java 對等執行器，冪等）。
     *
     * <p>內容：custody_records 與 depreciation_usage_history 各新增
     * status（ACTIVE／VOID）／void_reason／voided_by／voided_at／
     * supersedes_id，欄位／表級 UNIQUE 改為 partial unique index（僅
     * ACTIVE 列唯一，作廢後可沿用編號／同月份重登）；用量不可變觸發器
     * 調整為允許 voucher_id 補連結或作廢標記，其餘 UPDATE／DELETE
     * 一律拒絕。既有列一律 status='ACTIVE'，id 與資料原值保留；
     * custody_access_log 以表名參照 custody_records 且 id 不變，
     * 調閱紀錄完整保留。</p>
     *
     * <p>執行方式：讀取 classpath 資源
     * {@code /sql/MIGRATION-v12-custody-usage-correction.sql} 逐句執行，
     * 但表重建無法以純 SQL 判斷「已是新結構」而跳過（重跑會把 VOID 列
     * 重置），故比照 {@link #isRedundantAddColumn} 守衛慣例擴充為逐表
     * 狀態守衛（{@link V12TableState}，以 PRAGMA table_info 欄位與
     * sqlite_master 表定義是否仍含 UNIQUE 判定）：LEGACY 表執行遷移檔
     * 重建段；CURRENT 表跳過重建、僅執行索引／觸發器補建句（觸發器以
     * DROP＋CREATE 更新為新定義，舊庫的 CREATE TRIGGER IF NOT EXISTS
     * 不會更新既有定義）；MISSING／PARTIAL 表由 Java 以與遷移檔／
     * schema.sql 相同定義補建／動態重建（PARTIAL 保留既有作廢欄位值）。
     * 重複執行不報錯、不改寫資料。</p>
     *
     * <p>外鍵處理：單獨呼叫（自行管理交易）時於交易外關閉
     * foreign_keys、提交前 foreign_key_check、提交後還原；由
     * {@link #migrateSchema} 升級交易內呼叫時，migrateSchema 已於交易外
     * 關閉 foreign_keys（呼叫端自有交易時則以 legacy_alter_table＋
     * defer_foreign_keys 延後檢查至呼叫端提交）。</p>
     */
    public static void migrateToV12(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        boolean originForeignKeys = foreignKeysEnabled(conn);
        boolean originLegacyAlterTable = legacyAlterTableEnabled(conn);
        if (manageTransaction) {
            setForeignKeys(conn, false);
            conn.setAutoCommit(false);
        }
        try {
            V12TableState custodyState = v12TableState(conn, "custody_records");
            V12TableState usageState = v12TableState(conn, "depreciation_usage_history");
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA legacy_alter_table = ON");
                st.execute("PRAGMA defer_foreign_keys = ON");
            }
            if (custodyState == V12TableState.MISSING) {
                createCustodyTablesV12(conn);
            } else if (custodyState == V12TableState.PARTIAL) {
                rebuildCustodyPartialV12(conn);
            }
            if (usageState == V12TableState.MISSING) {
                createUsageTableV12(conn);
            } else if (usageState == V12TableState.PARTIAL) {
                rebuildUsagePartialV12(conn);
            }
            List<String> statements =
                    loadMigrationStatements("/sql/MIGRATION-v12-custody-usage-correction.sql");
            try (Statement st = conn.createStatement()) {
                for (String sql : statements) {
                    if (!shouldExecuteV12Statement(sql, custodyState, usageState)) {
                        continue;
                    }
                    st.execute(sql);
                }
            }
            // 調閱紀錄表若缺失（極舊庫）補建，定義與 schema.sql §7b 相同。
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS custody_access_log ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                        + "custody_id INTEGER NOT NULL REFERENCES custody_records(id), "
                        + "accessed_by TEXT NOT NULL, "
                        + "accessed_at TEXT NOT NULL, "
                        + "purpose TEXT)");
            }
            if (manageTransaction) {
                assertForeignKeyCheck(conn);
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v12 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA legacy_alter_table = "
                        + (originLegacyAlterTable ? "ON" : "OFF"));
            } catch (SQLException ignored) {
                // 連線已損壞時還原失敗不掩蓋原例外；legacy_alter_table 為連線狀態。
            }
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
                setForeignKeys(conn, originForeignKeys);
            }
        }
    }

    /** 讀取目前連線的 PRAGMA legacy_alter_table 設定（1＝開啟）。 */
    private static boolean legacyAlterTableEnabled(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA legacy_alter_table")) {
            return rs.next() && rs.getInt(1) != 0;
        }
    }

    /** 判定一張 v12 重建表的結構狀態（欄位齊全且表定義無 UNIQUE 才算 CURRENT）。 */
    private static V12TableState v12TableState(Connection conn, String table) throws SQLException {
        if (!tableExists(conn, table)) {
            return V12TableState.MISSING;
        }
        String[] newColumns = {"status", "void_reason", "voided_by", "voided_at", "supersedes_id"};
        int present = 0;
        for (String column : newColumns) {
            if (columnExists(conn, table, column)) {
                present++;
            }
        }
        if (present == 0) {
            return V12TableState.LEGACY;
        }
        String tableSql = null;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT sql FROM sqlite_master WHERE type='table' AND name=?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    tableSql = rs.getString(1);
                }
            }
        }
        boolean hasTableUnique = tableSql != null
                && tableSql.toUpperCase().contains("UNIQUE");
        if (present == newColumns.length && !hasTableUnique) {
            return V12TableState.CURRENT;
        }
        return V12TableState.PARTIAL;
    }

    /**
     * v12 遷移檔逐句守衛：PRAGMA 句一律執行；保管／用量段依逐表狀態決定
     * （LEGACY 全段執行、CURRENT 僅索引／觸發器補建句、MISSING／PARTIAL
     * 跳過改由 Java 處理）。段落歸屬以句中表名／物件名判定，遷移檔每句
     * 皆含所屬表名或 dep_usage／custody 物件名。
     */
    private static boolean shouldExecuteV12Statement(String sql,
                                                     V12TableState custodyState,
                                                     V12TableState usageState) {
        String lower = sql.toLowerCase();
        boolean custodyStatement = lower.contains("custody");
        boolean usageStatement = lower.contains("dep_usage")
                || lower.contains("depreciation_usage");
        if (!custodyStatement && !usageStatement) {
            return true;
        }
        String upper = sql.trim().toUpperCase();
        boolean ensureStatement = upper.startsWith("CREATE UNIQUE INDEX")
                || upper.startsWith("CREATE INDEX")
                || upper.startsWith("DROP TRIGGER")
                || upper.startsWith("CREATE TRIGGER");
        V12TableState state = custodyStatement ? custodyState : usageState;
        return switch (state) {
            case LEGACY -> true;
            case CURRENT -> ensureStatement;
            case MISSING, PARTIAL -> false;
        };
    }

    /** 以 v12 定義建立 custody_records＋partial unique index＋調閱紀錄表（表缺失時）。 */
    private static void createCustodyTablesV12(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS custody_records ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "voucher_id INTEGER REFERENCES vouchers(id), "
                    + "attachment_id INTEGER REFERENCES voucher_attachments(id), "
                    + "custodian TEXT NOT NULL, "
                    + "storage_location TEXT NOT NULL, "
                    + "custody_date TEXT NOT NULL, "
                    + "custody_no TEXT NOT NULL, "
                    + "notes TEXT, "
                    + "created_at TEXT NOT NULL, "
                    + "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'VOID')), "
                    + "void_reason TEXT, "
                    + "voided_by TEXT, "
                    + "voided_at TEXT, "
                    + "supersedes_id INTEGER REFERENCES custody_records(id))");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_custody_no_active "
                    + "ON custody_records(custody_no) WHERE status = 'ACTIVE'");
            st.execute("CREATE TABLE IF NOT EXISTS custody_access_log ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "custody_id INTEGER NOT NULL REFERENCES custody_records(id), "
                    + "accessed_by TEXT NOT NULL, "
                    + "accessed_at TEXT NOT NULL, "
                    + "purpose TEXT)");
        }
    }

    /** PARTIAL 狀態 custody_records 動態重建：保留既有作廢欄位值，缺欄補預設。 */
    private static void rebuildCustodyPartialV12(Connection conn) throws SQLException {
        String statusExpr = columnExists(conn, "custody_records", "status")
                ? "COALESCE(status, 'ACTIVE')" : "'ACTIVE'";
        String voidReasonExpr = columnExists(conn, "custody_records", "void_reason")
                ? "void_reason" : "NULL";
        String voidedByExpr = columnExists(conn, "custody_records", "voided_by")
                ? "voided_by" : "NULL";
        String voidedAtExpr = columnExists(conn, "custody_records", "voided_at")
                ? "voided_at" : "NULL";
        String supersedesExpr = columnExists(conn, "custody_records", "supersedes_id")
                ? "supersedes_id" : "NULL";
        try (Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS custody_records_new_v12");
            st.execute("CREATE TABLE custody_records_new_v12 ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "voucher_id INTEGER REFERENCES vouchers(id), "
                    + "attachment_id INTEGER REFERENCES voucher_attachments(id), "
                    + "custodian TEXT NOT NULL, "
                    + "storage_location TEXT NOT NULL, "
                    + "custody_date TEXT NOT NULL, "
                    + "custody_no TEXT NOT NULL, "
                    + "notes TEXT, "
                    + "created_at TEXT NOT NULL, "
                    + "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'VOID')), "
                    + "void_reason TEXT, "
                    + "voided_by TEXT, "
                    + "voided_at TEXT, "
                    + "supersedes_id INTEGER REFERENCES custody_records(id))");
            st.execute("INSERT INTO custody_records_new_v12 "
                    + "(id, voucher_id, attachment_id, custodian, storage_location, custody_date, "
                    + "custody_no, notes, created_at, status, void_reason, voided_by, voided_at, "
                    + "supersedes_id) SELECT id, voucher_id, attachment_id, custodian, "
                    + "storage_location, custody_date, custody_no, notes, created_at, "
                    + statusExpr + ", " + voidReasonExpr + ", " + voidedByExpr + ", "
                    + voidedAtExpr + ", " + supersedesExpr + " FROM custody_records");
            st.execute("DROP TABLE custody_records");
            st.execute("ALTER TABLE custody_records_new_v12 RENAME TO custody_records");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_custody_no_active "
                    + "ON custody_records(custody_no) WHERE status = 'ACTIVE'");
        }
    }

    /** 以 v12 定義建立 depreciation_usage_history＋索引＋不可變觸發器（表缺失時）。 */
    private static void createUsageTableV12(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS depreciation_usage_history ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "asset_code TEXT NOT NULL, "
                    + "period_year_month TEXT NOT NULL, "
                    + "usage_amount TEXT NOT NULL, "
                    + "estimated_total TEXT, "
                    + "voucher_id INTEGER REFERENCES vouchers(id), "
                    + "operator TEXT NOT NULL, "
                    + "created_at TEXT NOT NULL, "
                    + "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'VOID')), "
                    + "void_reason TEXT, "
                    + "voided_by TEXT, "
                    + "voided_at TEXT, "
                    + "supersedes_id INTEGER REFERENCES depreciation_usage_history(id))");
            st.execute("CREATE INDEX IF NOT EXISTS idx_dep_usage_asset_period "
                    + "ON depreciation_usage_history(asset_code, period_year_month)");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_dep_usage_asset_period_active "
                    + "ON depreciation_usage_history(asset_code, period_year_month) "
                    + "WHERE status = 'ACTIVE'");
        }
        createUsageTriggersV12(conn);
    }

    /** PARTIAL 狀態 depreciation_usage_history 動態重建：保留既有作廢欄位值，缺欄補預設。 */
    private static void rebuildUsagePartialV12(Connection conn) throws SQLException {
        String statusExpr = columnExists(conn, "depreciation_usage_history", "status")
                ? "COALESCE(status, 'ACTIVE')" : "'ACTIVE'";
        String voidReasonExpr = columnExists(conn, "depreciation_usage_history", "void_reason")
                ? "void_reason" : "NULL";
        String voidedByExpr = columnExists(conn, "depreciation_usage_history", "voided_by")
                ? "voided_by" : "NULL";
        String voidedAtExpr = columnExists(conn, "depreciation_usage_history", "voided_at")
                ? "voided_at" : "NULL";
        String supersedesExpr = columnExists(conn, "depreciation_usage_history", "supersedes_id")
                ? "supersedes_id" : "NULL";
        try (Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS depreciation_usage_history_new_v12");
            st.execute("CREATE TABLE depreciation_usage_history_new_v12 ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "asset_code TEXT NOT NULL, "
                    + "period_year_month TEXT NOT NULL, "
                    + "usage_amount TEXT NOT NULL, "
                    + "estimated_total TEXT, "
                    + "voucher_id INTEGER REFERENCES vouchers(id), "
                    + "operator TEXT NOT NULL, "
                    + "created_at TEXT NOT NULL, "
                    + "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'VOID')), "
                    + "void_reason TEXT, "
                    + "voided_by TEXT, "
                    + "voided_at TEXT, "
                    + "supersedes_id INTEGER REFERENCES depreciation_usage_history(id))");
            st.execute("INSERT INTO depreciation_usage_history_new_v12 "
                    + "(id, asset_code, period_year_month, usage_amount, estimated_total, "
                    + "voucher_id, operator, created_at, status, void_reason, voided_by, "
                    + "voided_at, supersedes_id) SELECT id, asset_code, period_year_month, "
                    + "usage_amount, estimated_total, voucher_id, operator, created_at, "
                    + statusExpr + ", " + voidReasonExpr + ", " + voidedByExpr + ", "
                    + voidedAtExpr + ", " + supersedesExpr
                    + " FROM depreciation_usage_history");
            st.execute("DROP TABLE depreciation_usage_history");
            st.execute("ALTER TABLE depreciation_usage_history_new_v12 "
                    + "RENAME TO depreciation_usage_history");
            st.execute("CREATE INDEX IF NOT EXISTS idx_dep_usage_asset_period "
                    + "ON depreciation_usage_history(asset_code, period_year_month)");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_dep_usage_asset_period_active "
                    + "ON depreciation_usage_history(asset_code, period_year_month) "
                    + "WHERE status = 'ACTIVE'");
        }
        createUsageTriggersV12(conn);
    }

    /**
     * 以 v12 新定義重建用量不可變觸發器（DROP＋CREATE；與遷移檔／schema.sql
     * §7c 相同定義：允許 voucher_id 補連結或作廢標記，其餘 UPDATE／DELETE 拒絕）。
     */
    private static void createUsageTriggersV12(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("DROP TRIGGER IF EXISTS trg_dep_usage_immutable_update");
            st.execute("CREATE TRIGGER trg_dep_usage_immutable_update "
                    + "BEFORE UPDATE ON depreciation_usage_history "
                    + "WHEN NOT ("
                    + "(OLD.voucher_id IS NULL AND NEW.voucher_id IS NOT NULL "
                    + "AND NEW.asset_code = OLD.asset_code "
                    + "AND NEW.period_year_month = OLD.period_year_month "
                    + "AND NEW.usage_amount = OLD.usage_amount "
                    + "AND NEW.estimated_total IS OLD.estimated_total "
                    + "AND NEW.operator = OLD.operator "
                    + "AND NEW.created_at = OLD.created_at "
                    + "AND NEW.status = OLD.status "
                    + "AND NEW.void_reason IS OLD.void_reason "
                    + "AND NEW.voided_by IS OLD.voided_by "
                    + "AND NEW.voided_at IS OLD.voided_at "
                    + "AND NEW.supersedes_id IS OLD.supersedes_id) "
                    + "OR "
                    + "(OLD.status = 'ACTIVE' AND NEW.status = 'VOID' "
                    + "AND OLD.void_reason IS NULL AND NEW.void_reason IS NOT NULL "
                    + "AND OLD.voided_by IS NULL AND NEW.voided_by IS NOT NULL "
                    + "AND OLD.voided_at IS NULL AND NEW.voided_at IS NOT NULL "
                    + "AND NEW.asset_code = OLD.asset_code "
                    + "AND NEW.period_year_month = OLD.period_year_month "
                    + "AND NEW.usage_amount = OLD.usage_amount "
                    + "AND NEW.estimated_total IS OLD.estimated_total "
                    + "AND NEW.voucher_id IS OLD.voucher_id "
                    + "AND NEW.operator = OLD.operator "
                    + "AND NEW.created_at = OLD.created_at "
                    + "AND NEW.supersedes_id IS OLD.supersedes_id)) "
                    + "BEGIN SELECT RAISE(ABORT, '折舊用量歷史為唯讀，禁止修改'); END");
            st.execute("DROP TRIGGER IF EXISTS trg_dep_usage_immutable_delete");
            st.execute("CREATE TRIGGER trg_dep_usage_immutable_delete "
                    + "BEFORE DELETE ON depreciation_usage_history "
                    + "BEGIN SELECT RAISE(ABORT, '折舊用量歷史為唯讀，禁止刪除'); END");
        }
    }

    /**
     * 遷移至 v13（保存屆滿實際銷毀，J 批，
     * MIGRATION-v13-destruction-execution.sql 的 Java 對等執行器，冪等）。
     *
     * <p>內容：voucher_attachments 新增 destroyed_at／destroyed_by／
     * destruction_batch_id（紀錄列不物理刪除，銷毀後 status 標記
     * DESTROYED）；custody_records 重建使 status CHECK 擴充 DESTROYED
     * 並新增相同銷毀標記欄位（既有列與 VOID 歷史原值保留，調閱紀錄
     * 不遺失）；新建 destruction_batches／destruction_batch_items
     * （雙人核准狀態機與申請清單快照）、destruction_certificates
     * （不可變銷毀證明，trigger 禁止 UPDATE／DELETE），並將既有
     * destruction_log 收納進 schema 單一事實來源。傳票／分錄列不動。</p>
     *
     * <p>冪等守衛：附件欄位以 columnExists 判斷補欄；custody_records
     * 以表定義是否含 DESTROYED 且銷毀欄位齊全判斷是否已是 v13 結構，
     * 已是新結構時不重建、不改寫資料（重跑不重置 DESTROYED 標記）；
     * 表缺失時以 v13 定義建表；部分欄位時動態重建並保留既有值。
     * 新表／索引／觸發器以 IF NOT EXISTS 補建。</p>
     *
     * <p>外鍵處理比照 {@link #migrateToV12}：單獨呼叫時於交易外關閉
     * foreign_keys、提交前 foreign_key_check、提交後還原；由
     * {@link #migrateSchema} 升級交易內呼叫時已於交易外關閉（呼叫端
     * 自有交易時以 legacy_alter_table＋defer_foreign_keys 延後檢查）。</p>
     */
    public static void migrateToV13(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        boolean originForeignKeys = foreignKeysEnabled(conn);
        boolean originLegacyAlterTable = legacyAlterTableEnabled(conn);
        if (manageTransaction) {
            setForeignKeys(conn, false);
            conn.setAutoCommit(false);
        }
        try {
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA legacy_alter_table = ON");
                st.execute("PRAGMA defer_foreign_keys = ON");
            }
            ensureAttachmentTableV13(conn);
            ensureCustodyTableV13(conn);
            createDestructionTablesV13(conn);
            if (manageTransaction) {
                assertForeignKeyCheck(conn);
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v13 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA legacy_alter_table = "
                        + (originLegacyAlterTable ? "ON" : "OFF"));
            } catch (SQLException ignored) {
                // 連線已損壞時還原失敗不掩蓋原例外；legacy_alter_table 為連線狀態。
            }
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
                setForeignKeys(conn, originForeignKeys);
            }
        }
    }

    /**
     * 遷移至 v14（簽名圖檔 K 批，MIGRATION-v14-signature-images.sql
     * 的 Java 對等執行器，冪等）。
     *
     * <p>內容：新建 user_signatures（每位使用者簽名圖檔版本，更換保留
     * 舊版、版本號遞增，列不可 UPDATE／DELETE）與 vouchers 制單／審核
     * 簽名快照欄位（簽名版本識別＋圖檔 SHA-256；制單於建立草稿時、
     * 審核於過帳時由 VoucherService 在同一交易內快照）。舊傳票快照
     * 維持 NULL（未設定），不臆測簽名；第三簽維持文字歷程。只含加法，
     * 不移除、不弱化任何既有觸發器（已過帳快照受 trg_voucher_no_update
     * 全面保護）。簽名圖檔為內部簽核圖檔，不是政府 CA 電子簽章。</p>
     *
     * <p>執行方式與 {@link #migrateToV11} 相同：讀取 classpath 資源
     * {@code /sql/MIGRATION-v14-signature-images.sql} 逐句執行，ALTER
     * 句先以 PRAGMA table_info 檢查、欄位已存在時跳過，新表／索引／
     * 觸發器以 IF NOT EXISTS 補建。由 {@link #migrateSchema} 在 v14
     * 升級交易內呼叫；亦可單獨呼叫（自行管理交易）。</p>
     */
    public static void migrateToV14(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            List<String> statements = loadMigrationStatements("/sql/MIGRATION-v14-signature-images.sql");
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
            throw new SQLException("遷移至 v14 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /**
     * 遷移至 v15（L 批，MIGRATION-v15-batch-l.sql 的 Java 對等執行器，冪等）。
     *
     * <p>本批 L1+L2 內容（區段 1）：新建 report_note_fields 附註結構化
     * 欄位值子表（非「說明」欄位值；金額 value_minor 分、其餘 value_text；
     * 列不可 UPDATE／DELETE）。「說明」欄位即既有 report_notes.content，
     * 舊自由文字資料零改寫對應，不回填子表列；附註新類型
     * OTHER_COMPREHENSIVE_INCOME 為 note_type 文字值，不需 schema 變更。
     * 只含加法，不移除、不弱化任何既有觸發器。</p>
     *
     * <p>區段 2（L4）：各類所得扣繳率版本種子（tax_rate_versions 新
     * tax_type 值 {@code WH_<所得類別>_RES／_NONRES} 共 16 筆，既有表
     * 結構足夠、不改表；值沿用改版前程式寫死值，生效日為種子基準日、
     * 非法規施行日主張）。查無適用版本時程式退回同值 fallback，故已先
     * 升 v15（僅區段 1）而未跑區段 2 的帳套試算結果不變。</p>
     *
     * <p>區段 3（L5）：簽名圖檔銷毀政策——user_signatures 新增銷毀
     * 標記欄位（destroyed_at／destroyed_by／destruction_batch_id），
     * 不可變 trigger 調整為僅允許一次性銷毀標記（其餘欄位逐字不變、
     * DELETE 仍禁止，只增不減）；destruction_batches 新增 batch_type
     * （RETENTION／SIGNATURE）；destruction_batch_items 重建擴充
     * item_type CHECK 納入 SIGNATURE 並新增簽名快照欄位（既有列逐欄
     * 保留）。已先升 v15 而未跑區段 3 的帳套不會重跑本遷移，由
     * {@link #ensureSignatureDestructionSchema} 守衛於開庫與服務入口
     * 冪等補齊（披露於 migration 檔區段 3 註解）。L3／L6 無 schema
     * 變更。</p>
     *
     * <p>執行方式與 {@link #migrateToV14} 相同：讀取 classpath 資源
     * {@code /sql/MIGRATION-v15-batch-l.sql} 逐句執行，ALTER 句先以
     * PRAGMA table_info 檢查、欄位已存在時跳過，新表／索引／觸發器以
     * IF NOT EXISTS 補建。由 {@link #migrateSchema} 在 v15 升級交易內
     * 呼叫；亦可單獨呼叫（自行管理交易）。</p>
     */
    public static void migrateToV15(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            List<String> statements = loadMigrationStatements("/sql/MIGRATION-v15-batch-l.sql");
            try (Statement st = conn.createStatement()) {
                for (String sql : statements) {
                    if (isRedundantAddColumn(conn, sql)) {
                        continue;
                    }
                    st.execute(sql);
                }
            }
            // 區段 3 守衛：SQL 檔已含等價語句，此處再冪等確認（例如
            // destruction 表由 ensure 路徑以舊定義先建時補齊 CHECK）。
            ensureSignatureDestructionSchema(conn);
            if (manageTransaction) {
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v15 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /**
     * 遷移至 v16（R 批，MIGRATION-v16-contract-accounts.sql 的 Java
     * 對等執行器，冪等）。
     *
     * <p>內容（商業會計處理準則 2026-07-03 修正，經濟部經商字第
     * 11568001020號令，修正第 15、25、26、33～35、45 條，2028-01-01
     * 施行，得自願自 2026 會計年度提前適用；全國法規資料庫
     * pcode=J0080010）：新增科目 1125 合約資產（ASSET／DEBIT／末級／
     * CURRENT，第 15 條流動資產；比照 1122 不掛 parent）與 2135 合約
     * 負債（LIABILITY／CREDIT／末級／CURRENT，第 25 條流動負債），
     * 科目表 68 → 70 筆；2130 預收款項名稱不改，口徑依第 25 條縮小為
     * 非合約負債部分（文件註記）。法規版本登記商業會計處理準則 v2
     * （effective_date 2028-01-01、applicable_year 2026 自願提前適用
     * 年度、policy_version v2，transition_note 為 P4 結構化前綴
     * AMENDMENT＋官方來源＋自由文字說明）；既有 v1 列不改寫。只含
     * 加法（INSERT OR IGNORE），不移除、不弱化任何既有觸發器；帳套已
     * 自行建立同代號科目或登記同名 v2 者不覆寫。法規版本標籤不驅動
     * 程式邏輯：currentVersion 取生效日最晚者，v2 登記後即為現行標籤
     * （2028 施行前亦同）。</p>
     *
     * <p>執行方式與 {@link #migrateToV15} 相同：讀取 classpath 資源
     * {@code /sql/MIGRATION-v16-contract-accounts.sql} 逐句執行。由
     * {@link #migrateSchema} 在 v16 升級交易內呼叫；亦可單獨呼叫
     * （自行管理交易）。</p>
     */
    public static void migrateToV16(Connection conn) throws SQLException {
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        if (manageTransaction) {
            conn.setAutoCommit(false);
        }
        try {
            List<String> statements = loadMigrationStatements("/sql/MIGRATION-v16-contract-accounts.sql");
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
            throw new SQLException("遷移至 v16 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    /**
     * 遷移至 v17（AQ 批帳冊本體銷毀，
     * MIGRATION-v17-ledger-destruction.sql 的 Java 對等執行器，冪等）。
     *
     * <p>內容：destruction_batches.batch_type CHECK 擴充 LEDGER、
     * destruction_batch_items.item_type CHECK 擴充 VOUCHER（兩表重建
     * 逐欄複製既有列，批次／項目／證明資料與證明不可變 trigger 保留），
     * 並補建未結 VOUCHER 項目唯一索引（item_key）。只擴充 CHECK 列舉，
     * 不刪資料、不弱化任何觸發器。</p>
     *
     * <p>冪等守衛：兩表定義已含 LEDGER／VOUCHER 時僅補建索引、唯讀
     * 檢查，不重建表、不改寫資料（故可於開庫守衛與銷毀服務入口重複
     * 呼叫）；表缺失時先以現行定義建表。外鍵處理比照
     * {@link #migrateToV13}：單獨呼叫時於交易外關閉 foreign_keys、
     * 提交前 foreign_key_check、提交後還原；由 {@link #migrateSchema}
     * 升級交易內呼叫時已於交易外關閉（呼叫端自有交易時以
     * legacy_alter_table＋defer_foreign_keys 延後檢查）。</p>
     */
    public static void migrateToV17(Connection conn) throws SQLException {
        if (!tableExists(conn, "destruction_batches")
                || !tableExists(conn, "destruction_batch_items")
                || !tableExists(conn, "destruction_certificates")) {
            createDestructionTablesV13(conn);
        }
        // 部分升級帳套（已升 v15 僅區段 1、2，尚無 batch_type／簽名
        // 快照欄位）直接升 v17 時，先以 L5 守衛補齊欄位，表重建複製
        // 語句才有欄位可複製（守衛新建欄位 CHECK 已含 LEDGER／VOUCHER）。
        if (!columnExists(conn, "destruction_batches", "batch_type")
                || !columnExists(conn, "destruction_batch_items", "signature_id")) {
            ensureSignatureDestructionSchema(conn);
        }
        String batchesSql = tableSql(conn, "destruction_batches");
        String itemsSql = tableSql(conn, "destruction_batch_items");
        boolean batchesCurrent = batchesSql != null && batchesSql.contains("LEDGER");
        boolean itemsCurrent = itemsSql != null && itemsSql.contains("VOUCHER");
        if (batchesCurrent && itemsCurrent) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_item_voucher_open "
                        + "ON destruction_batch_items(item_key) "
                        + "WHERE item_type = 'VOUCHER' "
                        + "AND status IN ('PENDING', 'FAILED')");
            }
            return;
        }
        boolean originAutoCommit = conn.getAutoCommit();
        boolean manageTransaction = originAutoCommit;
        boolean originForeignKeys = foreignKeysEnabled(conn);
        boolean originLegacyAlterTable = legacyAlterTableEnabled(conn);
        if (manageTransaction) {
            setForeignKeys(conn, false);
            conn.setAutoCommit(false);
        }
        try {
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA legacy_alter_table = ON");
                st.execute("PRAGMA defer_foreign_keys = ON");
            }
            List<String> statements =
                    loadMigrationStatements("/sql/MIGRATION-v17-ledger-destruction.sql");
            try (Statement st = conn.createStatement()) {
                for (String sql : statements) {
                    st.execute(sql);
                }
            }
            if (manageTransaction) {
                assertForeignKeyCheck(conn);
                conn.commit();
            }
        } catch (Exception e) {
            if (manageTransaction) {
                conn.rollback();
            }
            throw new SQLException("遷移至 v17 失敗，已安全回滾: " + e.getMessage(), e);
        } finally {
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA legacy_alter_table = "
                        + (originLegacyAlterTable ? "ON" : "OFF"));
            } catch (SQLException ignored) {
                // 連線已損壞時還原失敗不掩蓋原例外；legacy_alter_table 為連線狀態。
            }
            if (manageTransaction) {
                conn.setAutoCommit(originAutoCommit);
                setForeignKeys(conn, originForeignKeys);
            }
        }
    }

    /** 讀取表定義 SQL（sqlite_master）；表不存在時回傳 null。 */
    private static String tableSql(Connection conn, String table) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = ?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /**
     * L5 簽名銷毀 schema 守衛（MIGRATION-v15 區段 3 的 Java 等價冪等
     * 補齊）：已先升 v15（僅區段 1、2）而未跑區段 3 的帳套不會重跑
     * 遷移，故於開庫（{@link #migrateSchema} 版本已為目前版本時）、
     * {@link #migrateToV15} 尾端與銷毀／簽名服務入口呼叫本守衛，
     * 使升級路徑冪等可用。
     *
     * <p>內容：user_signatures 銷毀標記欄位（destroyed_at／
     * destroyed_by／destruction_batch_id）與不可變 trigger 調整
     * （僅允許一次性銷毀標記、其餘欄位逐字不變，DELETE 仍禁止）；
     * destruction_batches.batch_type（RETENTION／SIGNATURE）；
     * destruction_batch_items 簽名快照欄位與 item_type CHECK 擴充
     * SIGNATURE（表重建逐欄保留既有列）；未結項目唯一索引補建。
     * 已是區段 3 結構時僅做唯讀檢查、不改寫任何資料。</p>
     */
    public static void ensureSignatureDestructionSchema(Connection conn) throws SQLException {
        if (!tableExists(conn, "user_signatures") && tableExists(conn, "vouchers")) {
            migrateToV14(conn);
        }
        if (tableExists(conn, "user_signatures")) {
            try (Statement st = conn.createStatement()) {
                if (!columnExists(conn, "user_signatures", "destroyed_at")) {
                    st.execute("ALTER TABLE user_signatures ADD COLUMN destroyed_at TEXT");
                }
                if (!columnExists(conn, "user_signatures", "destroyed_by")) {
                    st.execute("ALTER TABLE user_signatures ADD COLUMN destroyed_by TEXT");
                }
                if (!columnExists(conn, "user_signatures", "destruction_batch_id")) {
                    st.execute("ALTER TABLE user_signatures "
                            + "ADD COLUMN destruction_batch_id TEXT");
                }
                String triggerSql = null;
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT sql FROM sqlite_master WHERE type = 'trigger' "
                                + "AND name = 'trg_user_signatures_no_update'");
                     ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        triggerSql = rs.getString(1);
                    }
                }
                if (triggerSql == null || !triggerSql.contains("destroyed_at")) {
                    st.execute("DROP TRIGGER IF EXISTS trg_user_signatures_no_update");
                    st.execute(SIGNATURE_NO_UPDATE_TRIGGER_SQL);
                }
                st.execute("CREATE TRIGGER IF NOT EXISTS trg_user_signatures_no_delete "
                        + "BEFORE DELETE ON user_signatures "
                        + "BEGIN SELECT RAISE(ABORT, "
                        + "'簽名圖檔版本紀錄不可刪除，舊版本須保留備查'); END");
            }
        }
        if (!tableExists(conn, "destruction_batches")
                || !tableExists(conn, "destruction_batch_items")
                || !tableExists(conn, "destruction_certificates")) {
            createDestructionTablesV13(conn);
        }
        try (Statement st = conn.createStatement()) {
            if (!columnExists(conn, "destruction_batches", "batch_type")) {
                st.execute("ALTER TABLE destruction_batches ADD COLUMN batch_type "
                        + "TEXT NOT NULL DEFAULT 'RETENTION' "
                        + "CHECK (batch_type IN ('RETENTION', 'SIGNATURE', 'LEDGER'))");
            }
            if (!columnExists(conn, "destruction_batch_items", "signature_id")) {
                st.execute("ALTER TABLE destruction_batch_items ADD COLUMN signature_id "
                        + "INTEGER REFERENCES user_signatures(id)");
            }
            if (!columnExists(conn, "destruction_batch_items", "signature_username")) {
                st.execute("ALTER TABLE destruction_batch_items "
                        + "ADD COLUMN signature_username TEXT");
            }
            if (!columnExists(conn, "destruction_batch_items", "signature_version")) {
                st.execute("ALTER TABLE destruction_batch_items "
                        + "ADD COLUMN signature_version INTEGER");
            }
            String itemsSql = null;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT sql FROM sqlite_master WHERE type = 'table' "
                            + "AND name = 'destruction_batch_items'");
                 ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    itemsSql = rs.getString(1);
                }
            }
            if (itemsSql == null || !itemsSql.contains("SIGNATURE")) {
                // item_type CHECK 擴充 SIGNATURE：表重建逐欄保留既有列
                //（與 MIGRATION-v15 區段 3 等價；本表不被其他表參照）。
                st.execute("DROP TABLE IF EXISTS destruction_batch_items_new_l5");
                st.execute("CREATE TABLE destruction_batch_items_new_l5 ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                        + "batch_id TEXT NOT NULL REFERENCES destruction_batches(id), "
                        + "item_key TEXT NOT NULL, "
                        + "item_type TEXT NOT NULL CHECK (item_type IN "
                        + "('ATTACHMENT', 'CUSTODY', 'SIGNATURE', 'VOUCHER')), "
                        + "attachment_id INTEGER REFERENCES voucher_attachments(id), "
                        + "custody_id INTEGER REFERENCES custody_records(id), "
                        + "voucher_id INTEGER REFERENCES vouchers(id), "
                        + "voucher_date TEXT, custody_no TEXT, file_name TEXT, "
                        + "stored_path TEXT, sha256_hex TEXT, "
                        + "signature_id INTEGER REFERENCES user_signatures(id), "
                        + "signature_username TEXT, signature_version INTEGER, "
                        + "status TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN "
                        + "('PENDING', 'DESTROYED', 'FAILED', 'CANCELLED')), "
                        + "error_message TEXT, destroyed_at TEXT, "
                        + "UNIQUE (batch_id, item_key))");
                st.execute("INSERT INTO destruction_batch_items_new_l5 (id, batch_id, "
                        + "item_key, item_type, attachment_id, custody_id, voucher_id, "
                        + "voucher_date, custody_no, file_name, stored_path, sha256_hex, "
                        + "signature_id, signature_username, signature_version, status, "
                        + "error_message, destroyed_at) "
                        + "SELECT id, batch_id, item_key, item_type, attachment_id, "
                        + "custody_id, voucher_id, voucher_date, custody_no, file_name, "
                        + "stored_path, sha256_hex, signature_id, signature_username, "
                        + "signature_version, status, error_message, destroyed_at "
                        + "FROM destruction_batch_items");
                st.execute("DROP TABLE destruction_batch_items");
                st.execute("ALTER TABLE destruction_batch_items_new_l5 "
                        + "RENAME TO destruction_batch_items");
            }
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_item_attachment_open "
                    + "ON destruction_batch_items(attachment_id) "
                    + "WHERE item_type = 'ATTACHMENT' AND attachment_id IS NOT NULL "
                    + "AND status IN ('PENDING', 'FAILED')");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_item_custody_open "
                    + "ON destruction_batch_items(custody_id) "
                    + "WHERE item_type = 'CUSTODY' AND custody_id IS NOT NULL "
                    + "AND status IN ('PENDING', 'FAILED')");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_item_signature_open "
                    + "ON destruction_batch_items(signature_id) "
                    + "WHERE item_type = 'SIGNATURE' AND signature_id IS NOT NULL "
                    + "AND status IN ('PENDING', 'FAILED')");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_item_voucher_open "
                    + "ON destruction_batch_items(item_key) "
                    + "WHERE item_type = 'VOUCHER' "
                    + "AND status IN ('PENDING', 'FAILED')");
        }
    }

    /**
     * 簽名版本不可變 trigger（L5 調整版，與 schema.sql／MIGRATION-v15
     * 區段 3 相同定義）：僅允許一次性銷毀標記（destroyed_* 三欄由全
     * NULL 轉全非 NULL 且其餘欄位逐字不變），其餘 UPDATE 一律拒絕。
     */
    private static final String SIGNATURE_NO_UPDATE_TRIGGER_SQL =
            "CREATE TRIGGER trg_user_signatures_no_update "
            + "BEFORE UPDATE ON user_signatures "
            + "WHEN NOT ("
            + "OLD.destroyed_at IS NULL AND OLD.destroyed_by IS NULL "
            + "AND OLD.destruction_batch_id IS NULL "
            + "AND NEW.destroyed_at IS NOT NULL AND NEW.destroyed_by IS NOT NULL "
            + "AND NEW.destruction_batch_id IS NOT NULL "
            + "AND NEW.id = OLD.id AND NEW.username = OLD.username "
            + "AND NEW.version = OLD.version AND NEW.file_name = OLD.file_name "
            + "AND NEW.stored_path = OLD.stored_path "
            + "AND NEW.content_type = OLD.content_type "
            + "AND NEW.file_size = OLD.file_size AND NEW.width = OLD.width "
            + "AND NEW.height = OLD.height AND NEW.sha256_hex = OLD.sha256_hex "
            + "AND NEW.hmac_signature = OLD.hmac_signature "
            + "AND NEW.key_version = OLD.key_version "
            + "AND NEW.uploaded_at = OLD.uploaded_at) "
            + "BEGIN SELECT RAISE(ABORT, "
            + "'簽名圖檔版本紀錄不可修改（僅允許一次性銷毀標記），更換簽名請上傳新版本'); END";

    /** v13 附件表：缺失時以 v13 定義建表；存在時冪等補銷毀標記欄位。 */
    private static void ensureAttachmentTableV13(Connection conn) throws SQLException {
        if (!tableExists(conn, "voucher_attachments")) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE voucher_attachments ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                        + "voucher_id INTEGER NOT NULL REFERENCES vouchers(id) ON DELETE CASCADE, "
                        + "file_name TEXT NOT NULL, "
                        + "stored_path TEXT NOT NULL, "
                        + "content_type TEXT, "
                        + "file_size INTEGER NOT NULL DEFAULT 0, "
                        + "uploaded_by TEXT, "
                        + "uploaded_at TEXT NOT NULL DEFAULT (datetime('now','localtime')), "
                        + "remark TEXT, "
                        + "sha256_hex TEXT, "
                        + "doc_no TEXT, "
                        + "doc_date TEXT, "
                        + "digital_signature TEXT, "
                        + "key_version TEXT NOT NULL DEFAULT 'v1', "
                        + "status TEXT NOT NULL DEFAULT 'ACTIVE', "
                        + "void_reason TEXT, "
                        + "voided_by TEXT, "
                        + "voided_at TEXT, "
                        + "destroyed_at TEXT, "
                        + "destroyed_by TEXT, "
                        + "destruction_batch_id TEXT)");
                st.execute("CREATE INDEX IF NOT EXISTS idx_attach_voucher "
                        + "ON voucher_attachments(voucher_id)");
            }
            return;
        }
        try (Statement st = conn.createStatement()) {
            if (!columnExists(conn, "voucher_attachments", "destroyed_at")) {
                st.execute("ALTER TABLE voucher_attachments ADD COLUMN destroyed_at TEXT");
            }
            if (!columnExists(conn, "voucher_attachments", "destroyed_by")) {
                st.execute("ALTER TABLE voucher_attachments ADD COLUMN destroyed_by TEXT");
            }
            if (!columnExists(conn, "voucher_attachments", "destruction_batch_id")) {
                st.execute("ALTER TABLE voucher_attachments ADD COLUMN destruction_batch_id TEXT");
            }
        }
    }

    /**
     * v13 保管表：缺失時以 v13 定義建表；已是 v13 結構（表定義含
     * DESTROYED 且銷毀欄位齊全）時僅補索引；其餘（v12 或部分欄位）
     * 動態重建並保留既有列與作廢／銷毀欄位值。
     */
    private static void ensureCustodyTableV13(Connection conn) throws SQLException {
        if (!tableExists(conn, "custody_records")) {
            createCustodyTablesV13(conn);
            return;
        }
        String tableSql = null;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT sql FROM sqlite_master WHERE type='table' AND name='custody_records'");
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                tableSql = rs.getString(1);
            }
        }
        boolean current = tableSql != null
                && tableSql.toUpperCase().contains("DESTROYED")
                && columnExists(conn, "custody_records", "destroyed_at")
                && columnExists(conn, "custody_records", "destroyed_by")
                && columnExists(conn, "custody_records", "destruction_batch_id");
        if (current) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_custody_no_active "
                        + "ON custody_records(custody_no) WHERE status = 'ACTIVE'");
                st.execute("CREATE TABLE IF NOT EXISTS custody_access_log ("
                        + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                        + "custody_id INTEGER NOT NULL REFERENCES custody_records(id), "
                        + "accessed_by TEXT NOT NULL, "
                        + "accessed_at TEXT NOT NULL, "
                        + "purpose TEXT)");
            }
            return;
        }
        String statusExpr = columnExists(conn, "custody_records", "status")
                ? "COALESCE(status, 'ACTIVE')" : "'ACTIVE'";
        String voidReasonExpr = columnExists(conn, "custody_records", "void_reason")
                ? "void_reason" : "NULL";
        String voidedByExpr = columnExists(conn, "custody_records", "voided_by")
                ? "voided_by" : "NULL";
        String voidedAtExpr = columnExists(conn, "custody_records", "voided_at")
                ? "voided_at" : "NULL";
        String supersedesExpr = columnExists(conn, "custody_records", "supersedes_id")
                ? "supersedes_id" : "NULL";
        String destroyedAtExpr = columnExists(conn, "custody_records", "destroyed_at")
                ? "destroyed_at" : "NULL";
        String destroyedByExpr = columnExists(conn, "custody_records", "destroyed_by")
                ? "destroyed_by" : "NULL";
        String batchExpr = columnExists(conn, "custody_records", "destruction_batch_id")
                ? "destruction_batch_id" : "NULL";
        try (Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS custody_records_new_v13");
            st.execute("CREATE TABLE custody_records_new_v13 ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "voucher_id INTEGER REFERENCES vouchers(id), "
                    + "attachment_id INTEGER REFERENCES voucher_attachments(id), "
                    + "custodian TEXT NOT NULL, "
                    + "storage_location TEXT NOT NULL, "
                    + "custody_date TEXT NOT NULL, "
                    + "custody_no TEXT NOT NULL, "
                    + "notes TEXT, "
                    + "created_at TEXT NOT NULL, "
                    + "status TEXT NOT NULL DEFAULT 'ACTIVE' "
                    + "CHECK (status IN ('ACTIVE', 'VOID', 'DESTROYED')), "
                    + "void_reason TEXT, "
                    + "voided_by TEXT, "
                    + "voided_at TEXT, "
                    + "supersedes_id INTEGER REFERENCES custody_records(id), "
                    + "destroyed_at TEXT, "
                    + "destroyed_by TEXT, "
                    + "destruction_batch_id TEXT)");
            st.execute("INSERT INTO custody_records_new_v13 "
                    + "(id, voucher_id, attachment_id, custodian, storage_location, "
                    + "custody_date, custody_no, notes, created_at, status, void_reason, "
                    + "voided_by, voided_at, supersedes_id, destroyed_at, destroyed_by, "
                    + "destruction_batch_id) SELECT id, voucher_id, attachment_id, custodian, "
                    + "storage_location, custody_date, custody_no, notes, created_at, "
                    + statusExpr + ", " + voidReasonExpr + ", " + voidedByExpr + ", "
                    + voidedAtExpr + ", " + supersedesExpr + ", " + destroyedAtExpr + ", "
                    + destroyedByExpr + ", " + batchExpr + " FROM custody_records");
            st.execute("DROP TABLE custody_records");
            st.execute("ALTER TABLE custody_records_new_v13 RENAME TO custody_records");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_custody_no_active "
                    + "ON custody_records(custody_no) WHERE status = 'ACTIVE'");
            st.execute("CREATE TABLE IF NOT EXISTS custody_access_log ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "custody_id INTEGER NOT NULL REFERENCES custody_records(id), "
                    + "accessed_by TEXT NOT NULL, "
                    + "accessed_at TEXT NOT NULL, "
                    + "purpose TEXT)");
        }
    }

    /** 以 v13 定義建立 custody_records＋partial unique index＋調閱紀錄表（表缺失時）。 */
    private static void createCustodyTablesV13(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS custody_records ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "voucher_id INTEGER REFERENCES vouchers(id), "
                    + "attachment_id INTEGER REFERENCES voucher_attachments(id), "
                    + "custodian TEXT NOT NULL, "
                    + "storage_location TEXT NOT NULL, "
                    + "custody_date TEXT NOT NULL, "
                    + "custody_no TEXT NOT NULL, "
                    + "notes TEXT, "
                    + "created_at TEXT NOT NULL, "
                    + "status TEXT NOT NULL DEFAULT 'ACTIVE' "
                    + "CHECK (status IN ('ACTIVE', 'VOID', 'DESTROYED')), "
                    + "void_reason TEXT, "
                    + "voided_by TEXT, "
                    + "voided_at TEXT, "
                    + "supersedes_id INTEGER REFERENCES custody_records(id), "
                    + "destroyed_at TEXT, "
                    + "destroyed_by TEXT, "
                    + "destruction_batch_id TEXT)");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_custody_no_active "
                    + "ON custody_records(custody_no) WHERE status = 'ACTIVE'");
            st.execute("CREATE TABLE IF NOT EXISTS custody_access_log ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "custody_id INTEGER NOT NULL REFERENCES custody_records(id), "
                    + "accessed_by TEXT NOT NULL, "
                    + "accessed_at TEXT NOT NULL, "
                    + "purpose TEXT)");
        }
    }

    /** 索引已存在但定義缺指定片段時移除（供冪等修復早期草案索引）。 */
    private static void dropIndexIfDefinitionLacks(Connection conn, String indexName,
                                                   String requiredFragment) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT sql FROM sqlite_master WHERE type = 'index' AND name = ?")) {
            ps.setString(1, indexName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String sql = rs.getString(1);
                    if (sql == null || !sql.contains(requiredFragment)) {
                        try (Statement st = conn.createStatement()) {
                            st.execute("DROP INDEX IF EXISTS " + indexName);
                        }
                    }
                }
            }
        }
    }

    /** v13 銷毀批次／項目／證明表與 destruction_log 收納（冪等補建）。 */
    private static void createDestructionTablesV13(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS destruction_log ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "data_type TEXT NOT NULL, "
                    + "target_ref TEXT NOT NULL, "
                    + "reason TEXT NOT NULL, "
                    + "approved_by TEXT NOT NULL, "
                    + "created_at TEXT NOT NULL DEFAULT (datetime('now','localtime')), "
                    + "fiscal_year INTEGER, "
                    + "retention_years INTEGER, "
                    + "batch_id TEXT NOT NULL DEFAULT 'LEGACY-BATCH', "
                    + "record_date TEXT, "
                    + "closing_completion_date TEXT, "
                    + "status TEXT NOT NULL DEFAULT 'APPROVED_PENDING_EXECUTION')");
            // 既有 destruction_log（服務層延遲建表）冪等補欄，比照
            // RetentionPolicyService.ensureDestructionColumns。
            if (!columnExists(conn, "destruction_log", "fiscal_year")) {
                st.execute("ALTER TABLE destruction_log ADD COLUMN fiscal_year INTEGER");
            }
            if (!columnExists(conn, "destruction_log", "retention_years")) {
                st.execute("ALTER TABLE destruction_log ADD COLUMN retention_years INTEGER");
            }
            if (!columnExists(conn, "destruction_log", "batch_id")) {
                st.execute("ALTER TABLE destruction_log ADD COLUMN batch_id "
                        + "TEXT NOT NULL DEFAULT 'LEGACY-BATCH'");
            }
            if (!columnExists(conn, "destruction_log", "record_date")) {
                st.execute("ALTER TABLE destruction_log ADD COLUMN record_date TEXT");
            }
            if (!columnExists(conn, "destruction_log", "closing_completion_date")) {
                st.execute("ALTER TABLE destruction_log ADD COLUMN closing_completion_date TEXT");
            }
            if (!columnExists(conn, "destruction_log", "status")) {
                st.execute("ALTER TABLE destruction_log ADD COLUMN status "
                        + "TEXT NOT NULL DEFAULT 'APPROVED_PENDING_EXECUTION'");
            }
            try {
                st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_unique_target "
                        + "ON destruction_log (data_type, target_ref)");
            } catch (SQLException ignored) {
                // 既有重複資料：索引無法建立，程式層 pre-check 仍可防護
            }
            st.execute("CREATE TABLE IF NOT EXISTS destruction_batches ("
                    + "id TEXT PRIMARY KEY, "
                    + "batch_type TEXT NOT NULL DEFAULT 'RETENTION' "
                    + "CHECK (batch_type IN ('RETENTION', 'SIGNATURE', 'LEDGER')), "
                    + "fiscal_year INTEGER NOT NULL, "
                    + "reason TEXT NOT NULL, "
                    + "requested_by TEXT NOT NULL, "
                    + "requested_at TEXT NOT NULL, "
                    + "status TEXT NOT NULL CHECK (status IN "
                    + "('REQUESTED', 'APPROVED', 'EXECUTED', 'PARTIALLY_EXECUTED', 'CANCELLED')), "
                    + "approved_by TEXT, "
                    + "approved_at TEXT, "
                    + "executed_by TEXT, "
                    + "executed_at TEXT, "
                    + "backup_path TEXT, "
                    + "backup_sha256 TEXT)");
            st.execute("CREATE TABLE IF NOT EXISTS destruction_batch_items ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "batch_id TEXT NOT NULL REFERENCES destruction_batches(id), "
                    + "item_key TEXT NOT NULL, "
                    + "item_type TEXT NOT NULL CHECK (item_type IN "
                    + "('ATTACHMENT', 'CUSTODY', 'SIGNATURE', 'VOUCHER')), "
                    + "attachment_id INTEGER REFERENCES voucher_attachments(id), "
                    + "custody_id INTEGER REFERENCES custody_records(id), "
                    + "voucher_id INTEGER REFERENCES vouchers(id), "
                    + "voucher_date TEXT, "
                    + "custody_no TEXT, "
                    + "file_name TEXT, "
                    + "stored_path TEXT, "
                    + "sha256_hex TEXT, "
                    + "signature_id INTEGER REFERENCES user_signatures(id), "
                    + "signature_username TEXT, "
                    + "signature_version INTEGER, "
                    + "status TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN "
                    + "('PENDING', 'DESTROYED', 'FAILED', 'CANCELLED')), "
                    + "error_message TEXT, "
                    + "destroyed_at TEXT, "
                    + "UNIQUE (batch_id, item_key))");
            // 未結項目唯一索引須限定 item_type：保管項目亦帶 attachment_id
            // 對應關係，不得與附件項目互斥。早期 v13 草案索引缺 item_type
            // 條件者先移除再重建（冪等修復）。
            dropIndexIfDefinitionLacks(conn, "idx_destruction_item_attachment_open", "item_type");
            dropIndexIfDefinitionLacks(conn, "idx_destruction_item_custody_open", "item_type");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_item_attachment_open "
                    + "ON destruction_batch_items(attachment_id) "
                    + "WHERE item_type = 'ATTACHMENT' AND attachment_id IS NOT NULL "
                    + "AND status IN ('PENDING', 'FAILED')");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_item_custody_open "
                    + "ON destruction_batch_items(custody_id) "
                    + "WHERE item_type = 'CUSTODY' AND custody_id IS NOT NULL "
                    + "AND status IN ('PENDING', 'FAILED')");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_item_signature_open "
                    + "ON destruction_batch_items(signature_id) "
                    + "WHERE item_type = 'SIGNATURE' AND signature_id IS NOT NULL "
                    + "AND status IN ('PENDING', 'FAILED')");
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_destruction_item_voucher_open "
                    + "ON destruction_batch_items(item_key) "
                    + "WHERE item_type = 'VOUCHER' "
                    + "AND status IN ('PENDING', 'FAILED')");
            st.execute("CREATE TABLE IF NOT EXISTS destruction_certificates ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "batch_id TEXT NOT NULL REFERENCES destruction_batches(id), "
                    + "fiscal_year INTEGER NOT NULL, "
                    + "requested_by TEXT NOT NULL, "
                    + "approved_by TEXT NOT NULL, "
                    + "executed_by TEXT NOT NULL, "
                    + "executed_at TEXT NOT NULL, "
                    + "backup_path TEXT, "
                    + "backup_sha256 TEXT, "
                    + "result_status TEXT NOT NULL CHECK (result_status IN "
                    + "('EXECUTED', 'PARTIALLY_EXECUTED')), "
                    + "destroyed_count INTEGER NOT NULL, "
                    + "failed_count INTEGER NOT NULL, "
                    + "details TEXT NOT NULL, "
                    + "prev_hash TEXT NOT NULL DEFAULT 'GENESIS', "
                    + "hash TEXT NOT NULL DEFAULT '')");
            st.execute("CREATE TRIGGER IF NOT EXISTS trg_destruction_cert_immutable_update "
                    + "BEFORE UPDATE ON destruction_certificates "
                    + "BEGIN SELECT RAISE(ABORT, '銷毀證明為唯讀，禁止修改'); END");
            st.execute("CREATE TRIGGER IF NOT EXISTS trg_destruction_cert_immutable_delete "
                    + "BEFORE DELETE ON destruction_certificates "
                    + "BEGIN SELECT RAISE(ABORT, '銷毀證明為唯讀，禁止刪除'); END");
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
