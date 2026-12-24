package com.ledger.net;

import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.PasswordField;
import javafx.scene.control.Tab;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.FileChooser;
import javafx.stage.Stage;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 遠端工作站長尾功能分頁（Batch AW，優化建議第 5 項）。
 *
 * <p>Operations 已接通的操作（AO/AQ）補齊遠端 UI：傳票制單與附件
 * 上傳／下載、期間關閉／重開／年結、報表查詢、稅務匯出（多檔下載
 * 存目錄）、附註、固定資產、使用者管理、銷毀批次、本地租戶授權。
 * 本類別僅呈現與輸入：角色與業務規則由客戶伺服器 service 層強制，
 * 金額欄一律 minor units（分）整數輸入，不在本機做金額運算。
 * 稅務補充輸入僅經協定傳遞，不存本機檔案、不入 log。</p>
 */
final class RemoteLongTailTabs {

    private final WorkstationClient client;
    private final Label statusLabel;
    private final Stage stage;

    RemoteLongTailTabs(WorkstationClient client, Label statusLabel, Stage stage) {
        this.client = client;
        this.statusLabel = statusLabel;
        this.stage = stage;
    }

    List<Tab> tabs() {
        List<Tab> tabs = new ArrayList<>();
        tabs.add(new Tab("制單與附件", draftTab()));
        tabs.add(new Tab("期間", periodTab()));
        tabs.add(new Tab("報表", reportTab()));
        tabs.add(new Tab("稅務匯出", taxTab()));
        tabs.add(new Tab("附註", noteTab()));
        tabs.add(new Tab("固定資產", assetTab()));
        tabs.add(new Tab("使用者", userTab()));
        tabs.add(new Tab("銷毀", destructionTab()));
        tabs.add(new Tab("租戶授權", tenantTab()));
        return tabs;
    }

    // ---------- 共用表單骨架 ----------

    private interface IoRunnable {
        void run() throws Exception;
    }

    private void runAsync(IoRunnable task) {
        new Thread(() -> {
            try {
                task.run();
            } catch (Exception e) {
                Platform.runLater(() -> statusLabel.setText("操作失敗: " + e.getMessage()));
            }
        }, "remote-longtail-op").start();
    }

    /** 簡易表單：標籤＋輸入欄（TextField/PasswordField/TextArea/ComboBox）。 */
    private static final class Form {
        final GridPane grid = new GridPane();
        final Map<String, TextField> fields = new LinkedHashMap<>();
        final Map<String, TextArea> areas = new LinkedHashMap<>();
        final Map<String, ComboBox<String>> combos = new LinkedHashMap<>();
        private int row;

        Form() {
            grid.setHgap(8);
            grid.setVgap(6);
        }

        Form field(String key, String label, String prompt) {
            TextField f = new TextField();
            f.setPromptText(prompt);
            f.setPrefWidth(320);
            fields.put(key, f);
            grid.add(new Label(label), 0, row);
            grid.add(f, 1, row++);
            return this;
        }

        Form password(String key, String label) {
            PasswordField f = new PasswordField();
            f.setPrefWidth(320);
            fields.put(key, f);
            grid.add(new Label(label), 0, row);
            grid.add(f, 1, row++);
            return this;
        }

        Form area(String key, String label, String prompt) {
            TextArea a = new TextArea();
            a.setPromptText(prompt);
            a.setPrefRowCount(4);
            a.setPrefWidth(480);
            areas.put(key, a);
            grid.add(new Label(label), 0, row);
            grid.add(a, 1, row++);
            return this;
        }

        Form combo(String key, String label, String... values) {
            ComboBox<String> c = new ComboBox<>(FXCollections.observableArrayList(values));
            c.setValue(values[0]);
            combos.put(key, c);
            grid.add(new Label(label), 0, row);
            grid.add(c, 1, row++);
            return this;
        }

