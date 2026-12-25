import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.model.OperatorRole;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.net.CustomerAdminApp;
import com.ledger.net.CustomerServer;
import com.ledger.net.Payload;
import com.ledger.net.Protocol;
import com.ledger.net.RemoteWorkstationApp;
import com.ledger.net.SystemAdminApp;
import com.ledger.net.SystemServer;
import com.ledger.net.TlsSupport;
import com.ledger.net.UpdateManager;
import com.ledger.net.WorkstationClient;
import com.ledger.service.AuthService;
import com.ledger.service.SignatureImageService.VerificationStatus;
import com.ledger.service.SignatureImageService.VoucherSignatureView;
import com.ledger.service.VoucherPdfExportService;
import com.ledger.service.VoucherService.Signature;
import com.ledger.util.HeaderFont;
import javafx.animation.PauseTransition;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextField;
import javafx.scene.image.PixelReader;
import javafx.scene.image.WritableImage;
import javafx.scene.text.Font;
import javafx.stage.Stage;
import javafx.util.Duration;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.function.BooleanSupplier;

/**
 * Batch BD：Windows runner 視覺驗證 harness（tools/，不進產品 jar）。
 *
 * 在同一 JVM 內以隔離暫存目錄種子帳套、in-process 啟動客戶伺服器與
 * 系統伺服器（系統連結設定完成、心跳 ACTIVE，Grace 顯示 ONLINE），
 * 依序驅動桌面主畫面、遠端工作站、客戶伺服器後台（含系統連結分頁）、
 * 系統後台登入到主畫面並 Scene snapshot 存 PNG；另以
 * VoucherPdfExportService.renderPdf 產生範例傳票 PDF 供 workflow
 * 以 Edge headless 截圖。診斷（OS／Java／字型家族／表頭實際字型／
 * 每張截圖尺寸）寫入 diagnostics.txt。
 *
 * 僅供 CI 視覺驗證：使用 ledger.test 測試身分與種子帳號，
 * 不得用於正式環境。任一預期截圖失敗時 exit code 非 0，
 * workflow 以 if: always() 上傳 artifact 供判讀。
 */
public class WindowsVisualHarness extends Application {

    private final Path outDir = Path.of(System.getProperty("shots.dir", "windows-visual-out"));
    private final List<String> diag = new ArrayList<>();
    private final Queue<Runnable> steps = new ArrayDeque<>();
    private int failures = 0;

    private CustomerServer customerServer;
    private SystemServer systemServer;
    private int customerPort;
    private int systemPort;

    public static void main(String[] args) {
        launch(args);
    }

    @Override
    public void start(Stage primaryStage) {
        // 步驟間會關閉全部視窗；關閉 implicit exit 避免 toolkit 提前結束
        Platform.setImplicitExit(false);
        try {
            Files.createDirectories(outDir);
            setupServers();
        } catch (Throwable t) {
            log("SETUP FAILED: " + t);
            t.printStackTrace();
            finish(1);
            return;
        }
        log("os=" + System.getProperty("os.name") + " " + System.getProperty("os.version")
                + " arch=" + System.getProperty("os.arch"));
        log("java=" + System.getProperty("java.version"));
        List<String> families = Font.getFamilies();
        log("fontFamilies.count=" + families.size());
        log("fontFamilies.jhenghei=" + families.stream()
                .filter(f -> f.toLowerCase().contains("jhenghei")).toList());
        log("fontFamilies.cjk=" + families.stream()
                .filter(f -> f.contains("CJK") || f.contains("PingFang")
                        || f.toLowerCase().contains("mingliu")
                        || f.toLowerCase().contains("dfkai")).toList());
        log("headerFont.chosen=" + HeaderFont.choose(families).orElse("(none)"));

        steps.add(this::desktopMain);
        steps.add(() -> remoteApp(new RemoteWorkstationApp(), "02-workstation-login",
                "03-workstation-main", customerPort, "visual_checker", "Visual123",
                "遠端工作站 —", null));
        // 客戶伺服器後台以種子預設 ADMIN 帳號登入（createUser 禁建 ADMIN）
        steps.add(() -> remoteApp(new CustomerAdminApp(), "04-customer-admin-login",
                "05-customer-admin-main", customerPort, "admin", "admin123",
                "客戶伺服器後台 —", this::customerAdminSystemLink));
        steps.add(() -> remoteApp(new SystemAdminApp(), "07-system-admin-login",
                "08-system-admin-main", systemPort, "sysadmin", "SysAdmin123",
                "系統後台管理", null));
        steps.add(this::voucherPdf);
        next();
    }

