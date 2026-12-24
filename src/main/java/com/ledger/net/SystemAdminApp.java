package com.ledger.net;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.PasswordField;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextField;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Stage;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 系統伺服器後台管理介面（Batch AN，設計 §11.1）：桌面 JavaFX 管理端，
 * 經同一協定＋TLS 指紋釘選連系統伺服器。功能：租戶管理（建立／
 * 啟用／停用）、版本發布（更新包＋簽章，伺服器驗證後受理）、
 * 發布清單、節點清單（各客戶伺服器版本與心跳）。
 * 管理員身分獨立於租戶使用者；清單不含任何帳務資料。
 */
public class SystemAdminApp extends Application {

    private WorkstationClient client;
    private final Label statusLabel = new Label("未連線");

    @Override
    public void start(Stage stage) {
        TextField hostField = new TextField("::1");
        TextField portField = new TextField("8444");
        TextField userField = new TextField();
        userField.setPromptText("系統管理員帳號");
        PasswordField passField = new PasswordField();
        passField.setPromptText("密碼");
        Button connectBtn = new Button("連線並登入後台");
        connectBtn.setOnAction(e -> connect(stage, hostField.getText().trim(),
                portField.getText().trim(), userField.getText().trim(), passField.getText()));
        VBox root = new VBox(10,
                new Label("系統伺服器位址"), hostField,
                new Label("埠"), portField,
                new Label("管理員帳號"), userField,
                new Label("密碼"), passField,
                connectBtn, statusLabel);
        root.setPadding(new Insets(16));
        stage.setTitle("系統後台 — 連線登入");
        stage.setScene(new Scene(root, 420, 460));
        stage.show();
    }