        String text(String key) {
            TextField f = fields.get(key);
            if (f != null) return f.getText() == null ? "" : f.getText().trim();
            TextArea a = areas.get(key);
            if (a != null) return a.getText() == null ? "" : a.getText().trim();
            ComboBox<String> c = combos.get(key);
            return c == null || c.getValue() == null ? "" : c.getValue().trim();
        }

        long num(String key) {
            String v = text(key);
            return v.isEmpty() ? 0 : Long.parseLong(v);
        }
    }

    private VBox pane(Form form, ListView<String> out, Button... buttons) {
        FlowPane bar = new FlowPane(8, 8, buttons);
        VBox box = new VBox(8, form.grid, bar, out);
        box.setPadding(new Insets(12));
        return box;
    }

    private Button action(String label, IoRunnable task) {
        Button b = new Button(label);
        b.setOnAction(e -> runAsync(task));
        return b;
    }

    private void showLines(ListView<String> out, Payload p, int field) {
        List<String> lines = p.getStrings(field);
        Platform.runLater(() -> out.setItems(FXCollections.observableArrayList(lines)));
    }

    private void showText(ListView<String> out, String text) {
        Platform.runLater(() -> out.setItems(FXCollections.observableArrayList(text)));
    }

    // ---------- 制單與附件 ----------

    private VBox draftTab() {
        Form form = new Form()
                .field("date", "傳票日期", "yyyy-MM-dd")
                .field("summary", "摘要", "")
                .area("entries", "分錄（每行 accountId|借方分|貸方分|備註）",
                        "例：12|100000|0|銷貨收入")
                .field("voucherId", "傳票 id（附件用）", "")
                .field("attachmentId", "附件 id（下載用）", "");
        ListView<String> out = new ListView<>();
        Button create = action("建立草稿（MAKER）", () -> {
            Payload req = Payload.create()
                    .putString(Operations.F_DATE, form.text("date"))
                    .putString(Operations.F_SUMMARY, form.text("summary"));
            for (String line : form.text("entries").split("\\R")) {
                if (!line.isBlank()) req.putString(Operations.F_ENTRY, line.trim());
            }
            Payload p = client.request(Protocol.MSG_VOUCHER_CREATE_DRAFT, req);
            showText(out, "草稿已建立 id=" + p.getLongOr(Operations.F_VOUCHER_ID, -1)
                    + " no=" + p.getString(Operations.F_VOUCHER_NO));
        });
        Button upload = new Button("上傳附件至傳票");
        upload.setOnAction(e -> {
            FileChooser chooser = new FileChooser();
            chooser.setTitle("選擇附件檔案");
            File file = chooser.showOpenDialog(stage);
            if (file == null) return;
            runAsync(() -> {
                long id = client.uploadFile("attachment:" + form.text("voucherId"), file.toPath());
                showText(out, "附件已上傳 id=" + id);
            });
        });
        Button listAtt = action("附件清單", () -> {
            Payload p = client.request(Protocol.MSG_ATTACHMENT_LIST,
                    Payload.create().putLong(Operations.F_VOUCHER_ID, form.num("voucherId")));
            showLines(out, p, Operations.F_ATTACHMENT_LINE);
        });
        Button download = new Button("下載附件");
        download.setOnAction(e -> {
            DirectoryChooser chooser = new DirectoryChooser();
            chooser.setTitle("選擇儲存目錄");
            File dir = chooser.showDialog(stage);
            if (dir == null) return;
            runAsync(() -> {
                byte[] all = client.downloadAttachment(form.num("attachmentId"));
                String name = client.lastDownloadMeta().getString(Operations.F_FILE_NAME);
                Path target = dir.toPath().resolve(
                        name == null || name.isBlank() ? "attachment.bin" : Path.of(name).getFileName().toString());
                Files.write(target, all);
                showText(out, "已下載 " + target + "（" + all.length + " bytes）");
            });
        });
        return pane(form, out, create, upload, listAtt, download);
    }

    // ---------- 期間 ----------

