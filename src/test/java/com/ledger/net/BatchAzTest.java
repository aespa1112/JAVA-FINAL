package com.ledger.net;

import com.ledger.DeploymentUnit;
import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.exception.BusinessException;
import com.ledger.model.OperatorRole;
import com.ledger.service.AuthService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Batch AZ：五部署單元拆分（系統server／系統後台／客戶伺服器／
 * 客戶伺服器後台／工作站）——單元分派、系統server 入口 helper、
 * 客戶伺服器後台操作（436-438）角色強制與系統連結心跳快取。
 */
public class BatchAzTest {

    private static final String TEST_DB_PATH = "data/test_batch_az.db";
    private static final String SYS_DB = "data/test_az_system.db";
    private static final Path KEYSTORE = Paths.get("data/test_az_keystore.p12");
    private static final char[] KS_PW = "az-test-password".toCharArray();

    private CustomerServer server;
    private SystemServer systemServer;
    private int port;
    private String fingerprint;

    @BeforeEach
    void setUp() throws Exception {
        DbManager.closeCurrent();
        for (String suffix : new String[]{"", "-wal", "-shm"}) {
            Files.deleteIfExists(Paths.get(TEST_DB_PATH + suffix));
        }
        Files.deleteIfExists(Paths.get(SYS_DB));
        Files.deleteIfExists(KEYSTORE);
        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);

        AuthService auth = new AuthService();
        ensureUser(auth, "az_maker", "AzMaker123", OperatorRole.MAKER);
        ensureUser(auth, "az_checker", "AzChecker123", OperatorRole.CHECKER);
        SessionContext.clear();