    /** 種子帳套與使用者、啟動兩伺服器、設定系統連結並確認心跳 ACTIVE。 */
    private void setupServers() throws Exception {
        Path work = Files.createTempDirectory("windows-visual-");
        log("workDir=" + work);
        System.setProperty("ledger.test", "true");
        // DbManager 安全檢查僅允許 data/ 下相對路徑（絕對路徑拒絕）
        Files.createDirectories(Path.of("data"));
        String dbPath = "data/windows-visual-ledger.db";
        for (String suffix : new String[]{"", "-wal", "-shm"}) {
            Files.deleteIfExists(Path.of(dbPath + suffix));
        }
        DbManager.switchDatabase(dbPath);
        SessionContext.enableTestIdentityProvider("Amy");
        AuthService auth = new AuthService();
        auth.createUser("visual_maker", "Visual123", "視覺驗證制單", OperatorRole.MAKER, "admin");
        auth.createUser("visual_checker", "Visual123", "視覺驗證審核", OperatorRole.CHECKER, "admin");
        SessionContext.clear();

        Path keyStore = work.resolve("keystore.p12");
        char[] ksPw = "visual-test-password".toCharArray();
        TlsSupport.ensureSelfSignedKeyStore(keyStore, ksPw);
        String fingerprint = TlsSupport.keyStoreFingerprint(keyStore, ksPw);
        System.setProperty("ledger.pinnedFingerprint", fingerprint);
        System.setProperty("ledger.systemPinnedFingerprint", fingerprint);

        KeyPair signingKeys = UpdateManager.generateSigningKeyPair();
        systemServer = new SystemServer(TlsSupport.serverContext(keyStore, ksPw),
                work.resolve("system.db").toString(),
                signingKeys.getPublic(), "sysadmin", "SysAdmin123");
        systemPort = systemServer.start(0);
        try (WorkstationClient sysAdmin = WorkstationClient.connect("::1", systemPort,
                fp -> fp.equals(fingerprint))) {
            sysAdmin.login("sysadmin", "SysAdmin123");
            sysAdmin.request(Protocol.MSG_TENANT_SET_STATUS, Payload.create()
                    .putString(SystemServer.F_TENANT_ID, "tenant-visual")
                    .putString(SystemServer.F_TENANT_STATUS, "ACTIVE")
                    .putString(SystemServer.F_NODE_TOKEN, "node-token-visual"));
        }

        customerServer = new CustomerServer(TlsSupport.serverContext(keyStore, ksPw), dbPath);
        customerServer.setCertFingerprint(fingerprint);
        customerPort = customerServer.start(0);
        customerServer.configureSystemLink(new CustomerServer.SystemLinkConfig(
                "::1", systemPort, "tenant-visual", "node-token-visual", "1.0.0",
                fp -> fp.equals(fingerprint), work.resolve("grace-state.txt")));
        CustomerServer.SystemLinkStatus status = customerServer.refreshSystemLinkStatus();
        log("systemLink.tenantStatus=" + status.tenantStatus()
                + " graceState=" + status.graceState()
                + " lastError=" + status.lastError());
        log("customerPort=" + customerPort + " systemPort=" + systemPort);
    }

    /** 桌面主畫面：表頭字型實際命中證據（HeaderFont.install 同 App 啟動路徑）。 */
    private void desktopMain() {
        Stage stage = new Stage();
        try {
            SessionContext.enableTestIdentityProvider("Amy");
            HeaderFont.install(stage);
            Parent root = new FXMLLoader(getClass().getResource("/fxml/main.fxml")).load();
            stage.setScene(new Scene(root, 1180, 800));
            stage.setTitle("桌面主畫面（視覺驗證）");
            stage.show();
            delay(1500, () -> {
                List<String> headerFonts = new ArrayList<>();
                for (Node n : root.lookupAll(".column-header .label")) {
                    if (n instanceof Label label && !label.getText().isBlank()) {
                        headerFonts.add(label.getText() + "=" + label.getFont().getFamily());
                    }
                }
                log("desktop.headerLabelFonts=" + headerFonts);
                snap(stage, "01-desktop-main");
                stage.close();
                SessionContext.clear();
                next();
            });
        } catch (Throwable t) {
            fail("01-desktop-main", t);
            stage.close();
            next();
        }
    }