    private VBox periodTab() {
        Form form = new Form()
                .field("year", "年度", "yyyy")
                .field("month", "月份", "1-12")
                .field("reason", "重開理由", "");
        ListView<String> out = new ListView<>();
        Button close = action("關閉期間（CHECKER）", () -> {
            client.request(Protocol.MSG_PERIOD_CLOSE, Payload.create()
                    .putLong(Operations.F_YEAR, form.num("year"))
                    .putLong(Operations.F_MONTH, form.num("month")));
            showText(out, "期間已關閉");
        });
        Button reopen = action("重開期間（CHECKER）", () -> {
            client.request(Protocol.MSG_PERIOD_REOPEN, Payload.create()
                    .putLong(Operations.F_YEAR, form.num("year"))
                    .putLong(Operations.F_MONTH, form.num("month"))
                    .putString(Operations.F_REASON, form.text("reason")));
            showText(out, "期間已重開");
        });
        Button yearEnd = action("年結草稿", () -> {
            Payload p = client.request(Protocol.MSG_YEAR_END_DRAFT,
                    Payload.create().putLong(Operations.F_YEAR, form.num("year")));
            showText(out, "年結草稿 id=" + p.getLongOr(Operations.F_VOUCHER_ID, -1));
        });
        return pane(form, out, close, reopen, yearEnd);
    }

    // ---------- 報表 ----------

    private VBox reportTab() {
        Form form = new Form()
                .combo("kind", "報表種類", "TRIAL", "BS", "IS", "CF", "EQUITY", "GL")
                .field("start", "起始日", "yyyy-MM-dd")
                .field("end", "結束／截止日", "yyyy-MM-dd")
                .field("accountId", "科目 id（GL 用）", "");
        ListView<String> out = new ListView<>();
        Button query = action("查詢", () -> {
            Payload p = client.request(Protocol.MSG_REPORT_QUERY, Payload.create()
                    .putString(Operations.F_KIND, form.text("kind"))
                    .putString(Operations.F_START_DATE, form.text("start"))
                    .putString(Operations.F_END_DATE, form.text("end"))
                    .putLong(Operations.F_ACCOUNT_ID, form.num("accountId")));
            showLines(out, p, Operations.F_LINE);
        });
        return pane(form, out, query);
    }

    // ---------- 稅務匯出 ----------

    private VBox taxTab() {
        Form form = new Form()
                .combo("kind", "匯出種類", "VAT401_CSV", "VAT401_TETU", "WH_CSV",
                        "WH_FIXED", "WH_OFFICIAL", "CIT_CSV", "CIT_OFFICIAL")
                .field("gui", "統一編號", "")
                .field("company", "公司名稱", "")
                .field("year", "年度（401 民國／CIT 西元）", "")
                .field("period", "401 期別 1-6", "")
                .field("adjustments", "CIT 調整項 minor（不可扣抵|免稅|虧損扣抵）", "0|0|0")
                .area("supplement", "人工補充輸入（不存檔）", "key=value 每行一項")
                .area("rows", "扣繳多行輸入（不存檔）", "");
        ListView<String> out = new ListView<>();
        Button export = new Button("匯出並下載至目錄");
        export.setOnAction(e -> {
            DirectoryChooser chooser = new DirectoryChooser();
            chooser.setTitle("選擇儲存目錄");
            File dir = chooser.showDialog(stage);
            if (dir == null) return;
            runAsync(() -> {
                Payload req = Payload.create()
                        .putString(Operations.F_KIND, form.text("kind"))
                        .putString(Operations.F_GUI, form.text("gui"))
                        .putString(Operations.F_COMPANY, form.text("company"))
                        .putLong(Operations.F_YEAR, form.num("year"))
                        .putLong(Operations.F_PERIOD, form.num("period"))
                        .putString(Operations.F_SUPPLEMENT, form.text("supplement"))
                        .putString(Operations.F_ROWS_TEXT, form.text("rows"))
                        .putString(Operations.F_LINE, form.text("adjustments"));
                Map<String, byte[]> files = client.downloadFiles(Protocol.MSG_TAX_EXPORT, req);
                List<String> saved = new ArrayList<>();
                for (var entry : files.entrySet()) {
                    Path target = dir.toPath().resolve(
                            Path.of(entry.getKey()).getFileName().toString());
                    Files.write(target, entry.getValue());
                    saved.add(target + "（" + entry.getValue().length + " bytes）");
                }
                Platform.runLater(() -> out.setItems(FXCollections.observableArrayList(saved)));
            });
        });
        return pane(form, out, export);
    }

