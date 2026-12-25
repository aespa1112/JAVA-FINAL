package com.ledger.net;

import com.ledger.config.DbManager;
import com.ledger.service.AuthService;
import com.ledger.util.PasswordHasher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Batch BB：五 jar 物理隔離（pom shade filters／CI 禁止套件驗證
 * 靜態檢查、PasswordHasher 抽離後格式相容）與全套測試加速
 * （測試模式 synchronous=OFF、正式 FULL 不變）。
 */
public class BatchBbTest {

    private static Path repoFile(String rel) {
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path cand = dir.resolve(rel);
            if (Files.exists(cand)) return cand;
            Path sibling = dir.resolve("java-final").resolve(rel);
            if (Files.exists(sibling)) return sibling;
        }
        return null;
    }

    @Test
    @DisplayName("BB01: pom shade 物理隔離與 CI 禁止套件驗證（靜態檢查）")
    void bb01_physicalIsolationStatic() throws Exception {
        Path pom = repoFile("pom.xml");
        assertNotNull(pom, "pom.xml 應存在");
        String pomText = Files.readString(pom);
        for (String id : new String[]{"shade-desktop", "shade-system-server", "shade-system-admin",
                "shade-customer-server", "shade-customer-admin", "shade-workstation"}) {
            assertTrue(pomText.contains("<id>" + id + "</id>"), "缺少 " + id);
        }
        assertTrue(pomText.contains("<artifact>com.ledger:accountant-ledger</artifact>"),
                "shade 應以 filters 限制自有類別");
        assertTrue(pomText.contains("<include>com/ledger/net/SystemServer*</include>"),
                "system-server jar 應只納入系統 server 類別");
        assertTrue(pomText.contains("<exclude>org.openjfx:*</exclude>"),
                "headless jar 應排除 JavaFX 相依");
        assertTrue(pomText.contains("<exclude>org.xerial:sqlite-jdbc</exclude>"),
                "用戶端 jar 應排除 SQLite 相依");

        Path ci = repoFile(".github/workflows/ci.yml");
        assertNotNull(ci, "CI workflow 應存在");
        String ciText = Files.readString(ci);
        assertTrue(ciText.contains("forbid \"-workstation\""), "CI 應驗證 workstation 禁止套件");
        assertTrue(ciText.contains("forbid \"-system-server\""), "CI 應驗證 system-server 禁止套件");
        assertTrue(ciText.contains("forbid \"-customer-server\""), "CI 應驗證 customer-server 禁止套件");
    }

    @Test
    @DisplayName("BB02: PasswordHasher 抽離後與 AuthService 格式互通")
    void bb02_passwordHasherCompat() {
        String stored = PasswordHasher.hash("bb-test-password", 1_000);
        assertTrue(stored.startsWith("pbkdf2$1000$"));
        assertTrue(PasswordHasher.verify("bb-test-password", stored));
        assertFalse(PasswordHasher.verify("wrong", stored));
        assertTrue(AuthService.verifyPassword("bb-test-password", stored),
                "AuthService 應能驗證 PasswordHasher 產生的雜湊");
        String viaAuth = AuthService.hashPassword("bb-test-password");
        assertTrue(PasswordHasher.verify("bb-test-password", viaAuth),
                "PasswordHasher 應能驗證 AuthService 產生的雜湊");
        assertTrue(PasswordHasher.verify("plain", "plain"), "舊明文格式相容");
        assertFalse(PasswordHasher.verify("plain", null));
    }

    @Test
    @DisplayName("BB03: 測試模式 synchronous=OFF，正式 FULL 政策不變")
    void bb03_testSynchronousOff() throws Exception {
        assertTrue(DbManager.testSynchronousOff(),
                "LEDGER_ENV=TEST 且 test mode 時應啟用測試加速");
        String path = "data/test_batch_bb.db";
        Files.deleteIfExists(Path.of(path));
        try (Connection conn = DbManager.getForDb(path);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA synchronous")) {
            assertTrue(rs.next());
            assertEquals(0, rs.getInt(1), "測試模式 synchronous 應為 OFF(0)");
        } finally {
            DbManager.closeAllTenants();
            Files.deleteIfExists(Path.of(path));
            Files.deleteIfExists(Path.of(path + "-wal"));
            Files.deleteIfExists(Path.of(path + "-shm"));
        }
    }
}
