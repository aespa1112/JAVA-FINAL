package com.ledger.net;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AuditDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.Account;
import com.ledger.model.OperatorRole;
import com.ledger.service.AccountService;
import com.ledger.service.AuthService;
import com.ledger.service.BackupService;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 客戶伺服器骨架（Batch AK，設計 §2.2／§7 第一期）：TLS listener、session 管理、
 * 請求分派到既有 service 層。現行桌面模式不變；本類別為新增網路入口，
 * 尚未接通寫入類操作（逐項接通屬後續批次，進度標示於設計文件）。
 *
 * <p>安全落位：密碼僅經 TLS 傳輸、由既有 {@link AuthService} 在伺服器驗證；
 * session token 為隨機不透明值，伺服器僅存 SHA-256 雜湊、設閒置逾時；
 * 每請求以 token 解析身分並綁定 {@link SessionContext}（不信任前端操作者名稱），
 * 職責分離由既有 service 層強制。所有 service 分派序列化執行
 * （SQLite 單寫入模型，設計 §5.1）。密碼與 token 不寫入 log。</p>
 *
 * <p>本批接通操作：HELLO（版本協商）、LOGIN、LOGOUT、HEARTBEAT、WHOAMI、
 * ACCOUNT_LIST（唯讀）、WORKSTATION_LIST（ADMIN／CHECKER）、
 * FORCE_LOGOUT（ADMIN）。警告→確認→重送為通用機制（設計 §10.2），
 * handler 拋 {@link WarningRequired} 時伺服器核發警告憑證，
 * 工作站以確認旗標重送同一請求才執行。</p>
 */
