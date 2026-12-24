package com.ledger;

import static org.junit.jupiter.api.Assertions.*;

import com.ledger.net.PinnedFingerprints;
import com.ledger.net.SystemServer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;

/** Batch AV：TOFU 指紋持久化＋節點認證常數。 */
class BatchAvTest {

    @Test
    void av01PinPersistAndMismatch() throws Exception {
        Path dir = Files.createTempDirectory("av-pins-");
        Path file = dir.resolve("sec/pinned_fingerprints.properties");
        PinnedFingerprints pins = new PinnedFingerprints(file);
        assertEquals(PinnedFingerprints.Verdict.UNPINNED, pins.verify("host1", 8443, "AA:BB"));
        pins.pin("host1", 8443, "AA:BB");
        // 新實例（模擬重啟）讀回
        PinnedFingerprints reopened = new PinnedFingerprints(file);
        assertEquals(PinnedFingerprints.Verdict.MATCH, reopened.verify("HOST1", 8443, "aa:bb"));
        assertEquals(PinnedFingerprints.Verdict.MISMATCH, reopened.verify("host1", 8443, "CC:DD"));
        assertEquals(PinnedFingerprints.Verdict.UNPINNED, reopened.verify("host1", 9443, "AA:BB"));
        try {
            assertEquals(PosixFilePermissions.fromString("rw-------"),
                    Files.getPosixFilePermissions(file));
        } catch (UnsupportedOperationException ignored) {
            // 非 POSIX 平台略過權限斷言
        }
    }

    @Test
    void av02PoolAndTimeoutConstants() {
        assertEquals(64, SystemServer.MAX_CONNECTIONS);
        assertTrue(SystemServer.READ_TIMEOUT_MILLIS >= 120_000);
        assertEquals(309, SystemServer.F_NODE_TOKEN);
    }
}