    /** 遠端類 App：截登入畫面 → 填表登入 → 等主畫面 → 截圖 → 選做額外分頁。 */
    private void remoteApp(Application app, String loginShot, String mainShot, int port,
                           String user, String pass, String mainTitlePrefix, Runnable extra) {
        Stage stage = new Stage();
        try {
            app.start(stage);
        } catch (Throwable t) {
            fail(loginShot, t);
            next();
            return;
        }
        delay(900, () -> {
            snap(stage, loginShot);
            try {
                List<TextField> fields = new ArrayList<>();
                collectTextFields(stage.getScene().getRoot(), fields);
                // 表單順序：位址／埠／帳號／密碼（PasswordField 為 TextField 子類）
                fields.get(0).setText("::1");
                fields.get(1).setText(Integer.toString(port));
                fields.get(2).setText(user);
                fields.get(3).setText(pass);
                Button connect = findButton(stage.getScene().getRoot(), "連線");
                if (connect == null) throw new IllegalStateException("找不到連線按鈕");
                connect.fire();
            } catch (Throwable t) {
                fail(mainShot, t);
                closeQuietly(app, stage);
                next();
                return;
            }
            waitFor(() -> stage.getTitle() != null
                            && stage.getTitle().startsWith(mainTitlePrefix)
                            && stage.getScene().getRoot().lookup(".tab-pane") != null,
                    30_000, mainShot + " 主畫面出現", () -> {
                        // 等分頁非同步清單載入完成再截
                        delay(1800, () -> {
                            snap(stage, mainShot);
                            if (extra != null) {
                                // extra 內部自行 snap 與收尾（含 next）
                                pendingClose = () -> closeQuietly(app, stage);
                                extra.run();
                            } else {
                                closeQuietly(app, stage);
                                next();
                            }
                        });
                    }, () -> {
                        log("LOGIN FAILED " + mainShot + " title=" + stage.getTitle()
                                + " labels=" + labelTexts(stage));
                        snap(stage, mainShot + "-FAILED");
                        failures++;
                        closeQuietly(app, stage);
                        next();
                    });
        });
    }

    private Runnable pendingClose;

    /** 客戶伺服器後台：切到系統連結分頁，截 Grace 寬限顯示。 */
    private void customerAdminSystemLink() {
        // 此時 stage 已在主畫面；自目前顯示中的視窗找 TabPane
        Stage stage = Stage.getWindows().stream()
                .filter(w -> w instanceof Stage s && s.isShowing()
                        && s.getTitle() != null && s.getTitle().startsWith("客戶伺服器後台"))
                .map(w -> (Stage) w).findFirst().orElse(null);
        if (stage == null) {
            fail("06-customer-admin-system-link", new IllegalStateException("找不到後台視窗"));
            if (pendingClose != null) pendingClose.run();
            next();
            return;
        }
        TabPane tabs = (TabPane) stage.getScene().getRoot().lookup(".tab-pane");
        tabs.getTabs().stream()
                .filter(t -> "系統連結".equals(t.getText()))
                .findFirst()
                .ifPresent(t -> tabs.getSelectionModel().select(t));
        waitFor(() -> listContains(stage, "離線寬限狀態"), 15_000,
                "系統連結分頁 Grace 顯示", () -> {
                    log("customerAdmin.systemLinkLines=" + listLines(stage));
                    snap(stage, "06-customer-admin-system-link");
                    if (pendingClose != null) pendingClose.run();
                    next();
                }, () -> {
                    log("SYSTEM LINK TAB TIMEOUT lines=" + listLines(stage));
                    snap(stage, "06-customer-admin-system-link-FAILED");
                    failures++;
                    if (pendingClose != null) pendingClose.run();
                    next();
                });
    }

    /** 範例傳票 PDF（MSung-Light 參照字型），供 workflow 以 Edge 截圖。 */
    private void voucherPdf() {
        try {
            List<VoucherEntry> entries = List.of(
                    new VoucherEntry(1L, 1L, 1, 101L, "十二月辦公用品採購",
                            123456L, 0L, "6101", "辦公費"),
                    new VoucherEntry(2L, 1L, 2, 102L, "應付帳款沖銷",
                            0L, 123456L, "2101", "應付帳款"));
            Voucher voucher = new Voucher(1L, 1L, "V20261225001", "2026-12-25",
                    "十二月辦公用品採購（視覺驗證範例）", "轉帳傳票", "範例科技有限公司",
                    "NORMAL", "POSTED", "visual_maker", "visual_checker",
                    null, null, null, null, null, null,
                    null, "2026-12-25 09:00:00", "2026-12-25 10:00:00", entries);
            List<Signature> signatures = List.of(
                    new Signature(1L, 1L, "visual_maker", "PREPARER", "2026-12-25 09:00:00"),
                    new Signature(2L, 1L, "visual_checker", "REVIEWER", "2026-12-25 10:00:00"));
            List<VoucherSignatureView> noImages = List.of(
                    new VoucherSignatureView("PREPARER", "visual_maker", false,
                            null, null, null, null, null,
                            VerificationStatus.NOT_SET, "未設定簽名圖檔"),
                    new VoucherSignatureView("REVIEWER", "visual_checker", false,
                            null, null, null, null, null,
                            VerificationStatus.NOT_SET, "未設定簽名圖檔"));
            byte[] pdf = VoucherPdfExportService.renderPdf(voucher, signatures, noImages);
            Path target = outDir.resolve("voucher-sample.pdf");
            Files.write(target, pdf);
            log("voucherPdf=" + target.toAbsolutePath() + " bytes=" + pdf.length);
        } catch (Throwable t) {
            fail("voucher-sample.pdf", t);
        }
        next();
    }

