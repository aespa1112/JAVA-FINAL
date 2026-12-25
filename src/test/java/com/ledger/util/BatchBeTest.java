package com.ledger.util;

import com.ledger.service.VoucherPdfExportService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Batch BE（BA–BD 檢查報告修正）：shade-desktop 移至最後＋CI forbid
 * 補 JavaFX 內部套件、PasswordHasher 迭代數單條件精簡、
 * upload-artifact v7、PDF 簽核列長帳號名截斷。
 * DISABLED 立即拒絕／不可達寬限見 BatchBaTest BA01–BA03。
 */
public class BatchBeTest {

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
    @DisplayName("BE01: shade-desktop 為最後 execution，customer-server 排除 JavaFX 內部套件")
    void be01_shadeOrderAndExcludes() throws Exception {
        Path pom = repoFile("pom.xml");
        assertNotNull(pom);
        String text = Files.readString(pom);
        int desktop = text.indexOf("<id>shade-desktop</id>");
        assertTrue(desktop > 0);
        for (String id : new String[]{"shade-system-server", "shade-system-admin",
                "shade-customer-server", "shade-customer-admin", "shade-workstation"}) {
            int idx = text.indexOf("<id>" + id + "</id>");
            assertTrue(idx > 0 && idx < desktop, id + " 應在 shade-desktop 之前");
        }
        for (String pkg : new String[]{"prism", "glass", "scenario", "marlin"}) {
            assertTrue(text.contains("<exclude>com/sun/" + pkg + "/**</exclude>"),
                    "customer-server 應排除 com/sun/" + pkg);
        }
        Path ci = repoFile(".github/workflows/ci.yml");
        assertNotNull(ci);
        assertTrue(Files.readString(ci)
                        .contains("com/sun/(javafx|prism|glass|scenario|marlin)/"),
                "CI forbid 應涵蓋 JavaFX 內部套件");
    }

    @Test
    @DisplayName("BE02: PasswordHasher 迭代數僅 LEDGER_ENV=TEST 調低，正式 210,000")
    void be02_iterationsPolicy() {
        assertEquals(1_000, PasswordHasher.iterationsForEnv("TEST"));
        assertEquals(1_000, PasswordHasher.iterationsForEnv("test"));
        assertEquals(210_000, PasswordHasher.iterationsForEnv("PRODUCTION"));
        assertEquals(210_000, PasswordHasher.iterationsForEnv("DEMO"));
        assertEquals(210_000, PasswordHasher.iterationsForEnv(null));
        assertEquals(210_000, PasswordHasher.iterationsForEnv(""));
    }

    @Test
    @DisplayName("BE03: windows-visual upload-artifact v7，run-*.sh 存在")
    void be03_workflowAndScripts() throws Exception {
        Path wf = repoFile(".github/workflows/windows-visual.yml");
        assertNotNull(wf);
        String text = Files.readString(wf);
        assertTrue(text.contains("actions/upload-artifact@v7"));
        assertFalse(text.contains("upload-artifact@v4"));
        for (String sh : new String[]{"run-customer-admin.sh", "run-customer-server.sh",
                "run-system-admin.sh", "run-system-server.sh", "run-workstation.sh"}) {
            assertNotNull(repoFile(sh), sh + " 應存在");
        }
    }

    @Test
    @DisplayName("BE04: PDF 簽核列長帳號名截斷至欄寬不重疊")
    void be04_pdfSignerClip() {
        int colW = 511 / 3 - 10; // CONTENT_W/3 - 10，與 drawTotalsAndSignatures 一致
        String line = "制單：visual_maker_with_a_very_long_account_name_0123456789";
        String clipped = VoucherPdfExportService.clip(line, 11, colW);
        assertTrue(VoucherPdfExportService.textWidth(clipped, 11) <= colW,
                "截斷後寬度應不超過欄寬: " + clipped);
        assertTrue(clipped.endsWith("..."));
        String shortLine = "審核：visual_checker";
        assertEquals(shortLine, VoucherPdfExportService.clip(shortLine, 11, colW));
    }
}
