package com.ledger;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/**
 * 部署單元（Batch AZ）：同一 codebase 拆成五個可獨立啟動的部署單元，
 * 外加既有桌面單機版。各單元有獨立入口類別、fat jar classifier 與
 * 啟動腳本（run-*.bat／.sh），部署拓撲見 docs/deployment-units.md。
 *
 * <p>邊界為邏輯邊界：五單元共用同一 codebase 與相依函式庫，fat jar
 * 內含全部類別，無法以打包方式物理隔離；但工作站／後台的程式路徑
 * 僅經 socket client 連伺服器（不直連 DB、不持有業務規則），系統
 * 伺服器不載入帳務邏輯、不接收帳務資料（邊界寫死於 SystemServer）。</p>
 */
public enum DeploymentUnit {

    /** 系統 server（headless）：租戶授權狀態與更新推送，不存帳務資料。 */
    SYSTEM_SERVER("system-server", "系統server", "com.ledger.net.SystemServerMain"),
    /** 系統後台（JavaFX）：連系統 server 管理租戶／版本／節點。 */
    SYSTEM_ADMIN("system-admin", "系統後台", "com.ledger.net.SystemAdminApp"),
    /** 客戶伺服器（headless）：帳套 DB 與全部帳務 service 所在。 */
    CUSTOMER_SERVER("customer-server", "客戶伺服器", "com.ledger.net.CustomerServerMain"),
    /** 客戶伺服器後台（JavaFX）：經 socket 管理客戶伺服器，不直連 DB。 */
    CUSTOMER_ADMIN("customer-admin", "客戶伺服器後台", "com.ledger.net.CustomerAdminApp"),
    /** 工作站（JavaFX）：遠端記帳前端，僅經 socket 連客戶伺服器。 */
    WORKSTATION("workstation", "工作站", "com.ledger.net.RemoteWorkstationApp"),
    /** 桌面單機版（既有）：本機 GUI＋本機 DB，run.bat。 */
    DESKTOP("desktop", "桌面單機版", "com.ledger.App");

    private final String id;
    private final String displayName;
    private final String mainClassName;

    DeploymentUnit(String id, String displayName, String mainClassName) {
        this.id = id;
        this.displayName = displayName;
        this.mainClassName = mainClassName;
    }

    /** 單元識別字（Launcher 參數／fat jar classifier／腳本名共用）。 */
    public String id() {
        return id;
    }

    public String displayName() {
        return displayName;
    }

    /** 入口類別全名（fat jar Manifest Main-Class 為 launch 包 wrapper）。 */
    public String mainClassName() {
        return mainClassName;
    }

    /** 依識別字解析（大小寫不敏感、底線視同連字號）；未知回 empty。 */
    public static Optional<DeploymentUnit> fromId(String id) {
        if (id == null) return Optional.empty();
        String norm = id.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        return Arrays.stream(values()).filter(u -> u.id.equals(norm)).findFirst();
    }

    /** 全部單元識別字（用法說明用）。 */
    public static String ids() {
        return String.join("|", Arrays.stream(values()).map(DeploymentUnit::id).toList());
    }
}
