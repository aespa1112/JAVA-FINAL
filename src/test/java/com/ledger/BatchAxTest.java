package com.ledger;

import static org.junit.jupiter.api.Assertions.*;

import com.ledger.net.UpdateManager;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import org.junit.jupiter.api.Test;

/** Batch AX：更新 staging＋bootstrapper＋啟動套用。 */
class BatchAxTest {

    @Test
    void ax01StageAndApplyPending() throws Exception {
        KeyPair keys = UpdateManager.generateSigningKeyPair();
        Path dir = Files.createTempDirectory("ax-update-");
        Path target = dir.resolve("app.jar");
        Path versionFile = dir.resolve("version.txt");
        Files.writeString(target, "舊版");
        Files.writeString(versionFile, "1.0.0");
        byte[] pkg = "新版內容".getBytes(StandardCharsets.UTF_8);
        var release = new UpdateManager.ReleaseInfo("1.1.0",
                UpdateManager.sha256Hex(pkg),
                UpdateManager.sign(keys.getPrivate(), "1.1.0", pkg), false);

        Path script = UpdateManager.stageUpdate(target, versionFile, release, pkg, keys.getPublic());
        assertTrue(Files.exists(script), "bootstrapper 腳本應產生");
        assertTrue(Files.exists(UpdateManager.stagingFile(target)));
        assertEquals("舊版", Files.readString(target), "staging 不應立即覆蓋執行中檔案");
        assertTrue(Files.exists(dir.resolve("app.jar.bak-1.0.0")), "更新前備份");

        assertTrue(UpdateManager.applyPendingUpdate(target, versionFile));
        assertArrayEquals(pkg, Files.readAllBytes(target));
        assertEquals("1.1.0", Files.readString(versionFile).trim());
        assertFalse(Files.exists(UpdateManager.pendingMarker(target)));
        assertFalse(UpdateManager.applyPendingUpdate(target, versionFile), "無標記不做事");
    }

    @Test
    void ax02StageRejectsBadSignature() throws Exception {
        KeyPair keys = UpdateManager.generateSigningKeyPair();
        Path dir = Files.createTempDirectory("ax-update-bad-");
        Path target = dir.resolve("app.jar");
        Path versionFile = dir.resolve("version.txt");
        Files.writeString(target, "舊版");
        Files.writeString(versionFile, "1.0.0");
        byte[] pkg = "新版".getBytes(StandardCharsets.UTF_8);
        var release = new UpdateManager.ReleaseInfo("1.1.0",
                UpdateManager.sha256Hex(pkg),
                UpdateManager.sign(keys.getPrivate(), "9.9.9", pkg), false);
        assertThrows(java.io.IOException.class, () ->
                UpdateManager.stageUpdate(target, versionFile, release, pkg, keys.getPublic()));
        assertFalse(Files.exists(UpdateManager.stagingFile(target)));
    }
}
