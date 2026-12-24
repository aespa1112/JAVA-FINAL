package com.ledger;

import com.ledger.net.Payload;
import com.ledger.net.Protocol;
import com.ledger.net.SystemLink;
import com.ledger.net.SystemServer;
import com.ledger.net.TlsSupport;
import com.ledger.net.UpdateManager;
import com.ledger.net.WorkstationClient;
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
 * Batch AN：系統伺服器（租戶狀態／更新發布簽章驗證／節點心跳）與
 * 更新套用（更新前備份、簽章失敗拒絕、rollback）。
 */
public class BatchAnTest {

    private static final Path KEYSTORE = Paths.get("data/test_an_keystore.p12");
    private static final String SYS_DB = "data/test_system_server.db";
    private static final char[] KS_PW = "an-test-password".toCharArray();

    private SystemServer server;
    private int port;
    private String fingerprint;
    private KeyPair signingKeys;

    @BeforeEach
    void setUp() throws Exception {
        Files.deleteIfExists(KEYSTORE);
        Files.deleteIfExists(Paths.get(SYS_DB));
        signingKeys = UpdateManager.generateSigningKeyPair();
        TlsSupport.ensureSelfSignedKeyStore(KEYSTORE, KS_PW);
        fingerprint = TlsSupport.keyStoreFingerprint(KEYSTORE, KS_PW);
        server = new SystemServer(TlsSupport.serverContext(KEYSTORE, KS_PW), SYS_DB,
                signingKeys.getPublic(), "sysadmin", "SysAdmin123");
        port = server.start(0);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.close();
    }

    private WorkstationClient adminClient() throws Exception {
        WorkstationClient c = WorkstationClient.connect("::1", port,
                fp -> fp.equals(fingerprint));
        c.login("sysadmin", "SysAdmin123");
        return c;
    }

    @Test
    @DisplayName("AN01: 租戶狀態管理＋節點心跳回報版本；未登入後台操作拒絕")
    void an01_tenantAndHeartbeat() throws Exception {
        try (WorkstationClient anon = WorkstationClient.connect("::1", port,
                fp -> fp.equals(fingerprint))) {
            WorkstationClient.RemoteException ex = assertThrows(
                    WorkstationClient.RemoteException.class, () ->
                            anon.request(Protocol.MSG_TENANT_LIST, Payload.create()));
            assertEquals(Protocol.ERR_UNAUTHENTICATED, ex.errorCode);
        }
        try (WorkstationClient admin = adminClient();
             SystemLink link = SystemLink.connect("::1", port, fp -> fp.equals(fingerprint))) {
            // Batch AV 第 4 項：管理員核發節點 token（僅存雜湊）
            admin.request(Protocol.MSG_TENANT_SET_STATUS, Payload.create()
                    .putString(SystemServer.F_TENANT_ID, "tenant-a")
                    .putString(SystemServer.F_TENANT_STATUS, "ACTIVE")
                    .putString(SystemServer.F_NODE_TOKEN, "node-token-a"));
            link.withNodeCredentials("tenant-a", "node-token-a");
            Payload hb = link.heartbeat("tenant-a", "1.0.0");
            assertEquals("ACTIVE", hb.getString(SystemServer.F_TENANT_STATUS));

            Payload nodes = admin.request(Protocol.MSG_NODE_LIST, Payload.create());
            assertTrue(nodes.getStrings(SystemServer.F_NODE_LINE).stream()
                    .anyMatch(l -> l.startsWith("tenant-a|1.0.0|")));

            // AO 批 §9 預設 (e)：停用租戶須二次確認 confirm=true
            admin.request(Protocol.MSG_TENANT_SET_STATUS, Payload.create()
                    .putString(SystemServer.F_TENANT_ID, "tenant-a")
                    .putString(SystemServer.F_TENANT_STATUS, "DISABLED")
                    .putBool(Protocol.F_CONFIRM, true));
            assertEquals("DISABLED",
                    link.heartbeat("tenant-a", "1.0.0").getString(SystemServer.F_TENANT_STATUS));
        }
    }