public final class CustomerServer implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(CustomerServer.class.getName());

    // 操作欄位（100 起）
    public static final int F_PASSWORD = 100;
    public static final int F_ACCOUNT_CODE = 101;
    public static final int F_ACCOUNT_NAME = 102;
    public static final int F_ACCOUNT_TYPE = 103;
    public static final int F_ACCOUNT_SIDE = 104;
    public static final int F_WORKSTATION = 105; // 重複字串：username|role|connectedAt|remote
    public static final int F_TARGET_USERNAME = 106;
    public static final int F_CLIENT_VERSION = 107;

    /** 警告待確認：handler 拋出後伺服器回 MSG_WARNING＋警告憑證，不執行操作。 */
    public static final class WarningRequired extends Exception {
        private static final long serialVersionUID = 1L;
        public final int warningCode;

        public WarningRequired(int warningCode, String message) {
            super(message);
            this.warningCode = warningCode;
        }
    }

    /** 操作 handler：confirmed=true 表示警告確認後重送。回傳結果 payload。 */
    @FunctionalInterface
    public interface Handler {
        Payload handle(Session session, Payload request, boolean confirmed, int requestId) throws Exception;
    }

    /** 伺服器端 session（token 僅存雜湊）。 */
    public static final class Session {
        private final String username;
        private final String displayName;
        private final OperatorRole role;
        private final Instant connectedAt;
        private final String remote;
        private volatile Instant lastSeen;
        private volatile Connection connection;

        Session(String username, String displayName, OperatorRole role, String remote) {
            this.username = username;
            this.displayName = displayName;
            this.role = role;
            this.remote = remote;
            this.connectedAt = Instant.now();
            this.lastSeen = this.connectedAt;
        }

        public String username() { return username; }
        public String displayName() { return displayName; }
        public OperatorRole role() { return role; }
        public Instant connectedAt() { return connectedAt; }
        public String remote() { return remote; }
    }

    private record PendingWarning(String sessionHash, int msgType, String payloadHash, Instant expiry) {
    }

    private final SSLContext sslContext;
    private final String dbPath;
    private final Duration idleTimeout;
    private final AuthService authService = new AuthService();
    private final AccountService accountService = new AccountService();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>(); // tokenHash -> session
    private final Map<String, PendingWarning> pendingWarnings = new ConcurrentHashMap<>();
    private final Map<Integer, Handler> handlers = new ConcurrentHashMap<>();
    // Batch AS（健檢 P2）：追蹤活躍連線，close() 時逐一關閉 socket
    private final Set<Connection> connections = ConcurrentHashMap.newKeySet();
    private final Operations operations;
    private final Object dispatchLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private SSLServerSocket serverSocket;
    private ExecutorService executor;
    private ScheduledExecutorService backupScheduler;
    private final BackupService backupService = new BackupService();
    private Thread acceptThread;
    // Batch AZ：客戶伺服器後台資訊（綁定位址／埠／啟動時間／憑證指紋）
    private volatile InetAddress boundAddress;
    private volatile int boundPort = -1;
    private volatile Instant startedAt;
    private volatile String certFingerprint;
    // Batch AZ：系統伺服器連結（選配；未設定時後台顯示未設定，不假裝連線）
    private volatile SystemLinkConfig systemLinkConfig;
    private volatile SystemLink systemLink;
    private volatile SystemLinkStatus systemLinkStatus;
    private ScheduledExecutorService systemLinkScheduler;
    // Batch BA：離線寬限（GraceTracker 接入連線流程）。僅在系統連結
    // 已設定時啟用登入閘門；未設定維持單機行為不設閘。
    private volatile SystemLink.GraceTracker graceTracker;
    private volatile boolean lastHeartbeatActive;
    // Batch BE：最近心跳成功且租戶明確 DISABLED（與不可達區分，立即拒絕新登入）
    private volatile boolean lastHeartbeatDisabled;
    private volatile java.util.function.Supplier<Instant> clock = Instant::now;

    /**
     * 系統伺服器連結設定（Batch AZ）：nodeToken 僅供心跳／更新檢查附帶，
     * 不回傳後台、不入 log。fingerprintAcceptor 為系統伺服器憑證
     * TOFU 釘選判斷（由啟動入口以 PinnedFingerprints 提供）。
     * graceStateFile（Batch BA）：離線寬限 lastSuccess 持久化檔；
     * 6 參數建構子預設 ~/.ledger_security/system-link-grace-&lt;tenant&gt;.txt。
     */
    public record SystemLinkConfig(String host, int port, String tenantId,
                                   String nodeToken, String currentVersion,
                                   Predicate<String> fingerprintAcceptor,
                                   Path graceStateFile) {
        public SystemLinkConfig(String host, int port, String tenantId,
                                String nodeToken, String currentVersion,
                                Predicate<String> fingerprintAcceptor) {
            this(host, port, tenantId, nodeToken, currentVersion, fingerprintAcceptor,
                    defaultGraceStateFile(tenantId));
        }

        static Path defaultGraceStateFile(String tenantId) {
            String safe = tenantId == null ? "tenant"
                    : tenantId.replaceAll("[^A-Za-z0-9._-]", "_");
            return Path.of(System.getProperty("user.home"), ".ledger_security",
                    "system-link-grace-" + safe + ".txt");
        }
    }

    /**
     * 最近一次系統連結心跳結果快取（後台唯讀呈現；心跳由排程執行）。
     * graceState（Batch BA／BE）：NOT_CONFIGURED／ONLINE（最近心跳成功且
     * 租戶 ACTIVE）／DISABLED（心跳成功且租戶明確停用，立即拒絕新登入）／
     * GRACE（系統伺服器不可達但在 7 天寬限內，新登入允許）／
     * EXPIRED（逾寬限或從未成功，拒絕新登入，既有 session 不受影響）。
     */
    public record SystemLinkStatus(boolean configured, String host, int port,
                                   String tenantId, String currentVersion,
                                   String tenantStatus, String latestVersion,
                                   boolean mandatory, Instant lastHeartbeatAt,
                                   String lastError, String graceState,
                                   Instant graceLastSuccessAt, Instant graceExpiresAt) {
    }

    /**
     * @param sslContext 伺服器 TLS context（自簽憑證，見 {@link TlsSupport}）
     * @param dbPath     帳套 DB 路徑（SQLite 留客戶伺服器）；null 表示沿用目前已開啟帳套
     */
    public CustomerServer(SSLContext sslContext, String dbPath) {
        this(sslContext, dbPath, Duration.ofMinutes(30));
    }

    public CustomerServer(SSLContext sslContext, String dbPath, Duration idleTimeout) {
        this.sslContext = sslContext;
        this.dbPath = dbPath;
        this.idleTimeout = idleTimeout;
        registerBuiltins();
        operations = new Operations(this);
    }

    /** 後續批次逐項接通操作時註冊 handler（msgType 不得與內建重複）。 */
    public void registerHandler(int msgType, Handler handler) {
        if (handlers.putIfAbsent(msgType, handler) != null) {
            throw new IllegalStateException("msgType 已註冊: " + msgType);
        }
    }

    public synchronized int start(int port) throws IOException {
        // 第一期回環驗證綁 IPv6 loopback；區網部署綁定位址屬後續批次（start(port, bind)）
        return start(port, InetAddress.getByName("::1"));
    }

    public synchronized int start(int port, InetAddress bindAddress) throws IOException {
        if (running.get()) throw new IllegalStateException("伺服器已啟動");
        if (dbPath != null) {
            try {
                DbManager.switchDatabase(dbPath);
            } catch (Exception e) {
                throw new IOException("開啟帳套失敗: " + dbPath, e);
            }
        }
        serverSocket = (SSLServerSocket) sslContext.getServerSocketFactory()
                .createServerSocket(port, 50, bindAddress);
        boundAddress = bindAddress;
        boundPort = serverSocket.getLocalPort();
        startedAt = Instant.now();
        // Batch AV 第 4 項：有上限連線池，防殭屍連線耗盡執行緒
        executor = ConnectionPools.boundedPool("customer-server-conn");
        running.set(true);
        acceptThread = new Thread(this::acceptLoop, "customer-server-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        // AO 批 §9 預設 (a)：排程備份伺服器條件＝CHECKER session 存在。
        // 啟動後定期檢查（每 10 分鐘）；無 CHECKER session 時不執行、不開後門。
        backupScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "customer-server-scheduled-backup");
            t.setDaemon(true);
            return t;
        });
        backupScheduler.scheduleWithFixedDelay(() -> {
            try {
                checkScheduledBackup();
            } catch (Exception e) {
                LOG.log(Level.WARNING, "排程備份檢查失敗", e);
            }
        }, 1, 10, TimeUnit.MINUTES);
        return serverSocket.getLocalPort();
    }

    @Override
    public synchronized void close() {
        running.set(false);
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (IOException ignored) { }
        }
        // Batch AS（健檢 P2）：關閉活躍連線 socket（setSoTimeout(0) 阻塞讀取
        // 不回應執行緒中斷，須關 socket 才解除工作執行緒）
        for (Connection c : connections) c.closeSocket();
        connections.clear();
        if (executor != null) executor.shutdownNow();
        if (backupScheduler != null) backupScheduler.shutdownNow();
        if (systemLinkScheduler != null) systemLinkScheduler.shutdownNow();
        if (systemLink != null) systemLink.close();
        sessions.clear();
        pendingWarnings.clear();
        operations.clearUploads();
    }

    public String dbPath() {
        return dbPath;
    }

    /** 綁定位址（未啟動回 null；客戶伺服器後台呈現用，Batch AZ）。 */
    public InetAddress boundAddress() {
        return boundAddress;
    }

    /** 實際綁定埠（未啟動回 -1）。 */
    public int boundPort() {
        return boundPort;
    }

    /** 啟動時間（未啟動回 null）。 */
    public Instant startedAt() {
        return startedAt;
    }

    /** 設定本伺服器憑證指紋（啟動入口自 keystore 計算後注入，供後台核對）。 */
    public void setCertFingerprint(String fingerprint) {
        this.certFingerprint = fingerprint;
    }

    public String certFingerprint() {
        return certFingerprint;
    }

    /**
     * 設定系統伺服器連結並啟動心跳排程（Batch AZ）：每 60 秒心跳
     * 回報租戶／版本並快取授權狀態與最新版本，供客戶伺服器後台
     * 唯讀呈現。僅交換租戶識別／版本，不傳帳務資料（邊界寫死）。
     * 心跳失敗記錄錯誤摘要並於下次排程重連；token 不入 log。
     */
    public synchronized void configureSystemLink(SystemLinkConfig config) {
        this.systemLinkConfig = config;
        this.graceTracker = new SystemLink.GraceTracker(config.graceStateFile());
        this.lastHeartbeatActive = false;
        this.lastHeartbeatDisabled = false;
        this.systemLinkStatus = buildStatus(config, null, null, false, null, null);
        if (systemLinkScheduler != null) systemLinkScheduler.shutdownNow();
        systemLinkScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "customer-server-system-link");
            t.setDaemon(true);
            return t;
        });
        systemLinkScheduler.scheduleWithFixedDelay(() -> {
            try {
                refreshSystemLinkStatus();
            } catch (Exception e) {
                LOG.log(Level.WARNING, "系統伺服器心跳失敗: " + e.getMessage());
            }
        }, 0, 60, TimeUnit.SECONDS);
    }

    /** 測試注入時鐘（寬限到期判斷）；正式路徑維持 Instant::now。 */
    void setClockForTest(java.util.function.Supplier<Instant> clock) {
        this.clock = clock;
    }

    /**
     * 離線寬限狀態計算（Batch BA／BE 政策）：
     * 最近心跳成功且租戶 ACTIVE → ONLINE；心跳成功且租戶明確
     * DISABLED → DISABLED（立即拒絕新登入，不享寬限；既有 session
     * 不強制登出）。僅系統伺服器不可達時，以上次 ACTIVE 心跳成功
     * 時間起算 7 天寬限，內為 GRACE（既有連線與新登入皆允許）、
     * 逾限或從未成功為 EXPIRED（fail-closed，拒絕新登入）。
     * DISABLED 心跳不刷新 lastSuccess。
     * 未設定系統連結回 NOT_CONFIGURED（不設登入閘門，單機行為不變）。
     */
    String graceState(Instant now) {
        if (systemLinkConfig == null || graceTracker == null) return "NOT_CONFIGURED";
        if (lastHeartbeatActive) return "ONLINE";
        if (lastHeartbeatDisabled) return "DISABLED";
        try {
            graceTracker.checkOffline(now);
            return "GRACE";
        } catch (SystemLink.GraceTracker.GraceExpiredException e) {
            return "EXPIRED";
        }
    }

    /**
     * 新登入寬限閘門（Batch BA）：允許回 null；逾寬限回拒絕訊息
     * （含原因與恢復方式）。僅擋新登入，不影響既有 session 與
     * 帳務權限（職責分離仍由 service 層強制，不因寬限放寬）。
     */
    String graceLoginBlockReason() {
        if (systemLinkConfig == null) return null;
        Instant now = clock.get();
        String state = graceState(now);
        if ("DISABLED".equals(state)) {
            // Batch BE：明確停用立即拒絕，不等寬限到期
            return "租戶授權已停用，拒絕新登入；既有連線不受影響，"
                    + "請聯絡管理員恢復授權後再登入";
        }
        if (!"EXPIRED".equals(state)) return null;
        SystemLinkStatus status = systemLinkStatus;
        String cause = status != null && "DISABLED".equals(status.tenantStatus())
                ? "租戶授權已停用"
                : status != null && status.lastError() != null
                        ? "系統伺服器不可達"
                        : "授權狀態無法確認";
        Instant last = graceTracker == null ? null : graceTracker.lastSuccess();
        return cause + "且離線寬限（7 天）已逾"
                + (last == null ? "（從未成功連線系統伺服器）"
                        : "（上次授權確認 " + last + "）")
                + "，拒絕新登入；既有連線不受影響，"
                + "請聯絡管理員恢復授權／系統伺服器連線後再登入";
    }

    private SystemLinkStatus buildStatus(SystemLinkConfig config, String tenantStatus,
                                         String latestVersion, boolean mandatory,
                                         Instant lastHeartbeatAt, String lastError) {
        Instant lastSuccess = graceTracker == null ? null : graceTracker.lastSuccess();
        Instant expires = lastSuccess == null ? null
                : lastSuccess.plus(SystemLink.GraceTracker.GRACE_PERIOD);
        return new SystemLinkStatus(true, config.host(), config.port(),
                config.tenantId(), config.currentVersion(), tenantStatus,
                latestVersion, mandatory, lastHeartbeatAt, lastError,
                graceState(clock.get()), lastSuccess, expires);
    }

    private static SystemLinkStatus notConfiguredStatus() {
        return new SystemLinkStatus(false, null, -1, null, null,
                null, null, false, null, null, "NOT_CONFIGURED", null, null);
    }

    /**
     * 立即執行一次系統連結心跳並更新快取（排程與測試呼叫；
     * 不在請求分派鎖內執行網路 IO）。未設定連結回 configured=false。
     */
    public SystemLinkStatus refreshSystemLinkStatus() {
        SystemLinkConfig config = systemLinkConfig;
        if (config == null) {
            return notConfiguredStatus();
        }
        try {
            if (systemLink == null) {
                systemLink = SystemLink.connect(config.host(), config.port(),
                        config.fingerprintAcceptor())
                        .withNodeCredentials(config.tenantId(), config.nodeToken());
            }
            Payload p = systemLink.heartbeat(config.tenantId(), config.currentVersion());
            String tenantStatus = p.getString(SystemServer.F_TENANT_STATUS);
            lastHeartbeatActive = "ACTIVE".equals(tenantStatus);
            lastHeartbeatDisabled = "DISABLED".equals(tenantStatus);
            if (lastHeartbeatActive && graceTracker != null) {
                // Batch BA：僅 ACTIVE 心跳刷新寬限起算點；DISABLED 不刷新
                try {
                    graceTracker.recordSuccess(clock.get());
                } catch (IOException e) {
                    LOG.log(Level.WARNING, "寬限狀態寫入失敗: " + e.getMessage());
                }
            }
            systemLinkStatus = buildStatus(config, tenantStatus,
                    p.getString(SystemServer.F_LATEST_VERSION),
                    Boolean.TRUE.equals(p.getBool(SystemServer.F_MANDATORY)),
                    Instant.now(), null);
        } catch (Exception e) {
            lastHeartbeatActive = false;
            // 不可達不等於明確停用：改走 7 天離線寬限判斷
            lastHeartbeatDisabled = false;
            if (systemLink != null) {
                systemLink.close();
                systemLink = null;
            }
            SystemLinkStatus prev = systemLinkStatus;
            systemLinkStatus = buildStatus(config,
                    prev == null ? null : prev.tenantStatus(),
                    prev == null ? null : prev.latestVersion(),
                    prev != null && prev.mandatory(),
                    prev == null ? null : prev.lastHeartbeatAt(),
                    e.getMessage());
        }
        return systemLinkStatus;
    }

    /** 系統連結狀態快取（未設定回 configured=false；不觸發網路 IO）。 */
    public SystemLinkStatus systemLinkStatus() {
        SystemLinkStatus status = systemLinkStatus;
        if (status == null) return notConfiguredStatus();
        // 寬限狀態隨時間推進（心跳失敗期間到期），呈現時即時重算
        if (status.configured()) {
            SystemLinkConfig config = systemLinkConfig;
            if (config != null) {
                return buildStatus(config, status.tenantStatus(), status.latestVersion(),
                        status.mandatory(), status.lastHeartbeatAt(), status.lastError());
            }
        }
        return status;
    }

    /** 串流回傳（如檔案下載分塊）：以同一 requestId 送出中間幀，最終仍回 MSG_RESPONSE。 */
    public void sendStreamFrame(Session session, int msgType, int requestId, Payload payload)
            throws IOException {
        Connection c = session.connection;
        if (c == null) throw new IOException("session 無連線");
        synchronized (c.writeLock) {
            Protocol.writeFrame(c.socket.getOutputStream(), msgType, requestId, payload.encode());
        }
    }

    public int sessionCount() {
        return sessions.size();
    }

    private void acceptLoop() {
        while (running.get()) {
            try {
                SSLSocket socket = (SSLSocket) serverSocket.accept();
                Connection conn = new Connection(socket);
                connections.add(conn);
                try {
                    executor.submit(conn);
                } catch (java.util.concurrent.RejectedExecutionException e) {
                    connections.remove(conn);
                    try { socket.close(); } catch (IOException ignored) { }
                }
            } catch (IOException e) {
                if (running.get()) LOG.log(Level.WARNING, "accept 失敗", e);
            }
        }
    }

    private void registerBuiltins() {
        handlers.put(Protocol.MSG_WHOAMI, (session, req, confirmed, requestId) -> Payload.create()
                .putString(Protocol.F_USERNAME, session.username())
                .putString(Protocol.F_DISPLAY_NAME, session.displayName())
                .putString(Protocol.F_ROLE, session.role().name()));
        handlers.put(Protocol.MSG_ACCOUNT_LIST, (session, req, confirmed, requestId) -> {
            Payload out = Payload.create();
            for (Account a : accountService.getAllAccounts()) {
                out.putString(F_ACCOUNT_CODE, a.code());
                out.putString(F_ACCOUNT_NAME, a.name());
                out.putString(F_ACCOUNT_TYPE, a.type());
                out.putString(F_ACCOUNT_SIDE, a.normalSide());
            }
            return out;
        });
        handlers.put(Protocol.MSG_WORKSTATION_LIST, (session, req, confirmed, requestId) -> {
            requireRole(session, OperatorRole.ADMIN, OperatorRole.CHECKER);
            Payload out = Payload.create();
            for (Session s : sessions.values()) {
                out.putString(F_WORKSTATION, s.username() + "|" + s.role().name()
                        + "|" + s.connectedAt() + "|" + s.remote());
            }
            return out;
        });
        handlers.put(Protocol.MSG_FORCE_LOGOUT, (session, req, confirmed, requestId) -> {
            requireRole(session, OperatorRole.ADMIN);
            String target = req.getString(F_TARGET_USERNAME);
            if (target == null || target.isBlank()) {
                throw new BusinessException("未指定目標使用者");
            }
            int removed = forceLogout(target);
            auditForceLogout(session.username(), target, removed);
            return Payload.create().putLong(Protocol.F_STATUS, removed);
        });
    }

    /** 強制登出指定使用者全部 session 並推送 SESSION_EXPIRED；回移除數。 */
    public int forceLogout(String username) {
        int removed = 0;
        for (Map.Entry<String, Session> e : new ArrayList<>(sessions.entrySet())) {
            if (e.getValue().username().equalsIgnoreCase(username)) {
                sessions.remove(e.getKey());
                Connection c = e.getValue().connection;
                if (c != null) c.sendPush("SESSION_EXPIRED");
                removed++;
            }
        }
        return removed;
    }

    /**
     * 強制登出審計落 DB（AO 批）：audit_log action=FORCE_LOGOUT、
     * operator=執行者、detail（new_data）=target+removed，經 AuditDao
     * 雜湊鏈寫入。DB 不可用時不阻擋登出，僅 log 警告。
     */
    void auditForceLogout(String operator, String target, int removed) {
        try (var conn = DbManager.get()) {
            new AuditDao().log(conn, "FORCE_LOGOUT", "session", null, operator,
                    null, "target=" + target + "; removed=" + removed);
        } catch (Exception e) {
            LOG.log(Level.WARNING, "強制登出審計寫入失敗（登出已執行，不阻擋）: "
                    + e.getMessage());
        }
    }

    /**
     * 排程備份檢查（AO 批 §9 預設 (a)）：有 CHECKER session 存在時，
     * 以該使用者身分 runScheduledBackupIfDue（service 內再強制 CHECKER、
     * 排程啟用與到期判斷）；無 CHECKER session 或未設定帳套路徑時不執行。
     *
     * @return 本次檢查結果；未執行回 null
     */
    public BackupService.ScheduledBackupResult checkScheduledBackup() {
        purgeExpiredWarnings(); // 定期清理（排程檢查每 10 分鐘觸發，Batch AS 健檢 P2）
        if (dbPath == null) return null;
        Session checker = null;
        for (Session s : sessions.values()) {
            // Batch AS（健檢 P2）：已閒置逾時的 CHECKER 不觸發備份（不開 session 後門）
            if (s.role() == OperatorRole.CHECKER
                    && !isIdleExpired(s.lastSeen, Instant.now(), idleTimeout)) {
                checker = s;
                break;
            }
        }
        if (checker == null) return null;
        synchronized (dispatchLock) {
            try {
                SessionContext.setUser(checker.username(), checker.displayName());
                return backupService.runScheduledBackupIfDue(Path.of(dbPath),
                        Path.of("data", "backups"), checker.username(), LocalDateTime.now());
            } finally {
                SessionContext.clear();
            }
        }
    }

    /** 閒置逾時判斷（session 驗證與排程備份 CHECKER 檢核共用）。 */
    static boolean isIdleExpired(Instant lastSeen, Instant now, Duration idleTimeout) {
        return Duration.between(lastSeen, now).compareTo(idleTimeout) > 0;
    }

    /** 清理逾時警告憑證（Batch AS 健檢 P2）：寫入前與定期檢查時呼叫。 */
    void purgeExpiredWarnings() {
        Instant now = Instant.now();
        pendingWarnings.values().removeIf(w -> now.isAfter(w.expiry()));
    }

    private static void requireRole(Session session, OperatorRole... allowed) {
        for (OperatorRole r : allowed) {
            if (session.role() == r) return;
        }
        throw new ForbiddenException("權限不足: " + session.role());
    }

    static final class ForbiddenException extends BusinessException {
        private static final long serialVersionUID = 1L;
        ForbiddenException(String msg) { super(msg); }
    }

    private static String hashToken(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private final class Connection implements Runnable {
        private final SSLSocket socket;
        private final Object writeLock = new Object();
        private boolean helloDone;
        private String sessionHash;

        Connection(SSLSocket socket) {
            this.socket = socket;
        }

        @Override
        public void run() {
            try (socket) {
                socket.setUseClientMode(false);
                socket.setSoTimeout(ConnectionPools.READ_TIMEOUT_MILLIS); // Batch AV：搭配 client 心跳保活
                while (running.get()) {
                    Protocol.Frame frame = Protocol.readFrame(socket.getInputStream());
                    if (frame == null) break;
                    handle(frame);
                }
            } catch (Protocol.ProtocolException e) {
                LOG.warning("協定結構錯誤，斷線: " + e.getMessage());
            } catch (IOException e) {
                LOG.fine("連線結束: " + e.getMessage());
            } finally {
                if (sessionHash != null) sessions.remove(sessionHash);
                connections.remove(this);
            }
        }

        void closeSocket() {
            try { socket.close(); } catch (IOException ignored) { }
        }

        void sendPush(String kind) {
            try {
                Payload p = Payload.create().putString(Protocol.F_PUSH_KIND, kind);
                synchronized (writeLock) {
                    Protocol.writeFrame(socket.getOutputStream(), Protocol.MSG_PUSH, 0, p.encode());
                }
            } catch (IOException ignored) {
                // 對端已斷線，推送失敗不影響 session 失效
            }
        }

        private void reply(int msgType, int requestId, Payload payload) throws IOException {
            synchronized (writeLock) {
                Protocol.writeFrame(socket.getOutputStream(), msgType, requestId, payload.encode());
            }
        }

        private void replyError(int requestId, int errorCode, String message) throws IOException {
            reply(Protocol.MSG_ERROR, requestId, Payload.create()
                    .putLong(Protocol.F_ERROR_CODE, errorCode)
                    .putString(Protocol.F_MESSAGE, message));
        }

        private void handle(Protocol.Frame frame) throws IOException {
            Payload req;
            try {
                req = Payload.decode(frame.payload());
            } catch (Protocol.ProtocolException e) {
                replyError(frame.requestId(), Protocol.ERR_MALFORMED_PAYLOAD, "payload 結構錯誤");
                return;
            }
            switch (frame.msgType()) {
                case Protocol.MSG_HELLO -> handleHello(frame, req);
                case Protocol.MSG_LOGIN -> handleLogin(frame, req);
                case Protocol.MSG_LOGOUT -> {
                    if (sessionHash != null) sessions.remove(sessionHash);
                    sessionHash = null;
                    reply(Protocol.MSG_RESPONSE, frame.requestId(), Payload.create());
                }
                case Protocol.MSG_HEARTBEAT -> reply(Protocol.MSG_RESPONSE, frame.requestId(),
                        Payload.create());
                default -> handleOperation(frame, req);
            }
        }

        private void handleHello(Protocol.Frame frame, Payload req) throws IOException {
            long major = req.getLongOr(Protocol.F_VERSION_MAJOR, -1);
            if (major != Protocol.VERSION_MAJOR) {
                replyError(frame.requestId(), Protocol.ERR_VERSION_MISMATCH,
                        "協定 major 版本不符（工作站 major=" + major + "，伺服器支援 "
                                + Protocol.VERSION_MAJOR + ".x）：須升級工作站至相容版本後再連線");
                return;
            }
            helloDone = true;
            reply(Protocol.MSG_HELLO_RESULT, frame.requestId(), Payload.create()
                    .putLong(Protocol.F_VERSION_MAJOR, Protocol.VERSION_MAJOR)
                    .putLong(Protocol.F_VERSION_MINOR, Protocol.VERSION_MINOR)
                    .putString(Protocol.F_SERVER_NAME, "JAVA-FINAL customer-server"));
        }

        private void handleLogin(Protocol.Frame frame, Payload req) throws IOException {
            if (!helloDone) {
                replyError(frame.requestId(), Protocol.ERR_PROTOCOL, "須先 HELLO");
                return;
            }
            String username = req.getString(Protocol.F_USERNAME);
            String password = req.getString(F_PASSWORD);
            synchronized (dispatchLock) {
                try {
                    authService.login(username, password);
                    // Batch BA：離線寬限閘門（憑證驗證後、核發 session 前；
                    // 逾寬限拒絕新登入，既有 session 不受影響）
                    String graceBlock = graceLoginBlockReason();
                    if (graceBlock != null) {
                        replyError(frame.requestId(),
                                Protocol.ERR_TENANT_GRACE_EXPIRED, graceBlock);
                        return;
                    }
                    String canonical = SessionContext.getUser();
                    String display = SessionContext.getUserDisplay();
                    AuthService.UserAccount account = authService.getAccount(canonical);
                    OperatorRole role = account != null ? account.role() : OperatorRole.AUDITOR;
                    byte[] raw = new byte[32];
                    new SecureRandom().nextBytes(raw);
                    String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
                    // Batch AS（健檢 P2）：同連線重複登入先移除舊 session，不洩漏
                    if (sessionHash != null) sessions.remove(sessionHash);
                    sessionHash = hashToken(token);
                    Session session = new Session(canonical, display, role,
                            String.valueOf(socket.getRemoteSocketAddress()));
                    session.connection = this;
                    sessions.put(sessionHash, session);
                    reply(Protocol.MSG_LOGIN_RESULT, frame.requestId(), Payload.create()
                            .putString(Protocol.F_SESSION_TOKEN, token)
                            .putString(Protocol.F_USERNAME, canonical)
                            .putString(Protocol.F_DISPLAY_NAME, display)
                            .putString(Protocol.F_ROLE, role.name()));
                } catch (BusinessException e) {
                    replyError(frame.requestId(), Protocol.ERR_BAD_CREDENTIALS, e.getMessage());
                } finally {
                    SessionContext.clear();
                }
            }
        }

        private void handleOperation(Protocol.Frame frame, Payload req) throws IOException {
            if (!helloDone) {
                replyError(frame.requestId(), Protocol.ERR_PROTOCOL, "須先 HELLO");
                return;
            }
            String token = req.getString(Protocol.F_SESSION_TOKEN);
            Session session = token == null ? null : sessions.get(hashToken(token));
            if (session == null) {
                replyError(frame.requestId(), Protocol.ERR_UNAUTHENTICATED, "未登入或 session 已失效");
                return;
            }
            if (isIdleExpired(session.lastSeen, Instant.now(), idleTimeout)) {
                sessions.remove(hashToken(token));
                replyError(frame.requestId(), Protocol.ERR_SESSION_EXPIRED, "session 閒置逾時");
                return;
            }
            session.lastSeen = Instant.now();
            Handler handler = handlers.get(frame.msgType());
            if (handler == null) {
                replyError(frame.requestId(), Protocol.ERR_UNKNOWN_MESSAGE,
                        "操作尚未接通: " + frame.msgType());
                return;
            }
            // 警告確認重送驗證：憑證綁定 session＋msgType＋payload 雜湊，逾時失效
            boolean confirmed = false;
            String confirmToken = req.getString(Protocol.F_CONFIRM_TOKEN);
            if (confirmToken != null) {
                PendingWarning pending = pendingWarnings.remove(hashToken(confirmToken));
                if (pending == null || !pending.sessionHash().equals(hashToken(token))
                        || pending.msgType() != frame.msgType()
                        || !pending.payloadHash().equals(payloadHash(frame, req))
                        || Instant.now().isAfter(pending.expiry())) {
                    replyError(frame.requestId(), Protocol.ERR_WARNING_CONFIRM_INVALID,
                            "警告確認憑證無效或逾時");
                    return;
                }
                confirmed = true;
            }
            synchronized (dispatchLock) {
                try {
                    SessionContext.setUser(session.username(), session.displayName());
                    Payload result = handler.handle(session, req, confirmed, frame.requestId());
                    reply(Protocol.MSG_RESPONSE, frame.requestId(),
                            result != null ? result : Payload.create());
                } catch (WarningRequired w) {
                    byte[] raw = new byte[24];
                    new SecureRandom().nextBytes(raw);
                    String warningToken = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
                    purgeExpiredWarnings();
                    pendingWarnings.put(hashToken(warningToken), new PendingWarning(
                            hashToken(token), frame.msgType(), payloadHash(frame, req),
                            Instant.now().plus(Duration.ofMinutes(5))));
                    reply(Protocol.MSG_WARNING, frame.requestId(), Payload.create()
                            .putLong(Protocol.F_ERROR_CODE, w.warningCode)
                            .putString(Protocol.F_MESSAGE, w.getMessage())
                            .putString(Protocol.F_WARNING_TOKEN, warningToken));
                } catch (ForbiddenException e) {
                    replyError(frame.requestId(), Protocol.ERR_FORBIDDEN, e.getMessage());
                } catch (BusinessException e) {
                    replyError(frame.requestId(), Protocol.ERR_BUSINESS, e.getMessage());
                } catch (Exception e) {
                    LOG.log(Level.WARNING, "操作處理失敗 msgType=" + frame.msgType(), e);
                    replyError(frame.requestId(), Protocol.ERR_INTERNAL, "伺服器內部錯誤");
                } finally {
                    SessionContext.clear();
                }
            }
        }

        /** payload 雜湊排除確認憑證欄位，使首次與重送可比對（防確認後竄改內容）。 */
        private String payloadHash(Protocol.Frame frame, Payload req) {
            return hashToken(frame.msgType() + ":"
                    + HexFormat.of().formatHex(req.encodeExcluding(Protocol.F_CONFIRM_TOKEN)));
        }
    }
}
