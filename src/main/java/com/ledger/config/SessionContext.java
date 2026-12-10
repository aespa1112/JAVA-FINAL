package com.ledger.config;

import com.ledger.exception.BusinessException;
import com.ledger.model.OperatorRole;
import com.ledger.service.AuthService;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 執行階段工作階段：登入使用者與目前帳套。
 * 正式環境（LEDGER_ENV=PRODUCTION 或未明確 DEMO）強制 requireUser，
 * 測試環境僅在明確設定 LEDGER_ENV=TEST 或 LEDGER_ALLOW_ANON=1 時允許免登入。
 *
 * <p>Port 自 r13（r10–r13 鏈）：身分欄位改為 ThreadLocal，併發執行緒互不干擾；
 * 另以全域 Session 登記表＋撤銷世代（revocation epoch）支援跨執行緒即時撤銷
 * （停用帳號時 {@link AuthService#setEnabled} 呼叫 {@link #invalidateUserSessions}）。
 * 與 r13 不同之處（為相容 main 既有測試與呼叫端而保留）：
 * <ul>
 *   <li>{@link #setUser(String, String)} 仍為 public：main 既有測試（T25、R4 偽冒防護）
 *       直接呼叫它建立測試 Session；正式登入路徑則由 {@link AuthService#login}
 *       經 {@link #establishSession(AuthService.SessionToken)} 建立（LoginController
 *       不再直接呼叫 setUser）。</li>
 *   <li>保留 main 原有的 {@link #requireOperatorRole} 白名單 overload（r13 版無此方法）。</li>
 *   <li>{@link #isProduction()}／{@link #isTestMode()} 維持 main 語意（不採 r13 的
 *       {@code ledger.forceProduction} 屬性）。</li>
 * </ul>
 * 呼叫端必須在請求／背景任務結束時呼叫 {@link #clear()} 或 {@link #logout()} 清除。
 */
public final class SessionContext {

    public static final class SessionInfo {
        private final String sessionId;
        private final String username;
        private final String displayName;
        private final long epoch;
        private final Instant createdAt;
        private final AtomicBoolean active = new AtomicBoolean(true);

        SessionInfo(String sessionId, String username, String displayName, long epoch) {
            this.sessionId = sessionId;
            this.username = username;
            this.displayName = displayName != null ? displayName : username;
            this.epoch = epoch;
            this.createdAt = Instant.now();
        }

        public String getSessionId() { return sessionId; }
        public String getUsername() { return username; }
        public String getDisplayName() { return displayName; }
        public long getEpoch() { return epoch; }
        public Instant getCreatedAt() { return createdAt; }
        public boolean isActive() { return active.get(); }
    }

    private static final ThreadLocal<String> currentUser = new ThreadLocal<>();
    private static final ThreadLocal<String> currentUserDisplay = new ThreadLocal<>();
    private static final ThreadLocal<String> currentClientPath = new ThreadLocal<>();
    private static final ThreadLocal<String> currentTenantId = new ThreadLocal<>();
    private static final ThreadLocal<String> currentSessionId = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> enabled = ThreadLocal.withInitial(() -> Boolean.TRUE);

    private static final Object SESSION_STATE_LOCK = new Object();
    private static final Map<String, SessionInfo> activeSessions = new ConcurrentHashMap<>();
    private static final Set<String> revokedUsers = ConcurrentHashMap.newKeySet();
    private static final Map<String, Long> userRevocationEpoch = new ConcurrentHashMap<>();

    private static final StackWalker STACK_WALKER =
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    /** 測試專用：明確啟用才允許無 Session 操作 */
    private static volatile boolean testIdentityProviderEnabled = false;
    private static volatile String testIdentityUser;

    private SessionContext() {
    }

    public static boolean isProduction() {
        if (Boolean.getBoolean("ledger.test")) return false;
        String env = System.getenv().getOrDefault("LEDGER_ENV", "PRODUCTION");
        // DEMO / TEST 必須明確設定；預設視為 PRODUCTION
        return !"DEMO".equalsIgnoreCase(env) && !"TEST".equalsIgnoreCase(env);
    }

    public static boolean isTestMode() {
        if (Boolean.getBoolean("ledger.test")) return true;
        if (testIdentityProviderEnabled) return true;
        String env = System.getenv().getOrDefault("LEDGER_ENV", "PRODUCTION");
        return "TEST".equalsIgnoreCase(env)
                || "DEMO".equalsIgnoreCase(env)
                || "1".equals(System.getenv("LEDGER_ALLOW_ANON"));
    }

    /**
     * 僅測試程式可呼叫。正式環境（未開 ledger.test / LEDGER_ENV=TEST）呼叫會拋例外。
     */
    public static void enableTestIdentityProvider(String testUser) {
        if (isProduction()) {
            throw new BusinessException("正式環境禁止啟用測試身分提供者");
        }
        testIdentityProviderEnabled = true;
        testIdentityUser = testUser != null ? OperatorRole.normalize(testUser) : "Amy";
    }

    public static void disableTestIdentityProvider() {
        testIdentityProviderEnabled = false;
        testIdentityUser = null;
    }

    private static String normalizeUsernameKey(String name) {
        if (name == null) return "";
        String s = name.trim();
        int idx = s.indexOf(" (");
        if (idx > 0) s = s.substring(0, idx).trim();
        idx = s.indexOf("(");
        if (idx > 0) s = s.substring(0, idx).trim();
        return s.toLowerCase();
    }

    public static Object getSessionStateLock() {
        return SESSION_STATE_LOCK;
    }

    public static long getUserRevocationEpoch(String username) {
        synchronized (SESSION_STATE_LOCK) {
            return userRevocationEpoch.getOrDefault(normalizeUsernameKey(username), 0L);
        }
    }

    /**
     * 依憑證驗證通過的 AuthService token 建立已驗證 Session。
     * 僅 AuthService 可呼叫（以 StackWalker 驗證呼叫端）。
     */
    public static void establishSession(AuthService.SessionToken token) {
        Class<?> caller = STACK_WALKER.getCallerClass();
        if (caller != AuthService.class) {
            throw new SecurityException("Only AuthService may establish authenticated sessions (caller=" + caller.getName() + ")");
        }
        if (token == null || token.username() == null || token.username().isBlank()) {
            throw new BusinessException("無效的驗證憑證，無法建立 Session");
        }
        if (!token.enabled()) {
            throw new BusinessException("已停用帳號不可建立 Session: " + token.username());
        }
        String normLower = normalizeUsernameKey(token.username());
        synchronized (SESSION_STATE_LOCK) {
            if (revokedUsers.contains(normLower)) {
                throw new BusinessException("此帳號已停用或憑證已撤銷，禁止建立 Session: " + token.username());
            }
            long currentEpoch = userRevocationEpoch.getOrDefault(normLower, 0L);
            if (token.epoch() != currentEpoch) {
                throw new BusinessException("登入期間帳號狀態已撤銷或變更，拒絕建立過時 Session: " + token.username());
            }
            registerSession(token.username(), token.displayName(), currentEpoch);
        }
    }

    /**
     * 建立 Session（測試／相容入口；正式登入請走 {@link AuthService#login}）。
     * 已撤銷帳號不得建立 Session。
     */
    public static void setUser(String canonicalName, String displayName) {
        synchronized (SESSION_STATE_LOCK) {
            if (canonicalName != null && !canonicalName.isBlank()
                    && revokedUsers.contains(normalizeUsernameKey(canonicalName))) {
                throw new BusinessException("此帳號已停用或憑證已撤銷，禁止建立 Session: " + canonicalName);
            }
            long currentEpoch = canonicalName == null ? 0L
                    : userRevocationEpoch.getOrDefault(normalizeUsernameKey(canonicalName), 0L);
            registerSession(canonicalName, displayName, currentEpoch);
        }
    }

    private static void registerSession(String canonicalName, String displayName, long epoch) {
        String previousSid = currentSessionId.get();
        if (previousSid != null) {
            SessionInfo prev = activeSessions.remove(previousSid);
            if (prev != null) prev.active.set(false);
        }
        if (canonicalName == null || canonicalName.isBlank()) {
            currentUser.remove();
            currentUserDisplay.remove();
            currentSessionId.remove();
            enabled.set(Boolean.TRUE);
            return;
        }
        String sid = UUID.randomUUID().toString();
        SessionInfo info = new SessionInfo(sid, canonicalName, displayName, epoch);
        activeSessions.put(sid, info);
        currentSessionId.set(sid);
        currentUser.set(canonicalName);
        currentUserDisplay.set(displayName);
        enabled.set(Boolean.TRUE);
    }

    public static String getCurrentSessionId() {
        return currentSessionId.get();
    }

    public static String getUser() {
        if (!isLoggedIn()) return null;
        return currentUser.get();
    }

    public static String getUserDisplay() {
        String d = currentUserDisplay.get();
        return d != null ? d : currentUser.get();
    }

    public static void setClientPath(String path) {
        if (path == null) {
            currentClientPath.remove();
            return;
        }
        currentClientPath.set(path);
    }

    public static String getClientPath() {
        return currentClientPath.get();
    }

    public static void setTenantId(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            currentTenantId.remove();
            return;
        }
        currentTenantId.set(TenantPathResolver.normalizeTenantId(tenantId));
    }

    public static String getTenantId() {
        return currentTenantId.get();
    }

    public static void logout() {
        clear();
    }

    public static void clear() {
        synchronized (SESSION_STATE_LOCK) {
            String sid = currentSessionId.get();
            if (sid != null) {
                SessionInfo info = activeSessions.remove(sid);
                if (info != null) {
                    info.active.set(false);
                }
            }
        }
        currentSessionId.remove();
        currentUser.remove();
        currentUserDisplay.remove();
        currentClientPath.remove();
        currentTenantId.remove();
        enabled.remove();
    }

    public static boolean isLoggedIn() {
        Boolean e = enabled.get();
        String u = currentUser.get();
        String sid = currentSessionId.get();
        if (!Boolean.TRUE.equals(e) || u == null || u.isBlank() || sid == null || sid.isBlank()) {
            return false;
        }
        String uLower = normalizeUsernameKey(u);
        synchronized (SESSION_STATE_LOCK) {
            if (revokedUsers.contains(uLower)) {
                return false;
            }
            SessionInfo info = activeSessions.get(sid);
            long currentEpoch = userRevocationEpoch.getOrDefault(uLower, 0L);
            return info != null && info.active.get()
                    && info.epoch == currentEpoch
                    && normalizeUsernameKey(info.username).equals(uLower);
        }
    }

    /** 停用帳號時呼叫，使現有 Session 立即失效（僅當前執行緒）。 */
    public static void invalidate() {
        synchronized (SESSION_STATE_LOCK) {
            String sid = currentSessionId.get();
            if (sid != null) {
                SessionInfo info = activeSessions.remove(sid);
                if (info != null) {
                    info.active.set(false);
                }
            }
        }
        enabled.set(Boolean.FALSE);
        currentSessionId.remove();
        currentUser.remove();
        currentUserDisplay.remove();
    }

    /**
     * 立即撤銷指定帳號在所有執行緒的 Session（例如管理員停用帳號時）。
     * 世代＋1，之後該帳號須經 {@link AuthService#setEnabled} 重新啟用
     * （{@link #clearUserRevocation}）才可再次登入。
     */
    public static void invalidateUserSessions(String username) {
        if (username == null || username.isBlank()) {
            invalidate();
            return;
        }
        String normLower = normalizeUsernameKey(username);
        synchronized (SESSION_STATE_LOCK) {
            userRevocationEpoch.merge(normLower, 1L, Long::sum);
            revokedUsers.add(normLower);
            activeSessions.entrySet().removeIf(entry -> {
                SessionInfo info = entry.getValue();
                if (info != null && normalizeUsernameKey(info.username).equals(normLower)) {
                    info.active.set(false);
                    return true;
                }
                return false;
            });
            String cur = currentUser.get();
            if (cur != null && normalizeUsernameKey(cur).equals(normLower)) {
                invalidate();
            }
        }
    }

    public static void clearUserRevocation(String username) {
        Class<?> caller = STACK_WALKER.getCallerClass();
        if (caller != AuthService.class) {
            throw new SecurityException("Only AuthService may clear user revocation");
        }
        synchronized (SESSION_STATE_LOCK) {
            if (username != null && !username.isBlank()) {
                revokedUsers.remove(normalizeUsernameKey(username));
            }
        }
    }

    public static boolean isUserRevoked(String username) {
        return username != null && !username.isBlank()
                && revokedUsers.contains(normalizeUsernameKey(username));
    }

    public static String requireUser() {
        if (isLoggedIn()) {
            return currentUser.get();
        }
        if (Boolean.FALSE.equals(enabled.get())) {
            throw new BusinessException("尚未登入或 Session 已失效，拒絕操作");
        }
        if (currentSessionId.get() != null) {
            // 執行緒曾持有 Session，但其伺服器端登記已被跨執行緒撤銷／失效：
            // 不得靜默退回測試身分（fail-closed；見 P0-03 跨執行緒撤銷）。
            throw new BusinessException("尚未登入或 Session 已失效，拒絕操作（帳號已停用或憑證過期）");
        }
        if (isTestMode() && testIdentityProviderEnabled && testIdentityUser != null) {
            return testIdentityUser;
        }
        throw new BusinessException("尚未登入或 Session 已失效，拒絕操作");
    }

    public static OperatorRole requireRole(OperatorRole... allowed) {
        String user = requireUser();
        OperatorRole role = OperatorRole.resolve(user);
        if (allowed != null && allowed.length > 0) {
            for (OperatorRole a : allowed) {
                if (role == a) return role;
            }
            throw new BusinessException("權限不足：目前角色 " + role + " 不允許此操作");
        }
        return role;
    }

    /**
     * 職責分離（SoD）白名單檢查：指定操作人必須屬於 allowed 之一，否則拒絕。
     * 白名單語意（fail-closed）：未列出的角色一律拒絕，包含 ADMIN 與 AUDITOR；
     * ADMIN 僅限人員帳號管理（AuthService），AUDITOR 全系統唯讀。
     * 先以 {@link #resolveOperator(String)} 解析操作人身分（正式環境以 Session 為準），
     * 再比對角色白名單。回傳解析後的標準化操作人名稱對應角色。
     */
    public static OperatorRole requireOperatorRole(String operator, OperatorRole... allowed) {
        return requireOperatorRole(operator, null, allowed);
    }

    /**
     * 同上，但拒絕時使用呼叫端指定的錯誤訊息（用於既有測試／UI 依賴特定
     * 措辭之處，例如備份還原的「僅會計師（Bob）有權操作」）。
     * denialMessage 為 null 時使用預設訊息。
     */
    public static OperatorRole requireOperatorRole(String operator, String denialMessage, OperatorRole... allowed) {
        String norm = resolveOperator(operator);
        OperatorRole role = OperatorRole.resolve(norm);
        if (allowed != null && allowed.length > 0) {
            for (OperatorRole a : allowed) {
                if (role == a) return role;
            }
            if (denialMessage != null && !denialMessage.isBlank()) {
                throw new BusinessException(denialMessage);
            }
            throw new BusinessException("權限不足：目前角色 " + role + "（" + norm + "）不允許此操作，僅允許 "
                    + java.util.Arrays.toString(allowed));
        }
        return role;
    }

    /**
     * 正式環境：一律以 Session 為準，拒絕未登入與身分偽造。
     * 測試模式（明確 TEST / 測試身分提供者）：允許傳入 operator。
     * 不可在 Session 為 null 時信任呼叫端名稱（正式環境）。
     */
    public static String resolveOperator(String requested) {
        if (isLoggedIn()) {
            String session = currentUser.get();
            if (requested != null && !requested.isBlank()) {
                String req = requested.trim();
                String sl = session.toLowerCase();
                String rl = req.toLowerCase();
                // 僅允許完全相同，或 UI 顯示名「amy (記帳員...)」形式；禁止「amy 審核」等偽冒
                boolean ok = rl.equals(sl)
                        || rl.startsWith(sl + " (")
                        || rl.startsWith(sl + "(");
                if (!ok) {
                    throw new BusinessException(
                            "身分不符：已登入為 " + session + "，不可使用 " + requested + " 操作");
                }
            }
            return session;
        }
        if (Boolean.FALSE.equals(enabled.get())) {
            throw new BusinessException("尚未登入或 Session 已失效，拒絕操作（Session 已撤銷）");
        }
        if (currentSessionId.get() != null) {
            // 曾有 Session，但其伺服器端登記已跨執行緒撤銷
            throw new BusinessException("尚未登入或 Session 已失效，拒絕操作（帳號已停用或憑證過期）");
        }
        if (requested != null && !requested.isBlank()
                && revokedUsers.contains(normalizeUsernameKey(requested))) {
            throw new BusinessException("帳號已停用或憑證已撤銷，拒絕操作: " + requested);
        }
        if (isTestMode() && testIdentityProviderEnabled) {
            if (requested != null && !requested.isBlank()) {
                return OperatorRole.normalize(requested);
            }
            return testIdentityUser != null ? testIdentityUser : "Amy";
        }
        if (isTestMode() && requested != null && !requested.isBlank()) {
            // LEDGER_ENV=TEST 且未啟用 provider 時仍允許（相容舊測試）
            return OperatorRole.normalize(requested);
        }
        throw new BusinessException("尚未登入或 Session 已失效，拒絕操作（不可信任未經驗證的操作人名稱）");
    }
}
