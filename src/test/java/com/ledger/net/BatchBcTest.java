package com.ledger.net;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Batch BC：CI package job 攔截 customer-server jar 漏入 javafx/**
 * （桌面版 shade 先執行取代主 artifact，黑名單 filter 未排除
 * JavaFX 類別與原生庫）。靜態檢查 pom 修正存在。
 */
public class BatchBcTest {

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
    @DisplayName("BC01: customer-server shade 明排除 JavaFX 類別與原生庫（靜態檢查）")
    void bc01_customerServerExcludesJavafx() throws Exception {
        Path pom = repoFile("pom.xml");
        assertNotNull(pom, "pom.xml 應存在");
        String pomText = Files.readString(pom);
        int start = pomText.indexOf("<id>shade-customer-server</id>");
        assertTrue(start >= 0, "缺少 shade-customer-server");
        int end = pomText.indexOf("<id>shade-customer-admin</id>", start);
        assertTrue(end > start, "shade-customer-server 區段異常");
        String section = pomText.substring(start, end);
        assertTrue(section.contains("<exclude>javafx/**</exclude>"),
                "customer-server filter 應排除 javafx/**");
        assertTrue(section.contains("<exclude>com/sun/javafx/**</exclude>"),
                "customer-server filter 應排除 com/sun/javafx/**");
        assertTrue(section.contains("<exclude>lib*.so</exclude>"),
                "customer-server filter 應排除 JavaFX 原生庫");
        assertTrue(section.contains("<exclude>org.openjfx:*:*:*</exclude>"),
                "customer-server artifactSet 應排除含 classifier 的 JavaFX 相依");
    }
}
