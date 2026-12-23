package com.ledger;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.controller.system.SystemTabController;
import com.ledger.exception.BusinessException;
import com.ledger.model.Voucher;
import com.ledger.service.FixedAssetService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Q 批：固定資產取得／處分／報廢 UI 入口（系統設定分頁）接線與角色強制。
 *
 * <p>JavaFX 視覺啟動未驗證（桌面環境）；本測試以靜態方式確認
 * system-tab.fxml 含取得／處分／報廢欄位與 handler、controller 有對應
 * 方法，並以 UI 實際呼叫的服務層路徑驗證職責分離：三者皆建立草稿，
 * 制單人僅 MAKER（經 VoucherService.createDraft 白名單強制），
 * CHECKER 操作一律拒絕且不留資產主檔／狀態變更。金額欄位以元輸入、
 * 轉分（minor units）。</p>
 */
public class FixedAssetLifecycleUiTest {

    private static final String TEST_DB_PATH = "data/test_fixed_asset_lifecycle_ui.db";

    private FixedAssetService fixedAssetService;

    @BeforeEach
    void setUp() throws Exception {
        DbManager.closeCurrent();
        Files.deleteIfExists(Paths.get(TEST_DB_PATH));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-wal"));
        Files.deleteIfExists(Paths.get(TEST_DB_PATH + "-shm"));
        SessionContext.clear();
        System.setProperty("ledger.test", "true");
        SessionContext.enableTestIdentityProvider("Amy");
        DbManager.switchDatabase(TEST_DB_PATH);
        fixedAssetService = new FixedAssetService();
    }

    @AfterEach
    void tearDown() {
        SessionContext.clear();
        DbManager.closeCurrent();
    }

    @Test
    @DisplayName("Q01: system-tab.fxml 含取得／處分／報廢欄位與 handler，controller 有對應方法")
    void testQ01_LifecycleUiWiring() throws Exception {
        String fxml;
        try (InputStream in = getClass().getResourceAsStream("/fxml/system-tab.fxml")) {
            assertNotNull(in, "classpath 應有 /fxml/system-tab.fxml");
            fxml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        for (String fxId : new String[]{
                "assetAcquireCodeField", "assetAcquireNameField", "assetAcquireAccountField",
                "assetAcquireCostField", "assetAcquireSalvageField", "assetAcquireLifeField",
                "assetAcquireAccDepField", "assetAcquireDepExpenseField",
                "assetAcquirePaymentField", "assetAcquireDatePicker",
                "assetAcquireMethodCombo", "assetAcquireEstimatedTotalField",
                "acquireAssetButton", "assetRemoveCodeField", "assetRemoveDatePicker",
                "assetDisposeProceedsField", "assetDisposeProceedsAccountField",
                "disposeAssetButton", "retireAssetButton", "assetLifecycleHint"}) {
            assertTrue(fxml.contains("fx:id=\"" + fxId + "\""),
                    "system-tab.fxml 應含 fx:id=" + fxId);
        }
        for (String handler : new String[]{"onAcquireAsset", "onDisposeAsset", "onRetireAsset"}) {
            assertTrue(fxml.contains("onAction=\"#" + handler + "\""),
                    "system-tab.fxml 應含 handler #" + handler);
            assertNotNull(SystemTabController.class.getMethod(handler),
                    "SystemTabController 應有 public 方法 " + handler);
        }
        // AJ 批斷言變更（揭露）：處分／報廢建立草稿即標記狀態，
        // 草稿作廢改為回復 ACTIVE，UI 須明示新行為（原「不會回復」敘述移除）
        assertTrue(fxml.contains("草稿日後作廢將回復資產狀態為 ACTIVE"),
                "UI 應明示處分／報廢草稿作廢回復 ACTIVE（AJ 批）");
        assertFalse(fxml.contains("作廢不會回復"),
                "UI 不得再宣稱作廢不回復（AJ 批已改為回復）");
    }

    @Test
    @DisplayName("Q02: 金額欄位以元輸入轉分（minor units），空白為未填")
    void testQ02_ParseMoneyMinor() {
        assertEquals(12_000_000L, SystemTabController.parseMoneyMinorOrNull("120000"));
        assertEquals(123_456L, SystemTabController.parseMoneyMinorOrNull("1,234.56"));
        assertEquals(0L, SystemTabController.parseMoneyMinorOrNull("0"));
        assertNull(SystemTabController.parseMoneyMinorOrNull(""));
        assertNull(SystemTabController.parseMoneyMinorOrNull("  "));
        assertNull(SystemTabController.parseMoneyMinorOrNull(null));
        assertThrows(NumberFormatException.class,
                () -> SystemTabController.parseMoneyMinorOrNull("abc"));
    }

    @Test
    @DisplayName("Q03: 取得／處分／報廢僅 MAKER 制單，CHECKER 拒絕且不留主檔／狀態變更")
    void testQ03_LifecycleMakerOnly() {
        // CHECKER（Bob）取得：拒絕，且不留資產主檔
        assertThrows(BusinessException.class, () -> fixedAssetService.acquireAsset(
                "FA-Q01", "辦公電腦", "1401", 12_000_000L, 0L, 60,
                "1511", "5208", "2026-01-01", "1101", "Bob", "STRAIGHT_LINE", null));
        assertTrue(fixedAssetService.findByCode("FA-Q01").isEmpty(),
                "CHECKER 取得被拒後不應留資產主檔");

        // MAKER（Amy）取得：建立草稿並登記主檔
        Voucher acquireDraft = fixedAssetService.acquireAsset(
                "FA-Q01", "辦公電腦", "1401", 12_000_000L, 0L, 60,
                "1511", "5208", "2026-01-01", "1101", "Amy", "STRAIGHT_LINE", null);
        assertEquals("DRAFT", acquireDraft.status());
        assertEquals("ACTIVE", fixedAssetService.findByCode("FA-Q01").orElseThrow().status());

        // CHECKER 處分／報廢：拒絕，狀態維持 ACTIVE
        assertThrows(BusinessException.class, () -> fixedAssetService.disposeAsset(
                "FA-Q01", "2026-06-01", 1_000_000L, "1101", "Bob"));
        assertThrows(BusinessException.class, () -> fixedAssetService.retireAsset(
                "FA-Q01", "2026-06-01", "Bob"));
        assertEquals("ACTIVE", fixedAssetService.findByCode("FA-Q01").orElseThrow().status(),
                "CHECKER 處分／報廢被拒後狀態應維持 ACTIVE");

        // MAKER 處分：建立草稿並標記 DISPOSED
        Voucher disposeDraft = fixedAssetService.disposeAsset(
                "FA-Q01", "2026-06-01", 1_000_000L, "1101", "Amy");
        assertEquals("DRAFT", disposeDraft.status());
        assertEquals("DISPOSED", fixedAssetService.findByCode("FA-Q01").orElseThrow().status());

        // MAKER 報廢另一資產：建立草稿並標記 RETIRED
        fixedAssetService.acquireAsset(
                "FA-Q02", "舊設備", "1401", 600_000L, 0L, 60,
                "1511", "5208", "2026-01-01", "1101", "Amy", "STRAIGHT_LINE", null);
        Voucher retireDraft = fixedAssetService.retireAsset("FA-Q02", "2026-06-01", "Amy");
        assertEquals("DRAFT", retireDraft.status());
        assertEquals("RETIRED", fixedAssetService.findByCode("FA-Q02").orElseThrow().status());
    }
}