        TlsSupport.ensureSelfSignedKeyStore(KEYSTORE, KS_PW);
        fingerprint = TlsSupport.keyStoreFingerprint(KEYSTORE, KS_PW);
        server = new CustomerServer(TlsSupport.serverContext(KEYSTORE, KS_PW), TEST_DB_PATH);
        server.setCertFingerprint(fingerprint);
        port = server.start(0);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.close();
        if (systemServer != null) systemServer.close();
        SessionContext.clear();
    }

    private static void ensureUser(AuthService auth, String user, String pw, OperatorRole role) {
        try {
            auth.createUser(user, pw, user + " (AZ 測試)", role, "admin");
        } catch (BusinessException e) {
            auth.resetPassword(user, pw, "admin");
            auth.setEnabled(user, true, "admin");
        }
    }

    private WorkstationClient login(String user, String pw) throws Exception {
        WorkstationClient c = WorkstationClient.connect("::1", port,
                fp -> fp.equals(fingerprint));
        c.login(user, pw);
        return c;
    }

    @Test
    @DisplayName("AZ01: 五部署單元解析與入口類別／wrapper 存在")
    void az01_deploymentUnits() throws Exception {
        assertEquals(DeploymentUnit.SYSTEM_SERVER,
                DeploymentUnit.fromId("system-server").orElseThrow());
        assertEquals(DeploymentUnit.SYSTEM_ADMIN,
                DeploymentUnit.fromId("SYSTEM_ADMIN").orElseThrow());
        assertEquals(DeploymentUnit.CUSTOMER_SERVER,
                DeploymentUnit.fromId("customer-server").orElseThrow());
        assertEquals(DeploymentUnit.CUSTOMER_ADMIN,
                DeploymentUnit.fromId("customer-admin").orElseThrow());
        assertEquals(DeploymentUnit.WORKSTATION,
                DeploymentUnit.fromId("workstation").orElseThrow());
        assertTrue(DeploymentUnit.fromId("unknown").isEmpty());
        assertTrue(DeploymentUnit.fromId(null).isEmpty());
        for (DeploymentUnit unit : DeploymentUnit.values()) {
            Class<?> mainClass = Class.forName(unit.mainClassName());
            assertNotNull(mainClass.getMethod("main", String[].class),
                    unit.id() + " 入口須有 main");
        }
        for (String wrapper : new String[]{"SystemServerLauncher", "SystemAdminLauncher",
                "CustomerServerLauncher", "CustomerAdminLauncher", "WorkstationLauncher"}) {
            Class<?> cls = Class.forName("com.ledger.launch." + wrapper);
            assertNotNull(cls.getMethod("main", String[].class), wrapper);
        }
    }

    @Test
    @DisplayName("AZ02: 系統server 公鑰解析／金鑰產生與客戶伺服器系統連結設定解析")
    void az02_mainHelpers() throws Exception {
        String[] pair = SystemServerMain.generateReleaseKeyPairBase64();
        var publicKey = SystemServerMain.parseReleasePublicKey(pair[0]);
        var privateKey = UpdateManager.privateKeyFromBase64(pair[1]);
        byte[] pkg = "az 更新包".getBytes(StandardCharsets.UTF_8);
        String signature = UpdateManager.sign(privateKey, "1.1.0", pkg);
        assertTrue(UpdateManager.verify(publicKey, "1.1.0", pkg, signature));
        assertThrows(IllegalArgumentException.class,
                () -> SystemServerMain.parseReleasePublicKey(null));
        assertThrows(IllegalArgumentException.class,
                () -> SystemServerMain.parseReleasePublicKey("not-base64!!"));

        assertNull(CustomerServerMain.systemLinkConfig(null, null, "t", "tok", null,
                fp -> true));
        assertNull(CustomerServerMain.systemLinkConfig("::1", null, "t", null, null,
                fp -> true));
        var config = CustomerServerMain.systemLinkConfig("::1", null, "tenant-a",
                "node-token-a", null, fp -> true);
        assertNotNull(config);
        assertEquals(8444, config.port());
        assertEquals("1.0.0", config.currentVersion());
    }

    @Test
    @DisplayName("AZ03: 客戶伺服器後台操作 436-438（CHECKER 可讀、MAKER 拒絕、未設定連結）")
    void az03_customerAdminOps() throws Exception {
        try (WorkstationClient maker = login("az_maker", "AzMaker123")) {
            WorkstationClient.RemoteException ex = assertThrows(
                    WorkstationClient.RemoteException.class, () ->
                            maker.request(Protocol.MSG_SERVER_INFO, Payload.create()));
            assertEquals(Protocol.ERR_FORBIDDEN, ex.errorCode);
            assertThrows(WorkstationClient.RemoteException.class, () ->
                    maker.request(Protocol.MSG_BACKUP_STATUS, Payload.create()));
            assertThrows(WorkstationClient.RemoteException.class, () ->
                    maker.request(Protocol.MSG_SYSTEM_LINK_STATUS, Payload.create()));
        }
        try (WorkstationClient checker = login("az_checker", "AzChecker123")) {
            Payload info = checker.request(Protocol.MSG_SERVER_INFO, Payload.create());
            assertEquals(port, info.getLongOr(Operations.F_PORT, -1));
            assertEquals(fingerprint, info.getString(Operations.F_FINGERPRINT));
            assertEquals("test_batch_az.db", info.getString(Operations.F_DB_NAME));
            assertTrue(info.getLongOr(Operations.F_SESSION_COUNT, 0) >= 1);
            assertNotNull(info.getString(Operations.F_BIND_ADDRESS));
            assertNotNull(info.getString(Operations.F_STARTED_AT));

            Payload backup = checker.request(Protocol.MSG_BACKUP_STATUS, Payload.create());
            assertNotNull(backup.getBool(Operations.F_ENABLED));
            assertTrue(backup.getLongOr(Operations.F_AMOUNT_MINOR, 0) >= 1);

            Payload link = checker.request(Protocol.MSG_SYSTEM_LINK_STATUS, Payload.create());
            assertEquals(Boolean.FALSE, link.getBool(Operations.F_CONFIGURED));
        }
    }

    @Test
    @DisplayName("AZ04: 系統連結心跳快取（真系統server、租戶狀態回後台、token 不回傳）")
    void az04_systemLinkStatus() throws Exception {
        KeyPair signingKeys = UpdateManager.generateSigningKeyPair();
        systemServer = new SystemServer(TlsSupport.serverContext(KEYSTORE, KS_PW), SYS_DB,
                signingKeys.getPublic(), "sysadmin", "SysAdmin123");
        int systemPort = systemServer.start(0);
        try (WorkstationClient sysAdmin = WorkstationClient.connect("::1", systemPort,
                fp -> fp.equals(fingerprint))) {
            sysAdmin.login("sysadmin", "SysAdmin123");
            sysAdmin.request(Protocol.MSG_TENANT_SET_STATUS, Payload.create()
                    .putString(SystemServer.F_TENANT_ID, "tenant-a")
                    .putString(SystemServer.F_TENANT_STATUS, "ACTIVE")
                    .putString(SystemServer.F_NODE_TOKEN, "node-token-a"));
        }
        server.configureSystemLink(new CustomerServer.SystemLinkConfig(
                "::1", systemPort, "tenant-a", "node-token-a", "1.0.0",
                fp -> fp.equals(fingerprint)));
        CustomerServer.SystemLinkStatus status = server.refreshSystemLinkStatus();
        assertTrue(status.configured());
        assertEquals("ACTIVE", status.tenantStatus());
        assertNotNull(status.lastHeartbeatAt());
        assertNull(status.lastError());

        try (WorkstationClient admin = login("admin", "admin123")) {
            Payload link = admin.request(Protocol.MSG_SYSTEM_LINK_STATUS, Payload.create());
            assertEquals(Boolean.TRUE, link.getBool(Operations.F_CONFIGURED));
            assertEquals("tenant-a", link.getString(Operations.F_TENANT_LOCAL_ID));
            assertEquals("ACTIVE", link.getString(SystemServer.F_TENANT_STATUS));
            assertEquals("1.0.0", link.getString(SystemServer.F_VERSION));
            // 節點 token 不得回傳後台
            assertNull(link.getString(SystemServer.F_NODE_TOKEN));
        }
    }
}
