package com.ledger;

import static org.junit.jupiter.api.Assertions.*;

import com.ledger.net.CustomerServerMain;
import com.ledger.service.AuthService;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Batch AU：優化建議第 1/2/8/10 項。
 * CI 檔靜態檢查、bind 位址解析、PBKDF2 正式值釘住與測試加速。
 */
class BatchAuTest {

    @Test
    void au01CiWorkflowExistsWithFullHistory() throws Exception {
        // 測試工作目錄可能是 repo 根或 build-libs/run，向上尋找 repo 根。
        Path ci = null;
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path cand = dir.resolve(".github/workflows/ci.yml");
            if (Files.exists(cand)) { ci = cand; break; }
            Path sibling = dir.resolve("java-final/.github/workflows/ci.yml");
            if (Files.exists(sibling)) { ci = sibling; break; }
        }
        assertNotNull(ci, "CI workflow 應存在");
        String text = Files.readString(ci);
        assertTrue(text.contains("fetch-depth: 0"), "migration 測試需完整 git 歷史");
        assertTrue(text.contains("mvn -B test"));
        assertTrue(text.contains("pull_request"));
    }

    @Test
    void au02BindAddressDefaultsToLoopback() throws Exception {
        Method m = CustomerServerMain.class.getDeclaredMethod(
                "resolveBindAddress", String.class, String.class);
        m.setAccessible(true);
        InetAddress def = (InetAddress) m.invoke(null, null, null);
        assertTrue(def.isLoopbackAddress(), "未設定應 fail-safe 綁 loopback");
        InetAddress cli = (InetAddress) m.invoke(null, "127.0.0.1", "10.0.0.9");
        assertEquals("127.0.0.1", cli.getHostAddress(), "CLI 參數優先於環境變數");
        InetAddress env = (InetAddress) m.invoke(null, " ", "127.0.0.1");
        assertEquals("127.0.0.1", env.getHostAddress());
    }

    @Test
    void au10ProductionPbkdf2IterationsPinned() throws Exception {
        Field f = AuthService.class.getDeclaredField("PBKDF2_ITERATIONS_PRODUCTION");
        f.setAccessible(true);
        assertEquals(210_000, f.getInt(null), "正式 PBKDF2 迭代數不得調低");
    }

    @Test
    void au10TestModeHashUsesReducedIterationsAndVerifies() {
        // 本測試在 LEDGER_ENV=TEST 執行：雜湊應使用測試迭代數且可驗證。
        String stored = AuthService.hashPassword("au-test-password");
        assertTrue(stored.startsWith("pbkdf2$1000$"),
                "測試環境應使用 1000 次迭代加速，實際: " + stored.split("\\$")[1]);
        assertTrue(AuthService.verifyPassword("au-test-password", stored));
        assertFalse(AuthService.verifyPassword("wrong", stored));
    }
}