    // ---------- 附註 ----------

    private VBox noteTab() {
        Form form = new Form()
                .field("year", "會計年度", "yyyy")
                .field("type", "附註類型", "GENERAL / ACCOUNTING_POLICY / ...")
                .field("title", "標題", "")
                .area("content", "內容", "");
        ListView<String> out = new ListView<>();
        Button list = action("附註清單", () -> {
            Payload p = client.request(Protocol.MSG_NOTE_LIST,
                    Payload.create().putLong(Operations.F_YEAR, form.num("year")));
            showLines(out, p, Operations.F_LINE);
        });
        Button save = action("儲存附註", () -> {
            Payload p = client.request(Protocol.MSG_NOTE_SAVE, Payload.create()
                    .putLong(Operations.F_YEAR, form.num("year"))
                    .putString(Operations.F_NOTE_TYPE, form.text("type"))
                    .putString(Operations.F_TITLE, form.text("title"))
                    .putString(Operations.F_CONTENT, form.text("content")));
            showText(out, "已儲存版本 " + p.getLongOr(Operations.F_AMOUNT_MINOR, -1));
        });
        return pane(form, out, list, save);
    }

    // ---------- 固定資產 ----------

    private VBox assetTab() {
        Form form = new Form()
                .field("code", "資產代號", "")
                .field("name", "資產名稱", "")
                .field("assetAccount", "資產科目代號", "")
                .field("cost", "成本（分）", "")
                .field("salvage", "殘值（分）", "")
                .field("life", "耐用月數", "")
                .field("accum", "累計折舊科目", "")
                .field("expense", "折舊費用科目", "")
                .field("payment", "支付／價金科目", "")
                .field("method", "折舊方法代號", "")
                .field("date", "日期", "yyyy-MM-dd")
                .field("proceeds", "處分價金（分）", "")
                .field("status", "狀態篩選（清單）", "");
        ListView<String> out = new ListView<>();
        Button list = action("資產清單", () -> {
            Payload p = client.request(Protocol.MSG_ASSET_LIST,
                    Payload.create().putString(Operations.F_STATUS_FILTER, form.text("status")));
            showLines(out, p, Operations.F_LINE);
        });
        Button acquire = action("取得資產草稿（MAKER）", () -> {
            Payload p = client.request(Protocol.MSG_ASSET_ACQUIRE, Payload.create()
                    .putString(Operations.F_ASSET_CODE, form.text("code"))
                    .putString(Operations.F_ASSET_NAME, form.text("name"))
                    .putString(Operations.F_ASSET_ACCOUNT, form.text("assetAccount"))
                    .putLong(Operations.F_COST_MINOR, form.num("cost"))
                    .putLong(Operations.F_SALVAGE_MINOR, form.num("salvage"))
                    .putLong(Operations.F_LIFE_MONTHS, form.num("life"))
                    .putString(Operations.F_ACCUM_ACCOUNT, form.text("accum"))
                    .putString(Operations.F_EXPENSE_ACCOUNT, form.text("expense"))
                    .putString(Operations.F_DATE, form.text("date"))
                    .putString(Operations.F_PAYMENT_ACCOUNT, form.text("payment"))
                    .putString(Operations.F_METHOD, form.text("method")));
            showText(out, "取得草稿 no=" + p.getString(Operations.F_VOUCHER_NO));
        });
        Button dispose = action("處分草稿（MAKER）", () -> {
            Payload p = client.request(Protocol.MSG_ASSET_DISPOSE, Payload.create()
                    .putString(Operations.F_ASSET_CODE, form.text("code"))
                    .putString(Operations.F_DATE, form.text("date"))
                    .putLong(Operations.F_PROCEEDS_MINOR, form.num("proceeds"))
                    .putString(Operations.F_PAYMENT_ACCOUNT, form.text("payment")));
            showText(out, "處分草稿 no=" + p.getString(Operations.F_VOUCHER_NO));
        });
        Button retire = action("報廢草稿（MAKER）", () -> {
            Payload p = client.request(Protocol.MSG_ASSET_RETIRE, Payload.create()
                    .putString(Operations.F_ASSET_CODE, form.text("code"))
                    .putString(Operations.F_DATE, form.text("date")));
            showText(out, "報廢草稿 no=" + p.getString(Operations.F_VOUCHER_NO));
        });
        Button depreciate = action("提列折舊草稿（代號留空＝全部）", () -> {
            Payload p = client.request(Protocol.MSG_ASSET_DEPRECIATE, Payload.create()
                    .putString(Operations.F_ASSET_CODE, form.text("code"))
                    .putString(Operations.F_DATE, form.text("date")));
            showLines(out, p, Operations.F_LINE);
        });
        return pane(form, out, list, acquire, dispose, retire, depreciate);
    }

