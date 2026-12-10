package com.ledger.config;

import com.ledger.exception.BusinessException;
import com.ledger.model.OperatorRole;

/**
 * 執行階段工作階段：登入使用者與目前帳套。
 * 正式環境（LEDGER_ENV=PRODUCTION 或未明確 DEMO）強制 requireUser，
 * 測試環境僅在明確設定 LEDGER_ENV=TEST 或 LEDGER_ALLOW_ANON=1 時允許免登入。
 */
public final class SessionContext {

    private static String currentUser;
    private static String currentUserDisplay;
    private static String currentClientPath;
    private static volatile boolean enabled = true;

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

    public static void setUser(String canonicalName, String displayName) {
        currentUser = canonicalName;
        currentUserDisplay = displayName;
        enabled = true;
    }

    public static String getUser() {
        return currentUser;
    }

    public static String getUserDisplay() {
        return currentUserDisplay != null ? currentUserDisplay : currentUser;
    }

    public static void setClientPath(String path) {
        currentClientPath = path;
    }

    public static String getClientPath() {
        return currentClientPath;
    }

    public static void clear() {
        currentUser = null;
        currentUserDisplay = null;
        currentClientPath = null;
        enabled = true;
    }

    public static boolean isLoggedIn() {
        return enabled && currentUser != null && !currentUser.isBlank();
    }

    /** 停用帳號時呼叫，使現有 Session 立即失效 */
    public static void invalidate() {
        enabled = false;
        currentUser = null;
        currentUserDisplay = null;
    }

    public static String requireUser() {
        if (isLoggedIn()) {
            return currentUser;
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
            String session = currentUser;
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
        // 未登入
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