    // ---- 工具 ----

    private void next() {
        Runnable r = steps.poll();
        if (r == null) {
            finish(failures == 0 ? 0 : 1);
            return;
        }
        delay(300, () -> {
            try {
                r.run();
            } catch (Throwable t) {
                fail("step", t);
                next();
            }
        });
    }

    private void finish(int code) {
        log("failures=" + failures + " exitCode=" + code);
        try {
            Files.write(outDir.resolve("diagnostics.txt"), diag, StandardCharsets.UTF_8);
        } catch (Exception e) {
            e.printStackTrace();
        }
        if (customerServer != null) customerServer.close();
        if (systemServer != null) systemServer.close();
        Platform.exit();
        System.exit(code);
    }

    private void snap(Stage stage, String name) {
        try {
            WritableImage img = stage.getScene().snapshot(null);
            int w = (int) img.getWidth(), h = (int) img.getHeight();
            BufferedImage bi = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
            PixelReader pr = img.getPixelReader();
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    bi.setRGB(x, y, pr.getArgb(x, y));
                }
            }
            File f = outDir.resolve(name + ".png").toFile();
            ImageIO.write(bi, "png", f);
            log("SHOT " + f.getName() + " " + w + "x" + h + " bytes=" + f.length());
            if (f.length() == 0) failures++;
        } catch (Throwable t) {
            fail(name, t);
        }
    }

    private void delay(long millis, Runnable action) {
        PauseTransition p = new PauseTransition(Duration.millis(millis));
        p.setOnFinished(e -> action.run());
        p.play();
    }

    private void waitFor(BooleanSupplier condition, long timeoutMillis, String what,
                         Runnable onOk, Runnable onTimeout) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        PauseTransition p = new PauseTransition(Duration.millis(250));
        p.setOnFinished(e -> {
            boolean ok;
            try {
                ok = condition.getAsBoolean();
            } catch (Throwable t) {
                ok = false;
            }
            if (ok) {
                onOk.run();
            } else if (System.currentTimeMillis() > deadline) {
                log("TIMEOUT waiting: " + what);
                onTimeout.run();
            } else {
                p.playFromStart();
            }
        });
        p.play();
    }

    private static void collectTextFields(Node node, List<TextField> out) {
        if (node instanceof TextField tf) out.add(tf);
        if (node instanceof Parent parent) {
            for (Node child : parent.getChildrenUnmodifiable()) {
                collectTextFields(child, out);
            }
        }
    }

    private static Button findButton(Node node, String textPart) {
        if (node instanceof Button b && b.getText() != null && b.getText().contains(textPart)) {
            return b;
        }
        if (node instanceof Parent parent) {
            for (Node child : parent.getChildrenUnmodifiable()) {
                Button found = findButton(child, textPart);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static List<String> labelTexts(Stage stage) {
        List<String> texts = new ArrayList<>();
        collectLabels(stage.getScene().getRoot(), texts);
        return texts;
    }

    private static void collectLabels(Node node, List<String> out) {
        if (node instanceof Label label && label.getText() != null
                && !label.getText().isBlank()) {
            out.add(label.getText());
        }
        if (node instanceof Parent parent) {
            for (Node child : parent.getChildrenUnmodifiable()) {
                collectLabels(child, out);
            }
        }
    }

    private static List<String> listLines(Stage stage) {
        List<String> lines = new ArrayList<>();
        collectListItems(stage.getScene().getRoot(), lines);
        return lines;
    }

    private static boolean listContains(Stage stage, String part) {
        return listLines(stage).stream().anyMatch(l -> l.contains(part));
    }

    @SuppressWarnings("unchecked")
    private static void collectListItems(Node node, List<String> out) {
        if (node instanceof ListView<?> lv) {
            for (Object item : lv.getItems()) {
                if (item != null) out.add(item.toString());
            }
        }
        if (node instanceof Parent parent) {
            for (Node child : parent.getChildrenUnmodifiable()) {
                collectListItems(child, out);
            }
        }
    }

    private static void closeQuietly(Application app, Stage stage) {
        try {
            app.stop();
        } catch (Throwable ignored) {
        }
        stage.close();
    }

    private void fail(String what, Throwable t) {
        failures++;
        log("FAILED " + what + ": " + t);
        t.printStackTrace();
    }

    private void log(String line) {
        diag.add(line);
        System.out.println(line);
    }
}