    // ---------- 使用者 ----------

    private VBox userTab() {
        Form form = new Form()
                .field("username", "帳號", "")
                .password("password", "密碼（建立用）")
                .field("display", "顯示名稱", "")
                .combo("role", "角色", "MAKER", "CHECKER", "ADMIN", "AUDITOR");
        ListView<String> out = new ListView<>();
        Button list = action("使用者清單（ADMIN）", () -> {
            Payload p = client.request(Protocol.MSG_USER_LIST, Payload.create());
            showLines(out, p, Operations.F_LINE);
        });
        Button create = action("建立使用者（ADMIN）", () -> {
            client.request(Protocol.MSG_USER_CREATE, Payload.create()
                    .putString(Protocol.F_USERNAME, form.text("username"))
                    .putString(CustomerServer.F_PASSWORD, form.text("password"))
                    .putString(Protocol.F_DISPLAY_NAME, form.text("display"))
                    .putString(Protocol.F_ROLE, form.text("role")));
            showText(out, "使用者已建立: " + form.text("username"));
        });
        Button enable = action("啟用（ADMIN）", () -> {
            client.request(Protocol.MSG_USER_SET_ENABLED, Payload.create()
                    .putString(Protocol.F_USERNAME, form.text("username"))
                    .putBool(Operations.F_ENABLED, true));
            showText(out, "已啟用: " + form.text("username"));
        });
        Button disable = action("停用（ADMIN）", () -> {
            client.request(Protocol.MSG_USER_SET_ENABLED, Payload.create()
                    .putString(Protocol.F_USERNAME, form.text("username"))
                    .putBool(Operations.F_ENABLED, false));
            showText(out, "已停用: " + form.text("username"));
        });
        return pane(form, out, list, create, enable, disable);
    }

    // ---------- 銷毀 ----------

