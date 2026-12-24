package com.ledger.net;

import com.ledger.service.AuthService;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 系統伺服器（Batch AN，設計 §2.3／§11.1）：租戶授權狀態、版本與更新推送。
 *
 * <p><b>邊界寫死：帳務資料不上系統伺服器。</b>本伺服器僅存租戶識別／
 * 狀態、發布版本（更新包＋簽章）、節點心跳（租戶、版本、時間）與
 * 系統管理員帳號（密碼雜湊）；不接收、不儲存任何傳票／報表／附件／
 * 租戶使用者資料。管理員身分獨立於租戶使用者體系。</p>
 *
 * <p>更新發布須附 Ed25519 簽章，伺服器以設定公鑰驗證後才受理
 * （防推送污染）；客戶伺服器／工作站下載後再驗一次才套用
 * （見 {@link UpdateManager}）。</p>
 */
public final class SystemServer implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(SystemServer.class.getName());

    // 欄位（300 起）
    public static final int F_TENANT_ID = 300;
    public static final int F_TENANT_STATUS = 301; // ACTIVE / DISABLED
    public static final int F_TENANT_LINE = 302;
    public static final int F_VERSION = 303;
    public static final int F_MANDATORY = 304;
    public static final int F_SIGNATURE = 305;
    public static final int F_RELEASE_LINE = 306;
    public static final int F_NODE_LINE = 307;
    public static final int F_LATEST_VERSION = 308;
    /** 節點 token（Batch AV 第 4 項）：管理員核發，伺服器僅存 SHA-256 雜湊。 */
    public static final int F_NODE_TOKEN = 309;
    /** 連線池上限（Batch AV 第 4 項）：超過即拒絕新連線，防殭屍連線耗盡執行緒。 */
    public static final int MAX_CONNECTIONS = 64;
    /** 讀取逾時毫秒：搭配 client 60 秒心跳保活，殭屍連線自動釋放。 */
    public static final int READ_TIMEOUT_MILLIS = 180_000;
    /** 更新包總長上限 64 MiB（AO 批分塊發布揭露上限，BEGIN 宣告超過即拒絕）。 */
    public static final long MAX_RELEASE_PACKAGE_BYTES = 64L * 1024 * 1024;
    private static final int RELEASE_CHUNK_BYTES = 256 * 1024;

    private final SSLContext sslContext;
    private final String dbPath;
    private final PublicKey releasePublicKey;
    /** Admin session 閒置逾時（Batch AS 健檢 P1）：預設 30 分鐘。 */
    public static final Duration DEFAULT_ADMIN_IDLE_TIMEOUT = Duration.ofMinutes(30);

    /** 系統管理員 session（token 僅存雜湊，記錄最後活躍時間供閒置逾時）。 */
    private static final class AdminSession {
        final String username;
        volatile Instant lastSeen = Instant.now();

        AdminSession(String username) {
            this.username = username;
        }
    }

    private final Duration adminIdleTimeout;
    private final Map<String, AdminSession> adminSessions = new ConcurrentHashMap<>(); // tokenHash->session
    private final Map<String, ReleaseUpload> releaseUploads = new ConcurrentHashMap<>();
    // Batch AS（健檢 P2）：追蹤活躍連線，close() 時逐一關閉（阻塞 read 不回應中斷）
    private final Set<SSLSocket> connections = ConcurrentHashMap.newKeySet();

    /** 分塊發布暫存（AO 批）：組裝中不落 DB，END 驗證通過才寫 sys_releases。 */
    private static final class ReleaseUpload {
        final String admin;
        final String version;
        final String signature;
        final boolean mandatory;
        final long totalLen;
        final String sha256;
        final java.util.TreeMap<Long, byte[]> chunks = new java.util.TreeMap<>();
        final Instant createdAt = Instant.now(); // TTL 清理用（Batch AS 健檢 P2）
        long received;

        ReleaseUpload(String admin, String version, String signature, boolean mandatory,
                      long totalLen, String sha256) {
            this.admin = admin;
            this.version = version;
            this.signature = signature;
            this.mandatory = mandatory;
            this.totalLen = totalLen;
            this.sha256 = sha256;
        }
    }
    private final Object dbLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private SSLServerSocket serverSocket;
    private ExecutorService executor;

    /**
     * @param dbPath           系統伺服器 DB 路徑（SQLite）
     * @param releasePublicKey 更新包簽章驗證公鑰
     * @param adminUsername    初始系統管理員（不存在時建立）
     * @param adminPassword    初始管理員密碼（僅建立時使用，不入 log）
     */
    public SystemServer(SSLContext sslContext, String dbPath, PublicKey releasePublicKey,
                        String adminUsername, String adminPassword) throws Exception {
        this(sslContext, dbPath, releasePublicKey, adminUsername, adminPassword,
                DEFAULT_ADMIN_IDLE_TIMEOUT);
    }

    /** 閒置逾時可注入（測試用）；正式路徑用預設 30 分鐘。 */
    SystemServer(SSLContext sslContext, String dbPath, PublicKey releasePublicKey,
                 String adminUsername, String adminPassword, Duration adminIdleTimeout)
            throws Exception {
        this.sslContext = sslContext;
        this.dbPath = dbPath;
        this.releasePublicKey = releasePublicKey;
        this.adminIdleTimeout = adminIdleTimeout;
        initDb(adminUsername, adminPassword);
    }

    private Connection open() throws Exception {
        return DriverManager.getConnection("jdbc:sqlite:" + dbPath);
    }

    private void initDb(String adminUsername, String adminPassword) throws Exception {
        Path parent = Path.of(dbPath).getParent();
        if (parent != null) Files.createDirectories(parent);
        synchronized (dbLock) {
            try (Connection c = open(); Statement st = c.createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS sys_admins (username TEXT PRIMARY KEY, password TEXT)");
                st.execute("CREATE TABLE IF NOT EXISTS sys_tenants (tenant_id TEXT PRIMARY KEY, status TEXT, updated_at TEXT)");
                // Batch AV 第 4 項：節點 token 雜湊欄（舊 DB 補欄，冪等）
                try {
                    st.execute("ALTER TABLE sys_tenants ADD COLUMN node_token_hash TEXT");
                } catch (Exception ignored) {
                    // 欄已存在
                }
                st.execute("CREATE TABLE IF NOT EXISTS sys_releases (version TEXT PRIMARY KEY, sha256 TEXT, signature TEXT, mandatory INTEGER, package BLOB, published_at TEXT)");
                st.execute("CREATE TABLE IF NOT EXISTS sys_nodes (tenant_id TEXT PRIMARY KEY, version TEXT, last_heartbeat TEXT)");
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT OR IGNORE INTO sys_admins (username, password) VALUES (?,?)")) {
                    ps.setString(1, adminUsername);
                    ps.setString(2, AuthService.hashPassword(adminPassword));
                    ps.executeUpdate();
                }
            }
        }
    }

    public synchronized int start(int port) throws IOException {
        return start(port, InetAddress.getByName("::1"));
    }

    public synchronized int start(int port, InetAddress bind) throws IOException {
        serverSocket = (SSLServerSocket) sslContext.getServerSocketFactory()
                .createServerSocket(port, 50, bind);
        executor = boundedPool("system-server-conn");
        running.set(true);
        Thread accept = new Thread(() -> {
            while (running.get()) {
                try {
                    SSLSocket s = (SSLSocket) serverSocket.accept();
                    try {
                        executor.submit(() -> handleConnection(s));
                    } catch (java.util.concurrent.RejectedExecutionException e) {
                        try { s.close(); } catch (IOException ignored) { }
                    }
                } catch (IOException e) {
                    if (running.get()) LOG.log(Level.WARNING, "accept 失敗", e);
                }
            }
        }, "system-server-accept");
        accept.setDaemon(true);
        accept.start();
        return serverSocket.getLocalPort();
    }

    @Override
    public synchronized void close() {
        running.set(false);
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (IOException ignored) { }
        }
        // Batch AS（健檢 P2）：關閉活躍連線，解除阻塞於 readFrame 的工作執行緒
        for (SSLSocket conn : connections) {
            try { conn.close(); } catch (IOException ignored) { }
        }
        connections.clear();
        adminSessions.clear();
        releaseUploads.clear();
        if (executor != null) executor.shutdownNow();
    }

    /** 有上限連線池（Batch AV 第 4 項）：64 執行緒＋64 佇列，超過拒絕。 */
    static ExecutorService boundedPool(String name) {
        return new java.util.concurrent.ThreadPoolExecutor(
                MAX_CONNECTIONS, MAX_CONNECTIONS, 60, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(MAX_CONNECTIONS),
                r -> {
                    Thread t = new Thread(r, name);
                    t.setDaemon(true);
                    return t;
                });
    }

    /**
     * 節點 token 認證（Batch AV 第 4 項）：租戶須先由管理員核發 token
     * （MSG_TENANT_SET_STATUS 附 F_NODE_TOKEN，僅存雜湊）；心跳／更新
     * 檢查／下載未帶或不符一律拒絕，未核發租戶亦拒絕（fail-closed）。
     */
    private boolean nodeAuthenticated(Connection c, String tenantId, String nodeToken)
            throws Exception {
        if (tenantId == null || nodeToken == null || nodeToken.isBlank()) return false;
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT node_token_hash FROM sys_tenants WHERE tenant_id=?")) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return false;
                String stored = rs.getString(1);
                return stored != null && MessageDigest.isEqual(
                        stored.getBytes(StandardCharsets.UTF_8),
                        hashToken(nodeToken).getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    private void handleConnection(SSLSocket socket) {
        boolean[] helloDone = {false};
        // 本連線核發的 admin token 雜湊：登出／重複登入／斷線時清理（Batch AS 健檢 P1）
        Set<String> connTokens = ConcurrentHashMap.newKeySet();
        connections.add(socket);
        try (socket) {
            socket.setUseClientMode(false);
            socket.setSoTimeout(READ_TIMEOUT_MILLIS);
            while (running.get()) {
                Protocol.Frame frame = Protocol.readFrame(socket.getInputStream());
                if (frame == null) break;
                Payload req = Payload.decode(frame.payload());
                // Batch AS（健檢 P1）：所有非 HELLO 訊息須先完成版本協商
                if (frame.msgType() != Protocol.MSG_HELLO && !helloDone[0]) {
                    replyError(socket, frame.requestId(), Protocol.ERR_PROTOCOL,
                            "須先 HELLO 完成版本協商");
                    continue;
                }
                switch (frame.msgType()) {
                    case Protocol.MSG_HELLO -> {
                        if (req.getLongOr(Protocol.F_VERSION_MAJOR, -1) != Protocol.VERSION_MAJOR) {
                            replyError(socket, frame.requestId(), Protocol.ERR_VERSION_MISMATCH,
                                    "協定 major 版本不符：須升級工作站至相容版本後再連線");
                        } else {
                            helloDone[0] = true;
                            reply(socket, Protocol.MSG_HELLO_RESULT, frame.requestId(), Payload.create()
                                    .putLong(Protocol.F_VERSION_MAJOR, Protocol.VERSION_MAJOR)
                                    .putString(Protocol.F_SERVER_NAME, "JAVA-FINAL system-server"));
                        }
                    }
                    case Protocol.MSG_LOGIN -> handleAdminLogin(socket, frame, req, connTokens);
                    case Protocol.MSG_LOGOUT -> {
                        // Batch AS（健檢 P1）：登出即失效 token（帶 token 者移除該 token，
                        // 未帶者移除本連線核發的全部 token）
                        String token = req.getString(Protocol.F_SESSION_TOKEN);
                        if (token != null) {
                            adminSessions.remove(hashToken(token));
                            connTokens.remove(hashToken(token));
                        } else {
                            connTokens.forEach(adminSessions::remove);
                            connTokens.clear();
                        }
                        reply(socket, Protocol.MSG_RESPONSE, frame.requestId(), Payload.create());
                    }
                    case Protocol.MSG_HEARTBEAT ->
                            reply(socket, Protocol.MSG_RESPONSE, frame.requestId(), Payload.create());
                    case Protocol.MSG_NODE_HEARTBEAT, Protocol.MSG_UPDATE_CHECK ->
                            handleNode(socket, frame, req);
                    case Protocol.MSG_UPDATE_DOWNLOAD -> handleDownload(socket, frame, req);
                    default -> handleAdmin(socket, frame, req);
                }
            }
        } catch (Exception e) {
            LOG.fine("系統伺服器連線結束: " + e.getMessage());
        } finally {
            connections.remove(socket);
            // Batch AS（健檢 P1）：斷線清理本連線核發的 admin session
            connTokens.forEach(adminSessions::remove);
        }
    }

    private void handleAdminLogin(SSLSocket socket, Protocol.Frame frame, Payload req,
                                  Set<String> connTokens)
            throws Exception {
        String user = req.getString(Protocol.F_USERNAME);
        String pass = req.getString(CustomerServer.F_PASSWORD);
        boolean ok = false;
        synchronized (dbLock) {
            try (Connection c = open();
                 PreparedStatement ps = c.prepareStatement(
                         "SELECT password FROM sys_admins WHERE username=?")) {
                ps.setString(1, user);
                try (ResultSet rs = ps.executeQuery()) {
                    ok = rs.next() && pass != null && AuthService.verifyPassword(pass, rs.getString(1));
                }
            }
        }
        if (!ok) {
            replyError(socket, frame.requestId(), Protocol.ERR_BAD_CREDENTIALS, "帳號或密碼錯誤");
            return;
        }
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        // 同連線重複登入：先失效舊 token，不洩漏舊 session（Batch AS 健檢 P2）
        connTokens.forEach(adminSessions::remove);
        connTokens.clear();
        connTokens.add(hashToken(token));
        adminSessions.put(hashToken(token), new AdminSession(user));
        reply(socket, Protocol.MSG_LOGIN_RESULT, frame.requestId(), Payload.create()
                .putString(Protocol.F_SESSION_TOKEN, token)
                .putString(Protocol.F_USERNAME, user)
                .putString(Protocol.F_ROLE, "SYSADMIN"));
    }

    private void handleNode(SSLSocket socket, Protocol.Frame frame, Payload req) throws Exception {
        String tenantId = req.getString(F_TENANT_ID);
        String version = req.getString(F_VERSION);
        String status = "UNKNOWN";
        String latest = null;
        boolean mandatory = false;
        synchronized (dbLock) {
            try (Connection c = open()) {
                if (!nodeAuthenticated(c, tenantId, req.getString(F_NODE_TOKEN))) {
                    replyError(socket, frame.requestId(), Protocol.ERR_UNAUTHENTICATED,
                            "節點 token 未核發或不符");
                    return;
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT status FROM sys_tenants WHERE tenant_id=?")) {
                    ps.setString(1, tenantId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) status = rs.getString(1);
                    }
                }
                if (frame.msgType() == Protocol.MSG_NODE_HEARTBEAT && tenantId != null) {
                    try (PreparedStatement ps = c.prepareStatement(
                            "INSERT INTO sys_nodes (tenant_id, version, last_heartbeat) VALUES (?,?,?) "
                                    + "ON CONFLICT(tenant_id) DO UPDATE SET version=excluded.version, "
                                    + "last_heartbeat=excluded.last_heartbeat")) {
                        ps.setString(1, tenantId);
                        ps.setString(2, version);
                        ps.setString(3, Instant.now().toString());
                        ps.executeUpdate();
                    }
                }
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery(
                             "SELECT version, mandatory FROM sys_releases ORDER BY published_at DESC")) {
                    while (rs.next()) {
                        String v = rs.getString(1);
                        if (latest == null || UpdateManager.compareVersions(v, latest) > 0) {
                            latest = v;
                            mandatory = rs.getInt(2) == 1;
                        }
                    }
                }
            }
        }
        Payload out = Payload.create()
                .putString(F_TENANT_STATUS, status)
                .putBool(F_MANDATORY, mandatory);
        if (latest != null) out.putString(F_LATEST_VERSION, latest);
        reply(socket, Protocol.MSG_RESPONSE, frame.requestId(), out);
    }

    private void handleDownload(SSLSocket socket, Protocol.Frame frame, Payload req) throws Exception {
        String version = req.getString(F_VERSION);
        synchronized (dbLock) {
            try (Connection c = open()) {
                if (!nodeAuthenticated(c, req.getString(F_TENANT_ID), req.getString(F_NODE_TOKEN))) {
                    replyError(socket, frame.requestId(), Protocol.ERR_UNAUTHENTICATED,
                            "節點 token 未核發或不符");
                    return;
                }
            }
        }
        byte[] pkg = null;
        String sha = null;
        String signature = null;
        synchronized (dbLock) {
            try (Connection c = open();
                 PreparedStatement ps = c.prepareStatement(
                         "SELECT sha256, signature, package FROM sys_releases WHERE version=?")) {
                ps.setString(1, version);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        sha = rs.getString(1);
                        signature = rs.getString(2);
                        pkg = rs.getBytes(3);
                    }
                }
            }
        }
        if (pkg == null) {
            replyError(socket, frame.requestId(), Protocol.ERR_BUSINESS, "找不到版本: " + version);
            return;
        }
        int seq = 0;
        for (int pos = 0; pos < pkg.length; pos += 256 * 1024) {
            int len = Math.min(256 * 1024, pkg.length - pos);
            byte[] chunk = new byte[len];
            System.arraycopy(pkg, pos, chunk, 0, len);
            reply(socket, Protocol.MSG_FILE_CHUNK, frame.requestId(), Payload.create()
                    .putLong(Operations.F_CHUNK_SEQ, seq++)
                    .putBytes(Operations.F_CHUNK_DATA, chunk));
        }
        reply(socket, Protocol.MSG_RESPONSE, frame.requestId(), Payload.create()
                .putString(F_VERSION, version)
                .putLong(Operations.F_TOTAL_LEN, pkg.length)
                .putString(Operations.F_SHA256, sha)
                .putString(F_SIGNATURE, signature));
    }

    private void handleAdmin(SSLSocket socket, Protocol.Frame frame, Payload req) throws Exception {
        String token = req.getString(Protocol.F_SESSION_TOKEN);
        AdminSession session = token == null ? null : adminSessions.get(hashToken(token));
        if (session == null) {
            replyError(socket, frame.requestId(), Protocol.ERR_UNAUTHENTICATED, "須系統管理員登入");
            return;
        }
        // Batch AS（健檢 P1）：admin session 閒置逾時（預設 30 分鐘）即失效
        if (Duration.between(session.lastSeen, Instant.now()).compareTo(adminIdleTimeout) > 0) {
            adminSessions.remove(hashToken(token));
            replyError(socket, frame.requestId(), Protocol.ERR_SESSION_EXPIRED,
                    "系統管理員 session 閒置逾時，請重新登入");
            return;
        }
        session.lastSeen = Instant.now();
        synchronized (dbLock) {
            try (Connection c = open()) {
                switch (frame.msgType()) {
                    case Protocol.MSG_TENANT_LIST -> {
                        Payload out = Payload.create();
                        try (Statement st = c.createStatement();
                             ResultSet rs = st.executeQuery(
                                     "SELECT tenant_id, status, updated_at FROM sys_tenants ORDER BY tenant_id")) {
                            while (rs.next()) {
                                out.putString(F_TENANT_LINE, rs.getString(1) + "|"
                                        + rs.getString(2) + "|" + rs.getString(3));
                            }
                        }
                        reply(socket, Protocol.MSG_RESPONSE, frame.requestId(), out);
                    }
                    case Protocol.MSG_TENANT_SET_STATUS -> {
                        String tenantId = req.getString(F_TENANT_ID);
                        String status = req.getString(F_TENANT_STATUS);
                        if (tenantId == null || !("ACTIVE".equals(status) || "DISABLED".equals(status))) {
                            replyError(socket, frame.requestId(), Protocol.ERR_BUSINESS,
                                    "租戶或狀態不合法");
                            return;
                        }
                        // AO 批 §9 預設 (e)：停用租戶須二次確認（confirm=true）
                        if ("DISABLED".equals(status)
                                && !Boolean.TRUE.equals(req.getBool(Protocol.F_CONFIRM))) {
                            replyError(socket, frame.requestId(), Protocol.ERR_BUSINESS,
                                    "停用租戶為敏感操作，須二次確認（confirm=true）後再送出");
                            return;
                        }
                        String nodeToken = req.getString(F_NODE_TOKEN);
                        try (PreparedStatement ps = c.prepareStatement(
                                "INSERT INTO sys_tenants (tenant_id, status, updated_at, node_token_hash) "
                                        + "VALUES (?,?,?,?) "
                                        + "ON CONFLICT(tenant_id) DO UPDATE SET status=excluded.status, "
                                        + "updated_at=excluded.updated_at, "
                                        + "node_token_hash=COALESCE(excluded.node_token_hash, "
                                        + "sys_tenants.node_token_hash)")) {
                            ps.setString(1, tenantId);
                            ps.setString(2, status);
                            ps.setString(3, Instant.now().toString());
                            // Batch AV：核發／輪替節點 token 僅存雜湊，未附則保留舊值
                            ps.setString(4, nodeToken == null || nodeToken.isBlank()
                                    ? null : hashToken(nodeToken));
                            ps.executeUpdate();
                        }
                        reply(socket, Protocol.MSG_RESPONSE, frame.requestId(), Payload.create());
                    }
                    case Protocol.MSG_RELEASE_PUBLISH -> handlePublish(socket, frame, req, c);
                    case Protocol.MSG_RELEASE_PUBLISH_BEGIN ->
                            handlePublishBegin(socket, frame, req, adminUser(req));
                    case Protocol.MSG_RELEASE_PUBLISH_CHUNK ->
                            handlePublishChunk(socket, frame, req, adminUser(req));
                    case Protocol.MSG_RELEASE_PUBLISH_END ->
                            handlePublishEnd(socket, frame, req, c, adminUser(req));
                    case Protocol.MSG_RELEASE_LIST -> {
                        Payload out = Payload.create();
                        try (Statement st = c.createStatement();
                             ResultSet rs = st.executeQuery(
                                     "SELECT version, sha256, mandatory, published_at FROM sys_releases "
                                             + "ORDER BY published_at")) {
                            while (rs.next()) {
                                out.putString(F_RELEASE_LINE, rs.getString(1) + "|" + rs.getString(2)
                                        + "|" + rs.getInt(3) + "|" + rs.getString(4));
                            }
                        }
                        reply(socket, Protocol.MSG_RESPONSE, frame.requestId(), out);
                    }
                    case Protocol.MSG_NODE_LIST -> {
                        Payload out = Payload.create();
                        try (Statement st = c.createStatement();
                             ResultSet rs = st.executeQuery(
                                     "SELECT tenant_id, version, last_heartbeat FROM sys_nodes "
                                             + "ORDER BY tenant_id")) {
                            while (rs.next()) {
                                out.putString(F_NODE_LINE, rs.getString(1) + "|" + rs.getString(2)
                                        + "|" + rs.getString(3));
                            }
                        }
                        reply(socket, Protocol.MSG_RESPONSE, frame.requestId(), out);
                    }
                    default -> replyError(socket, frame.requestId(),
                            Protocol.ERR_UNKNOWN_MESSAGE, "操作尚未接通: " + frame.msgType());
                }
            }
        }
    }

    private String adminUser(Payload req) {
        String token = req.getString(Protocol.F_SESSION_TOKEN);
        AdminSession session = token == null ? null : adminSessions.get(hashToken(token));
        return session == null ? null : session.username;
    }

    /**
     * 發布更新包（舊單包路徑保留相容）：package 以 F_CHUNK_DATA bytes
     * 欄位承載，單包 ≤256KiB 欄位上限；較大更新包請走分塊發布
     * （MSG_RELEASE_PUBLISH_BEGIN/CHUNK/END，總長上限 64 MiB）。
     * mandatory 發布須二次確認（AO 批 §9 預設 (e)）。
     */
    private void handlePublish(SSLSocket socket, Protocol.Frame frame, Payload req, Connection c)
            throws Exception {
        String version = req.getString(F_VERSION);
        byte[] pkg = req.getBytes(Operations.F_CHUNK_DATA);
        String signature = req.getString(F_SIGNATURE);
        boolean mandatory = Boolean.TRUE.equals(req.getBool(F_MANDATORY));
        if (version == null || pkg == null || signature == null) {
            replyError(socket, frame.requestId(), Protocol.ERR_BUSINESS, "發布欄位不完整");
            return;
        }
        if (mandatory && !Boolean.TRUE.equals(req.getBool(Protocol.F_CONFIRM))) {
            replyError(socket, frame.requestId(), Protocol.ERR_BUSINESS,
                    "強制升級（mandatory）發布為敏感操作，須二次確認（confirm=true）後再送出");
            return;
        }
        storeRelease(socket, frame, c, version, pkg, signature, mandatory);
    }

    /** 分塊發布 BEGIN：宣告 version/signature/mandatory/totalLen/sha256。 */
    private void handlePublishBegin(SSLSocket socket, Protocol.Frame frame, Payload req,
                                    String admin) throws Exception {
        String version = req.getString(F_VERSION);
        String signature = req.getString(F_SIGNATURE);
        boolean mandatory = Boolean.TRUE.equals(req.getBool(F_MANDATORY));
        long totalLen = req.getLongOr(Operations.F_TOTAL_LEN, -1);
        String sha256 = req.getString(Operations.F_SHA256);
        if (version == null || signature == null || sha256 == null) {
            replyError(socket, frame.requestId(), Protocol.ERR_BUSINESS, "分塊發布欄位不完整");
            return;
        }
        if (totalLen < 0 || totalLen > MAX_RELEASE_PACKAGE_BYTES) {
            replyError(socket, frame.requestId(), Protocol.ERR_BUSINESS,
                    "更新包總長不合法（上限 64 MiB）: " + totalLen);
            return;
        }
        if (mandatory && !Boolean.TRUE.equals(req.getBool(Protocol.F_CONFIRM))) {
            replyError(socket, frame.requestId(), Protocol.ERR_BUSINESS,
                    "強制升級（mandatory）發布為敏感操作，須二次確認（confirm=true）後再送出");
            return;
        }
        purgeExpiredReleaseUploads();
        String uploadId = java.util.UUID.randomUUID().toString();
        releaseUploads.put(uploadId, new ReleaseUpload(admin, version, signature,
                mandatory, totalLen, sha256));
        reply(socket, Protocol.MSG_RESPONSE, frame.requestId(),
                Payload.create().putString(Operations.F_UPLOAD_ID, uploadId));
    }

    /** 分塊發布 CHUNK：序號＋bytes（單塊 ≤256KiB），序號重複拒絕。 */
    private void handlePublishChunk(SSLSocket socket, Protocol.Frame frame, Payload req,
                                    String admin) throws Exception {
        ReleaseUpload up = requireReleaseUpload(req, admin);
        if (up == null) {
            replyError(socket, frame.requestId(), Protocol.ERR_BUSINESS,
                    "分塊發布工作不存在或不屬於此管理員 session");
            return;
        }
        byte[] data = req.getBytes(Operations.F_CHUNK_DATA);
        long seq = req.getLongOr(Operations.F_CHUNK_SEQ, -1);
        if (data == null || data.length > RELEASE_CHUNK_BYTES || seq < 0) {
            replyError(socket, frame.requestId(), Protocol.ERR_BUSINESS, "分塊序號或大小不合法");
            return;
        }
        synchronized (up) {
            if (up.chunks.putIfAbsent(seq, data) != null) {
                replyError(socket, frame.requestId(), Protocol.ERR_BUSINESS,
                        "分塊序號重複: " + seq);
                return;
            }
            up.received += data.length;
            if (up.received > up.totalLen) {
                releaseUploads.values().remove(up);
                replyError(socket, frame.requestId(), Protocol.ERR_BUSINESS,
                        "分塊上傳超過宣告總長，廢棄本次發布");
                return;
            }
        }
        reply(socket, Protocol.MSG_RESPONSE, frame.requestId(),
                Payload.create().putLong(Operations.F_TOTAL_LEN, up.received));
    }

    /** 分塊發布 END：組裝驗總長/雜湊/Ed25519 簽章後寫 sys_releases。 */
    private void handlePublishEnd(SSLSocket socket, Protocol.Frame frame, Payload req,
                                  Connection c, String admin) throws Exception {
        ReleaseUpload up = requireReleaseUpload(req, admin);
        if (up == null) {
            replyError(socket, frame.requestId(), Protocol.ERR_BUSINESS,
                    "分塊發布工作不存在或不屬於此管理員 session");
            return;
        }
        releaseUploads.values().remove(up);
        byte[] pkg;
        synchronized (up) {
            if (up.received != up.totalLen) {
                replyError(socket, frame.requestId(), Protocol.ERR_BUSINESS,
                        "分塊上傳不完整: " + up.received + "/" + up.totalLen);
                return;
            }
            pkg = new byte[(int) up.totalLen];
            int pos = 0;
            long expectedSeq = 0;
            for (var e : up.chunks.entrySet()) {
                if (e.getKey() != expectedSeq++) {
                    replyError(socket, frame.requestId(), Protocol.ERR_BUSINESS,
                            "分塊序號不連續，廢棄本次發布");
                    return;
                }
                System.arraycopy(e.getValue(), 0, pkg, pos, e.getValue().length);
                pos += e.getValue().length;
            }
        }
        if (!up.sha256.equalsIgnoreCase(UpdateManager.sha256Hex(pkg))) {
            replyError(socket, frame.requestId(), Protocol.ERR_BUSINESS,
                    "更新包雜湊不符，廢棄本次發布");
            return;
        }
        storeRelease(socket, frame, c, up.version, pkg, up.signature, up.mandatory);
    }

    /** 分塊發布暫存 TTL（Batch AS 健檢 P2）：預設 30 分鐘，寫入前／存取時清理。 */
    static Duration releaseUploadTtl() {
        return Duration.ofMillis(Long.getLong("ledger.releaseUpload.ttlMillis", 30L * 60 * 1000));
    }

    private static boolean isExpired(ReleaseUpload up) {
        return Instant.now().isAfter(up.createdAt.plus(releaseUploadTtl()));
    }

    void purgeExpiredReleaseUploads() {
        releaseUploads.values().removeIf(SystemServer::isExpired);
    }

    private ReleaseUpload requireReleaseUpload(Payload req, String admin) {
        purgeExpiredReleaseUploads();
        String uploadId = req.getString(Operations.F_UPLOAD_ID);
        ReleaseUpload up = uploadId == null ? null : releaseUploads.get(uploadId);
        if (up != null && isExpired(up)) {
            releaseUploads.remove(uploadId, up);
            up = null;
        }
        if (up == null && uploadId == null) {
            // 相容未帶 uploadId 的呼叫端：該管理員僅一個進行中工作時採用之
            for (ReleaseUpload candidate : releaseUploads.values()) {
                if (candidate.admin != null && candidate.admin.equals(admin)) {
                    if (up != null) return null;
                    up = candidate;
                }
            }
        }
        return up != null && up.admin != null && up.admin.equals(admin) ? up : null;
    }

    /** 驗 Ed25519 簽章後寫入 sys_releases（單包與分塊共用）。 */
    private void storeRelease(SSLSocket socket, Protocol.Frame frame, Connection c,
                              String version, byte[] pkg, String signature, boolean mandatory)
            throws Exception {
        if (!UpdateManager.verify(releasePublicKey, version, pkg, signature)) {
            replyError(socket, frame.requestId(), Protocol.ERR_FORBIDDEN,
                    "更新包簽章驗證失敗，拒絕發布");
            return;
        }
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO sys_releases (version, sha256, signature, mandatory, package, published_at) "
                        + "VALUES (?,?,?,?,?,?) ON CONFLICT(version) DO UPDATE SET sha256=excluded.sha256, "
                        + "signature=excluded.signature, mandatory=excluded.mandatory, "
                        + "package=excluded.package, published_at=excluded.published_at")) {
            ps.setString(1, version);
            ps.setString(2, UpdateManager.sha256Hex(pkg));
            ps.setString(3, signature);
            ps.setInt(4, mandatory ? 1 : 0);
            ps.setBytes(5, pkg);
            ps.setString(6, Instant.now().toString());
            ps.executeUpdate();
        }
        reply(socket, Protocol.MSG_RESPONSE, frame.requestId(), Payload.create());
    }

    private static String hashToken(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void reply(SSLSocket socket, int msgType, int requestId, Payload payload)
            throws IOException {
        synchronized (socket) {
            Protocol.writeFrame(socket.getOutputStream(), msgType, requestId, payload.encode());
        }
    }

    private static void replyError(SSLSocket socket, int requestId, int code, String message)
            throws IOException {
        reply(socket, Protocol.MSG_ERROR, requestId, Payload.create()
                .putLong(Protocol.F_ERROR_CODE, code)
                .putString(Protocol.F_MESSAGE, message));
    }

    /** 節點清單（後台管理介面與測試用，唯讀）。 */
    public List<String> nodeLines() throws Exception {
        List<String> out = new ArrayList<>();
        synchronized (dbLock) {
            try (Connection c = open(); Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT tenant_id, version, last_heartbeat FROM sys_nodes ORDER BY tenant_id")) {
                while (rs.next()) {
                    out.add(rs.getString(1) + "|" + rs.getString(2) + "|" + rs.getString(3));
                }
            }
        }
        return out;
    }
}