    @Test
    @DisplayName("AN02: 更新發布簽章驗證（偽簽拒絕）→檢查→下載→套用（備份）→rollback")
    void an02_updatePublishAndApply() throws Exception {
        byte[] pkg = "JAVA-FINAL 1.1.0 更新包內容".repeat(1000).getBytes(StandardCharsets.UTF_8);
        String signature = UpdateManager.sign(signingKeys.getPrivate(), "1.1.0", pkg);
        try (WorkstationClient admin = adminClient();
             SystemLink link = SystemLink.connect("::1", port, fp -> fp.equals(fingerprint))) {
            // 偽簽發布應拒絕
            assertThrows(WorkstationClient.RemoteException.class, () ->
                    admin.request(Protocol.MSG_RELEASE_PUBLISH, Payload.create()
                            .putString(SystemServer.F_VERSION, "9.9.9")
                            .putString(SystemServer.F_SIGNATURE,
                                    UpdateManager.sign(signingKeys.getPrivate(), "1.1.0", pkg))
                            .putBytes(com.ledger.net.Operations.F_CHUNK_DATA, pkg)));

            admin.request(Protocol.MSG_RELEASE_PUBLISH, Payload.create()
                    .putString(SystemServer.F_VERSION, "1.1.0")
                    .putString(SystemServer.F_SIGNATURE, signature)
                    .putBool(SystemServer.F_MANDATORY, false)
                    .putBytes(com.ledger.net.Operations.F_CHUNK_DATA, pkg));

            // Batch AV 第 4 項：節點 token 核發後才可檢查／下載更新
            admin.request(Protocol.MSG_TENANT_SET_STATUS, Payload.create()
                    .putString(SystemServer.F_TENANT_ID, "tenant-a")
                    .putString(SystemServer.F_TENANT_STATUS, "ACTIVE")
                    .putString(SystemServer.F_NODE_TOKEN, "node-token-a"));
            link.withNodeCredentials("tenant-a", "node-token-a");
            Path dir = Files.createTempDirectory("an-update-");
            Path target = dir.resolve("app.jar");
            Path versionFile = dir.resolve("version.txt");
            Files.writeString(target, "舊版內容");
            Files.writeString(versionFile, "1.0.0");

            String applied = link.checkAndApplyUpdate("tenant-a", "1.0.0",
                    target, versionFile, signingKeys.getPublic());
            assertEquals("1.1.0", applied);
            assertArrayEquals(pkg, Files.readAllBytes(target));
            assertEquals("1.1.0", Files.readString(versionFile).trim());
            Path backup = dir.resolve("app.jar.bak-1.0.0");
            assertTrue(Files.exists(backup), "更新前備份應存在");

            UpdateManager.rollback(target, versionFile, backup, "1.0.0");
            assertEquals("舊版內容", Files.readString(target));
            assertEquals("1.0.0", Files.readString(versionFile).trim());

            // 已是最新版不再套用
            assertNull(link.checkAndApplyUpdate("tenant-a", "1.1.0",
                    target, versionFile, signingKeys.getPublic()));
        }
    }

    @Test
    @DisplayName("AN03: 簽章／雜湊不符套用拒絕且原檔不變；版本比較")
    void an03_applyRejectsTampered() throws Exception {
        Path dir = Files.createTempDirectory("an-tamper-");
        Path target = dir.resolve("app.jar");
        Path versionFile = dir.resolve("version.txt");
        Files.writeString(target, "原版");
        Files.writeString(versionFile, "1.0.0");
        byte[] pkg = "竄改包".getBytes(StandardCharsets.UTF_8);
        var release = new UpdateManager.ReleaseInfo("2.0.0",
                UpdateManager.sha256Hex(pkg), "AAAA", false);
        assertThrows(java.io.IOException.class, () ->
                UpdateManager.applyUpdate(target, versionFile, release, pkg,
                        signingKeys.getPublic()));
        assertEquals("原版", Files.readString(target));

        assertTrue(UpdateManager.compareVersions("1.10.0", "1.9.9") > 0);
        assertEquals(0, UpdateManager.compareVersions("1.0", "1.0.0"));
        assertTrue(UpdateManager.compareVersions("0.9", "1.0") < 0);
    }
}