    private VBox destructionTab() {
        Form form = new Form()
                .combo("kind", "銷毀類型", "RETENTION", "LEDGER")
                .field("year", "會計年度", "yyyy")
                .field("batchId", "批次編號", "")
                .field("reason", "理由", "");
        ListView<String> out = new ListView<>();
        Button list = action("銷毀批次清單", () -> {
            Payload p = client.request(Protocol.MSG_DESTRUCTION_LIST, Payload.create());
            showLines(out, p, Operations.F_LINE);
        });
        Button request = action("申請銷毀（CHECKER）", () -> {
            Payload p = client.request(Protocol.MSG_DESTRUCTION_REQUEST, Payload.create()
                    .putString(Operations.F_KIND, form.text("kind"))
                    .putLong(Operations.F_YEAR, form.num("year"))
                    .putString(Operations.F_REASON, form.text("reason")));
            showText(out, "批次 " + p.getString(Operations.F_BATCH_ID)
                    + " 狀態 " + p.getString(Operations.F_STATUS_FILTER));
        });
        Button approve = action("核准（另一 CHECKER）", () -> {
            Payload p = client.request(Protocol.MSG_DESTRUCTION_APPROVE,
                    Payload.create().putString(Operations.F_BATCH_ID, form.text("batchId")));
            showText(out, "批次 " + p.getString(Operations.F_BATCH_ID)
                    + " 狀態 " + p.getString(Operations.F_STATUS_FILTER));
        });
        Button cancel = action("取消批次", () -> {
            Payload p = client.request(Protocol.MSG_DESTRUCTION_CANCEL, Payload.create()
                    .putString(Operations.F_BATCH_ID, form.text("batchId"))
                    .putString(Operations.F_REASON, form.text("reason")));
            showText(out, "批次 " + p.getString(Operations.F_BATCH_ID)
                    + " 狀態 " + p.getString(Operations.F_STATUS_FILTER));
        });
        Button execute = action("執行銷毀（不可逆）", () -> {
            Payload p = client.request(Protocol.MSG_DESTRUCTION_EXECUTE,
                    Payload.create().putString(Operations.F_BATCH_ID, form.text("batchId")));
            showText(out, "執行完成 銷毀 " + p.getLongOr(Operations.F_AMOUNT_MINOR, 0)
                    + " 失敗 " + p.getLongOr(Operations.F_TOTAL_LEN, 0));
        });
        return pane(form, out, list, request, approve, cancel, execute);
    }

    // ---------- 本地租戶授權 ----------

    private VBox tenantTab() {
        Form form = new Form()
                .field("tenantId", "租戶識別", "")
                .field("note", "備註", "")
                .field("username", "使用者（授權用）", "");
        ListView<String> out = new ListView<>();
        Button list = action("租戶清單（ADMIN）", () -> {
            Payload p = client.request(Protocol.MSG_TENANT_LIST_LOCAL, Payload.create());
            showLines(out, p, Operations.F_LINE);
        });
        Button grant = action("授予租戶（ADMIN）", () -> {
            client.request(Protocol.MSG_TENANT_GRANT, Payload.create()
                    .putString(Operations.F_TENANT_LOCAL_ID, form.text("tenantId"))
                    .putString(Operations.F_NOTE, form.text("note")));
            showText(out, "租戶已授予: " + form.text("tenantId"));
        });
        Button revoke = action("撤銷租戶（ADMIN）", () -> {
            client.request(Protocol.MSG_TENANT_REVOKE, Payload.create()
                    .putString(Operations.F_TENANT_LOCAL_ID, form.text("tenantId")));
            showText(out, "租戶已撤銷: " + form.text("tenantId"));
        });
        Button grantUser = action("授予使用者（ADMIN）", () -> {
            client.request(Protocol.MSG_TENANT_GRANT_USER, Payload.create()
                    .putString(Protocol.F_USERNAME, form.text("username"))
                    .putString(Operations.F_TENANT_LOCAL_ID, form.text("tenantId"))
                    .putBool(Operations.F_ENABLED, true));
            showText(out, "使用者已授予租戶");
        });
        Button revokeUser = action("撤銷使用者（ADMIN）", () -> {
            client.request(Protocol.MSG_TENANT_GRANT_USER, Payload.create()
                    .putString(Protocol.F_USERNAME, form.text("username"))
                    .putString(Operations.F_TENANT_LOCAL_ID, form.text("tenantId"))
                    .putBool(Operations.F_ENABLED, false));
            showText(out, "使用者租戶授權已撤銷");
        });
        return pane(form, out, list, grant, revoke, grantUser, revokeUser);
    }
}