    private void connect(Stage stage, String host, String portText, String user, String pass) {
        String pinnedProp = System.getProperty("ledger.systemPinnedFingerprint", "");
        PinnedFingerprints pins = new PinnedFingerprints();
        int parsedPort;
        try { parsedPort = Integer.parseInt(portText); } catch (NumberFormatException e) {
            statusLabel.setText("埠格式錯誤"); return;
        }
        new Thread(() -> {
            WorkstationClient c = null;
            try {
                c = WorkstationClient.connect(host, parsedPort, fp -> {
                    // Batch AV 第 3 項：指紋持久化比對；變更＝疑似 MITM，警告並拒絕
                    try {
                        if (!pinnedProp.isEmpty()) return fp.equalsIgnoreCase(pinnedProp);
                        PinnedFingerprints.Verdict verdict = pins.verify(host, parsedPort, fp);
                        if (verdict == PinnedFingerprints.Verdict.MATCH) return true;
                        if (verdict == PinnedFingerprints.Verdict.MISMATCH) {
                            Platform.runLater(() -> statusLabel.setText(
                                    "警告：系統伺服器憑證指紋與釘選不符，疑似中間人攻擊，已拒絕連線"));
                            return false;
                        }
                    } catch (Exception e) {
                        return false;
                    }
                    // Batch AS（健檢 P2）：CountDownLatch 取代 wait/notify，避免 lost-wakeup
                    AtomicBoolean accepted = new AtomicBoolean(false);
                    CountDownLatch latch = new CountDownLatch(1);
                    Platform.runLater(() -> {
                        Alert alert = new Alert(Alert.AlertType.CONFIRMATION,
                                "系統伺服器憑證指紋：\n" + fp + "\n\n確認後釘選？",
                                ButtonType.OK, ButtonType.CANCEL);
                        accepted.set(alert.showAndWait()
                                .filter(b -> b == ButtonType.OK).isPresent());
                        latch.countDown();
                    });
                    try {
                        latch.await(120, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                    if (accepted.get()) {
                        try { pins.pin(host, parsedPort, fp); } catch (Exception ignored) { }
                    }
                    return accepted.get();
                });
                c.login(user, pass);
                client = c;
                Platform.runLater(() -> showMain(stage));
            } catch (Exception e) {
                // Batch AS（健檢 P2）：登入失敗關閉已建立連線，不洩漏 TLS 連線／reader
                if (c != null) c.close();
                Platform.runLater(() -> statusLabel.setText("連線／登入失敗: " + e.getMessage()));
            }
        }, "system-admin-connect").start();
    }

    private void showMain(Stage stage) {
        TabPane tabs = new TabPane(
                new Tab("租戶管理", tenantTab()),
                new Tab("版本發布", releaseTab(stage)),
                new Tab("節點清單", nodeTab()));
        tabs.getTabs().forEach(t -> t.setClosable(false));
        BorderPane root = new BorderPane(tabs);
        root.setBottom(statusLabel);
        statusLabel.setText("已登入系統後台");
        stage.setTitle("系統後台管理");
        stage.setScene(new Scene(root, 900, 600));
    }

    private VBox tenantTab() {
        ListView<String> list = new ListView<>();
        TextField tenantField = new TextField();
        tenantField.setPromptText("租戶識別");
        Button refresh = new Button("重新整理");
        Button activate = new Button("啟用");
        Button disable = new Button("停用（二次確認）");
        refresh.setOnAction(e -> runAsync(() -> {
            Payload p = client.request(Protocol.MSG_TENANT_LIST, Payload.create());
            Platform.runLater(() -> list.setItems(
                    FXCollections.observableArrayList(p.getStrings(SystemServer.F_TENANT_LINE))));
        }));
        activate.setOnAction(e -> setTenantStatus(tenantField.getText().trim(), "ACTIVE", refresh));
        disable.setOnAction(e -> {
            Alert alert = new Alert(Alert.AlertType.CONFIRMATION,
                    "停用租戶 " + tenantField.getText().trim() + "？",
                    ButtonType.OK, ButtonType.CANCEL);
            if (alert.showAndWait().filter(b -> b == ButtonType.OK).isPresent()) {
                setTenantStatus(tenantField.getText().trim(), "DISABLED", refresh);
            }
        });
        VBox box = new VBox(8, new HBox(8, refresh, tenantField, activate, disable), list);
        box.setPadding(new Insets(12));
        refresh.fire();
        return box;
    }

    private void setTenantStatus(String tenantId, String status, Button refresh) {
        runAsync(() -> {
            Payload req = Payload.create()
                    .putString(SystemServer.F_TENANT_ID, tenantId)
                    .putString(SystemServer.F_TENANT_STATUS, status);
            // AO 批 §9 預設 (e)：停用已於 UI 二次確認對話框確認，帶 confirm=true
            if ("DISABLED".equals(status)) req.putBool(Protocol.F_CONFIRM, true);
            client.request(Protocol.MSG_TENANT_SET_STATUS, req);
            Platform.runLater(refresh::fire);
        });
    }

    private VBox releaseTab(Stage stage) {
        ListView<String> list = new ListView<>();
        TextField versionField = new TextField();
        versionField.setPromptText("版本（如 1.1.0）");
        TextField signatureField = new TextField();
        signatureField.setPromptText("更新包簽章（Base64，離線私鑰簽署）");
        CheckBox mandatory = new CheckBox("強制升級");
        AtomicReference<File> packageFile = new AtomicReference<>();
        Button choose = new Button("選擇更新包");
        Button publish = new Button("發布（伺服器驗簽章）");
        Button refresh = new Button("重新整理發布清單");
        choose.setOnAction(e -> {
            File f = new FileChooser().showOpenDialog(stage);
            if (f != null) {
                packageFile.set(f);
                statusLabel.setText("更新包: " + f.getName());
            }
        });
        publish.setOnAction(e -> {
            // Batch AS（健檢 P2）：未選更新包直接發布回提示，不拋 NPE
            File pkgFile = packageFile.get();
            if (pkgFile == null) {
                statusLabel.setText("請先選擇更新包檔案再發布");
                return;
            }
            // AO 批 §9 預設 (e)：mandatory 發布二次確認對話框
            if (mandatory.isSelected()) {
                Alert alert = new Alert(Alert.AlertType.CONFIRMATION,
                        "強制升級（mandatory）發布版本 " + versionField.getText().trim()
                                + "？全部節點將被要求升級。",
                        ButtonType.OK, ButtonType.CANCEL);
                if (alert.showAndWait().filter(b -> b == ButtonType.OK).isEmpty()) {
                    return;
                }
            }
            runAsync(() -> {
                // AO 批：分塊上傳發布（BEGIN→CHUNK×n→END，總長上限 64 MiB）
                byte[] pkg = Files.readAllBytes(pkgFile.toPath());
                Payload begin = Payload.create()
                        .putString(SystemServer.F_VERSION, versionField.getText().trim())
                        .putString(SystemServer.F_SIGNATURE, signatureField.getText().trim())
                        .putBool(SystemServer.F_MANDATORY, mandatory.isSelected())
                        .putLong(Operations.F_TOTAL_LEN, pkg.length)
                        .putString(Operations.F_SHA256, UpdateManager.sha256Hex(pkg));
                if (mandatory.isSelected()) begin.putBool(Protocol.F_CONFIRM, true);
                String uploadId = client.request(
                        Protocol.MSG_RELEASE_PUBLISH_BEGIN, begin)
                        .getString(Operations.F_UPLOAD_ID);
                int seq = 0;
                for (int pos = 0; pos < pkg.length; pos += 256 * 1024) {
                    int len = Math.min(256 * 1024, pkg.length - pos);
                    byte[] chunk = new byte[len];
                    System.arraycopy(pkg, pos, chunk, 0, len);
                    client.request(Protocol.MSG_RELEASE_PUBLISH_CHUNK, Payload.create()
                            .putString(Operations.F_UPLOAD_ID, uploadId)
                            .putLong(Operations.F_CHUNK_SEQ, seq++)
                            .putBytes(Operations.F_CHUNK_DATA, chunk));
                }
                client.request(Protocol.MSG_RELEASE_PUBLISH_END, Payload.create()
                        .putString(Operations.F_UPLOAD_ID, uploadId));
                Platform.runLater(refresh::fire);
            });
        });
        refresh.setOnAction(e -> runAsync(() -> {
            Payload p = client.request(Protocol.MSG_RELEASE_LIST, Payload.create());
            Platform.runLater(() -> list.setItems(
                    FXCollections.observableArrayList(p.getStrings(SystemServer.F_RELEASE_LINE))));
        }));
        VBox box = new VBox(8, versionField, signatureField,
                new HBox(8, choose, mandatory, publish, refresh), list);
        box.setPadding(new Insets(12));
        refresh.fire();
        return box;
    }

    private VBox nodeTab() {
        ListView<String> list = new ListView<>();
        Button refresh = new Button("重新整理節點清單");
        refresh.setOnAction(e -> runAsync(() -> {
            Payload p = client.request(Protocol.MSG_NODE_LIST, Payload.create());
            Platform.runLater(() -> list.setItems(
                    FXCollections.observableArrayList(p.getStrings(SystemServer.F_NODE_LINE))));
        }));
        VBox box = new VBox(8, refresh,
                new Label("格式：租戶|版本|最近心跳（不含帳務資料）"), list);
        box.setPadding(new Insets(12));
        refresh.fire();
        return box;
    }

    private void runAsync(IoRunnable task) {
        new Thread(() -> {
            try {
                task.run();
            } catch (Exception e) {
                Platform.runLater(() -> statusLabel.setText("操作失敗: " + e.getMessage()));
            }
        }, "system-admin-op").start();
    }

    @FunctionalInterface
    private interface IoRunnable {
        void run() throws Exception;
    }

    @Override
    public void stop() {
        if (client != null) client.close();
    }

    public static void main(String[] args) {
        launch(args);
    }
}
