package com.ledger;

import com.ledger.net.UpdateManager;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;

/**
 * 發行打包入口與部署單元分派（Batch AX 打包、AZ 五單元拆分）。
 *
 * <p>fat jar（shade）主類別不得繼承 JavaFX Application（模組路徑外
 * 啟動限制），故各單元 fat jar 以 {@code com.ledger.launch} 包的
 * wrapper 為 Manifest Main-Class，wrapper 帶單元識別字呼叫本類別；
 * 亦可直接 {@code java -jar app.jar <unit> [args...]} 分派，
 * 無參數或 desktop 為既有桌面單機版。啟動前先套用待更新 staging
 * （Windows 執行中 jar 被鎖定時，更新先落 staging 檔，待程式重啟時
 * 於此換檔，見 {@link UpdateManager}）。</p>
 */
public final class Launcher {

    private Launcher() {
    }

    public static void main(String[] args) throws Exception {
        DeploymentUnit unit = DeploymentUnit.DESKTOP;
        String[] rest = args;
        if (args.length > 0) {
            Optional<DeploymentUnit> parsed = DeploymentUnit.fromId(args[0]);
            if (parsed.isPresent()) {
                unit = parsed.get();
                rest = Arrays.copyOfRange(args, 1, args.length);
            } else if (!args[0].startsWith("-")) {
                System.err.println("未知部署單元: " + args[0]
                        + "（可用: " + DeploymentUnit.ids() + "）");
                System.exit(2);
            }
        }
        applyPendingUpdate();
        launch(unit, rest);
    }

    /** wrapper 入口：單元固定，其餘參數原樣傳給該單元入口。 */
    public static void launchUnit(DeploymentUnit unit, String[] args) throws Exception {
        applyPendingUpdate();
        launch(unit, args);
    }

    private static void applyPendingUpdate() {
        try {
            Path dir = Path.of(System.getProperty("ledger.installDir", "."));
            UpdateManager.applyPendingUpdate(dir.resolve("app.jar"), dir.resolve("version.txt"));
        } catch (Exception e) {
            System.err.println("待更新套用失敗，沿用目前版本: " + e.getMessage());
        }
    }

    private static void launch(DeploymentUnit unit, String[] args) throws Exception {
        // Batch BB 物理隔離：桌面 App 亦以反射載入，Launcher 不直接
        // 參照 App，五單元 jar 不必含桌面 GUI 類別即可載入 Launcher。
        Class<?> mainClass = Class.forName(unit.mainClassName());
        Method main = mainClass.getMethod("main", String[].class);
        try {
            main.invoke(null, (Object) args);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception ex) throw ex;
            throw e;
        }
    }
}
