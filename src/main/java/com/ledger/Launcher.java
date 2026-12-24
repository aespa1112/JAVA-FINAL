package com.ledger;

import com.ledger.net.UpdateManager;

import java.nio.file.Path;

/**
 * 發行打包入口（Batch AX，優化建議第 6 項）。
 *
 * <p>fat jar（shade）主類別不得繼承 JavaFX Application（模組路徑外
 * 啟動限制），故以本類別為 Manifest Main-Class 轉呼叫 {@link App}。
 * 啟動前先套用待更新 staging（Windows 執行中 jar 被鎖定時，更新先
 * 落 staging 檔，待程式重啟時於此換檔，見 {@link UpdateManager}）。</p>
 */
public final class Launcher {

    private Launcher() {
    }

    public static void main(String[] args) {
        try {
            Path dir = Path.of(System.getProperty("ledger.installDir", "."));
            UpdateManager.applyPendingUpdate(dir.resolve("app.jar"), dir.resolve("version.txt"));
        } catch (Exception e) {
            System.err.println("待更新套用失敗，沿用目前版本: " + e.getMessage());
        }
        App.main(args);
    }
}
