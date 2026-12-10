package com.ledger.controller.voucher;

import com.ledger.controller.TabHost;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.FtsDao;
import com.ledger.dao.VoucherDao;
import com.ledger.model.Account;
import com.ledger.model.OperatorRole;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.AttachmentService;
import com.ledger.service.VoucherService;
import com.ledger.util.MoneyUtil;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.fxml.FXML;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Modality;
import javafx.stage.Stage;

import java.io.File;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 傳票錄入與過帳分頁，以及全文檢索分頁。
 * 兩個 FXML（voucher-tab.fxml、search-tab.fxml）共用此控制器類別，
 * 各自建立一個實例；initialize() 會依實際注入的 @FXML 欄位決定初始化範圍。
 */
public class VoucherTabController {

    @FXML private TableView<Voucher> voucherTable;
    @FXML private TableColumn<Voucher, String> colVoucherNo;
    @FXML private TableColumn<Voucher, String> colVoucherDate;
    @FXML private TableColumn<Voucher, String> colSummary;
    @FXML private TableColumn<Voucher, String> colStatus;
    @FXML private TableColumn<Voucher, String> colPreparer;
    @FXML private TableColumn<Voucher, String> colReviewer;
    @FXML private TableColumn<Voucher, String> colTotalDebit;
    @FXML private TableColumn<Voucher, String> colTotalCredit;
    @FXML private TableColumn<Voucher, String> colReversedId;

    @FXML private TableView<VoucherEntry> entryTable;
    @FXML private TableColumn<VoucherEntry, String> colEntryLine;
    @FXML private TableColumn<VoucherEntry, String> colEntryCode;
    @FXML private TableColumn<VoucherEntry, String> colEntryName;
    @FXML private TableColumn<VoucherEntry, String> colEntryMemo;
    @FXML private TableColumn<VoucherEntry, String> colEntryDebit;
    @FXML private TableColumn<VoucherEntry, String> colEntryCredit;

    @FXML private ComboBox<String> voucherStatusFilter;
    @FXML private TextField voucherKeywordFilter;

    @FXML private TextField ftsField;
    @FXML private TableView<Voucher> ftsTable;
    @FXML private TableColumn<Voucher, String> colFtsDate;
    @FXML private TableColumn<Voucher, String> colFtsNo;
    @FXML private TableColumn<Voucher, String> colFtsSummary;
    @FXML private TableColumn<Voucher, String> colFtsStatus;
    @FXML private TableColumn<Voucher, String> colFtsAmount;

    private TabHost host;

    private VoucherService voucherService;
    private VoucherDao voucherDao;
    private AccountDao accountDao;
    private FiscalPeriodDao periodDao;
    private AuditDao auditDao;
    private AttachmentService attachmentService;
    private FtsDao ftsDao;

    public void setHost(TabHost host) {
        this.host = host;
    }

    @FXML
    public void initialize() {
        voucherDao = new VoucherDao();
        accountDao = new AccountDao();
        periodDao = new FiscalPeriodDao();
        auditDao = new AuditDao();
        voucherService = new VoucherService(voucherDao, periodDao, auditDao);
        attachmentService = new AttachmentService();
        ftsDao = new FtsDao();

        if (voucherTable != null) {
            initVoucherColumns();
            voucherStatusFilter.setItems(FXCollections.observableArrayList("ALL", "DRAFT", "POSTED", "VOID"));
            voucherStatusFilter.setValue("ALL");
            voucherStatusFilter.valueProperty().addListener((o, ov, nv) -> loadVouchers());
        }
        if (ftsTable != null) {
            initFtsColumns();
        }
    }

    private void initVoucherColumns() {
        colVoucherNo.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().voucherNo()));
        colVoucherDate.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().voucherDate()));
        colSummary.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().summary()));
        colStatus.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().status()));
        colPreparer.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().preparer()));
        colReviewer.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().reviewer() == null ? "-" : d.getValue().reviewer()));
        colTotalDebit.setCellValueFactory(d -> new SimpleStringProperty(MoneyUtil.format(d.getValue().totalDebitMinor())));
        colTotalCredit.setCellValueFactory(d -> new SimpleStringProperty(MoneyUtil.format(d.getValue().totalCreditMinor())));
        colReversedId.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().reversedId() == null ? "" : "沖銷 #" + d.getValue().reversedId()));

        colEntryLine.setCellValueFactory(d -> new SimpleStringProperty(String.valueOf(d.getValue().lineNo())));
        colEntryCode.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().accountCode()));
        colEntryName.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().accountName()));
        colEntryMemo.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().memo()));
        colEntryDebit.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().debitMinor() > 0 ? MoneyUtil.format(d.getValue().debitMinor()) : ""));
        colEntryCredit.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().creditMinor() > 0 ? MoneyUtil.format(d.getValue().creditMinor()) : ""));

        voucherTable.getSelectionModel().selectedItemProperty().addListener((obs, oldV, newV) -> {
            if (newV != null) {
                entryTable.setItems(FXCollections.observableArrayList(newV.entries()));
            } else {
                entryTable.getItems().clear();
            }
        });

        // 雙擊草稿傳票可直接開啟編輯
        voucherTable.setOnMouseClicked(event -> {
            if (event.getClickCount() == 2) {
                onEditVoucher();
            }
        });
    }

    private void initFtsColumns() {
        colFtsDate.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().voucherDate()));
        colFtsNo.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().voucherNo()));
        colFtsSummary.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().summary()));
        colFtsStatus.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().status()));
        colFtsAmount.setCellValueFactory(d -> new SimpleStringProperty(MoneyUtil.format(d.getValue().totalDebitMinor())));
    }

    @FXML
    public void loadVouchers() {
        if (voucherTable == null) {
            return;
        }
        try (java.sql.Connection conn = com.ledger.config.DbManager.get()) {
            String status = voucherStatusFilter.getValue();
            String keyword = voucherKeywordFilter.getText();
            List<Voucher> list = voucherDao.findAll(conn, status, null, null, keyword);
            voucherTable.setItems(FXCollections.observableArrayList(list));
            if (!list.isEmpty()) {
                voucherTable.getSelectionModel().select(0);
            } else {
                entryTable.getItems().clear();
            }
        } catch (SQLException e) {
            host.showError("載入傳票清單失敗", e.getMessage());
        }
    }

    @FXML
    public void onNewVoucher() {
        OperatorRole role = OperatorRole.resolve(host.getOperator());
        // 白名單：僅 MAKER 可建立傳票；ADMIN、CHECKER、AUDITOR 皆拒絕（服務層亦會擋下）。
        if (role != OperatorRole.MAKER) { host.showWarn("權限不足", "僅記帳員（制單人）可建立傳票。"); return; }
        openVoucherEditorDialog(null);
    }

    @FXML
    public void onEditVoucher() {
        Voucher selected = voucherTable.getSelectionModel().getSelectedItem();
        if (selected == null) {
            host.showWarn("提示", "請先選取要修改的草稿傳票");
            return;
        }
        if (!"DRAFT".equalsIgnoreCase(selected.status())) {
            host.showWarn("提示", "僅草稿狀態的傳票可以修改。已過帳憑證請使用紅字沖銷。");
            return;
        }
        OperatorRole role = OperatorRole.resolve(host.getOperator());
        // 白名單：僅 MAKER 可修改草稿；ADMIN、CHECKER、AUDITOR 皆拒絕。
        if (role != OperatorRole.MAKER) {
            host.showWarn("權限不足", "僅記帳員（制單人）可修改草稿傳票。");
            return;
        }
        openVoucherEditorDialog(selected);
    }

    @FXML
    public void onPostVoucher() {
        Voucher selected = voucherTable.getSelectionModel().getSelectedItem();
        if (selected == null) {
            host.showWarn("提示", "請先選取要過帳的傳票");
            return;
        }

        String operator = host.getOperator();
        OperatorRole role = OperatorRole.resolve(operator);
        // 白名單：僅 CHECKER 可審核過帳；MAKER、ADMIN、AUDITOR 皆拒絕。
        if (role != OperatorRole.CHECKER) { host.showWarn("權限不足", "僅會計師（審核人）可執行審核過帳。"); return; }
        try {
            voucherService.post(selected.id(), operator);
            host.showInfo("過帳成功", "傳票 " + selected.voucherNo() + " 已成功過帳！\n審核人: " + operator);
            loadVouchers();
            host.refreshReports();
            host.refreshAudits();
        } catch (Exception e) {
            host.showError("過帳受阻", e.getMessage());
        }
    }

    @FXML
    public void onReverseVoucher() {
        Voucher selected = voucherTable.getSelectionModel().getSelectedItem();
        if (selected == null) {
            host.showWarn("提示", "請先選取要沖銷的已過帳傳票");
            return;
        }

        TextInputDialog dialog = new TextInputDialog("更正分錄/原分錄登打錯誤");
        dialog.setTitle("紅字沖銷");
        dialog.setHeaderText("針對傳票 " + selected.voucherNo() + " 進行紅字沖銷（原憑證保留，產生對沖憑證）");
        dialog.setContentText("沖銷原因:");
        dialog.showAndWait().ifPresent(reason -> {
            try {
                Voucher revDraft = voucherService.reverse(selected.id(), reason, host.getOperator());
                host.showInfo("沖銷成功", "已產生對沖傳票草稿: " + revDraft.voucherNo() + "\n摘要: " + revDraft.summary());
                loadVouchers();
                host.refreshAudits();
            } catch (Exception e) {
                host.showError("沖銷失敗", e.getMessage());
            }
        });
    }

    @FXML
    public void onDeleteVoucher() {
        Voucher selected = voucherTable.getSelectionModel().getSelectedItem();
        if (selected == null) {
            host.showWarn("提示", "請先選取要刪除的草稿傳票");
            return;
        }

        Alert confirm = new Alert(Alert.AlertType.CONFIRMATION, "確定要刪除傳票 " + selected.voucherNo() + " 嗎？", ButtonType.YES, ButtonType.NO);
        confirm.showAndWait().ifPresent(res -> {
            if (res == ButtonType.YES) {
                try {
                    voucherService.deleteDraft(selected.id(), host.getOperator());
                    host.showInfo("刪除完成", "已刪除傳票: " + selected.voucherNo());
                    loadVouchers();
                    host.refreshAudits();
                } catch (Exception e) {
                    host.showError("刪除失敗", e.getMessage());
                }
            }
        });
    }

    private void openVoucherEditorDialog(Voucher existing) {
        Stage stage = new Stage();
        stage.initModality(Modality.APPLICATION_MODAL);
        stage.setTitle(existing == null ? "新增會計傳票" : "修改草稿傳票");

        VBox root = new VBox(12);
        root.setPadding(new Insets(16));

        GridPane headerGrid = new GridPane();
        headerGrid.setHgap(10);
        headerGrid.setVgap(8);

        DatePicker datePicker = new DatePicker(existing == null ? LocalDate.now() : LocalDate.parse(existing.voucherDate()));
        TextField summaryField = new TextField(existing == null ? "" : existing.summary());
        summaryField.setPromptText("例如：銷售商品取得現金");
        TextField preparerField = new TextField(existing == null ? host.getOperator() : existing.preparer()); preparerField.setDisable(true);

        headerGrid.add(new Label("傳票日期:"), 0, 0);
        headerGrid.add(datePicker, 1, 0);
        headerGrid.add(new Label("制單人:"), 2, 0);
        headerGrid.add(preparerField, 3, 0);
        headerGrid.add(new Label("傳票摘要:"), 0, 1);
        headerGrid.add(summaryField, 1, 1, 3, 1);

        TableView<EditableEntry> table = new TableView<>();
        ObservableList<EditableEntry> entryList = FXCollections.observableArrayList();

        List<Account> allAccounts = new ArrayList<>();
        try {
            allAccounts = accountDao.findAll();
        } catch (SQLException ignored) {
        }

        TableColumn<EditableEntry, String> colAcc = new TableColumn<>("會計科目");
        colAcc.setPrefWidth(220);
        List<Account> finalAllAccounts = allAccounts;
        colAcc.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().getAccountDisplay()));

        TableColumn<EditableEntry, String> colMemo = new TableColumn<>("分錄摘要/備註");
        colMemo.setPrefWidth(200);
        colMemo.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().memo));

        TableColumn<EditableEntry, String> colDebit = new TableColumn<>("借方金額");
        colDebit.setPrefWidth(120);
        colDebit.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().debit.compareTo(BigDecimal.ZERO) > 0 ? MoneyUtil.format(d.getValue().debit) : ""));

        TableColumn<EditableEntry, String> colCredit = new TableColumn<>("貸方金額");
        colCredit.setPrefWidth(120);
        colCredit.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().credit.compareTo(BigDecimal.ZERO) > 0 ? MoneyUtil.format(d.getValue().credit) : ""));

        table.getColumns().addAll(colAcc, colMemo, colDebit, colCredit);
        table.setItems(entryList);

        if (existing != null) {
            for (VoucherEntry e : existing.entries()) {
                Account acc = finalAllAccounts.stream().filter(a -> a.id().equals(e.accountId())).findFirst().orElse(null);
                entryList.add(new EditableEntry(acc, e.memo(), e.debit(), e.credit()));
            }
        } else {
            if (finalAllAccounts.size() >= 2) {
                entryList.add(new EditableEntry(finalAllAccounts.get(0), "收取現金", new BigDecimal("1000.00"), BigDecimal.ZERO));
                entryList.add(new EditableEntry(finalAllAccounts.get(15), "銷貨收入", BigDecimal.ZERO, new BigDecimal("1000.00")));
            }
        }

        Label balanceLabel = new Label();
        Runnable updateBalance = () -> {
            BigDecimal totalDebit = entryList.stream().map(e -> e.debit).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal totalCredit = entryList.stream().map(e -> e.credit).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal diff = totalDebit.subtract(totalCredit);
            if (totalDebit.compareTo(totalCredit) == 0 && entryList.size() >= 2 && totalDebit.compareTo(BigDecimal.ZERO) > 0) {
                balanceLabel.setText(String.format("✔ 借貸平衡：借方 %s = 貸方 %s（分錄數：%d）", MoneyUtil.format(totalDebit), MoneyUtil.format(totalCredit), entryList.size()));
                balanceLabel.setStyle("-fx-text-fill: #166534; -fx-font-weight: bold; -fx-background-color: #dcfce7; -fx-padding: 6px 12px; -fx-background-radius: 4px;");
            } else {
                balanceLabel.setText(String.format("✖ 借貸不平衡：借方 %s / 貸方 %s (差額: %s)", MoneyUtil.format(totalDebit), MoneyUtil.format(totalCredit), MoneyUtil.format(diff)));
                balanceLabel.setStyle("-fx-text-fill: #991b1b; -fx-font-weight: bold; -fx-background-color: #fee2e2; -fx-padding: 6px 12px; -fx-background-radius: 4px;");
            }
        };
        updateBalance.run();

        Button btnAddEntry = new Button("+ 新增分錄");
        btnAddEntry.setOnAction(e -> {
            showEntryEditDialog(finalAllAccounts, null, newEntry -> {
                entryList.add(newEntry);
                updateBalance.run();
            });
        });

        Button btnRemoveEntry = new Button("- 移除選取");
        btnRemoveEntry.setOnAction(e -> {
            EditableEntry sel = table.getSelectionModel().getSelectedItem();
            if (sel != null) {
                entryList.remove(sel);
                updateBalance.run();
            }
        });

        HBox entryBtnBox = new HBox(8, btnAddEntry, btnRemoveEntry);

        Button btnSave = new Button("儲存草稿");
        btnSave.getStyleClass().add("button-success");
        btnSave.setOnAction(e -> {
            if (datePicker.getValue() == null) {
                host.showWarn("提示", "請選擇傳票日期");
                return;
            }
            if (summaryField.getText().trim().isEmpty()) {
                host.showWarn("提示", "請輸入傳票摘要");
                return;
            }
            if (entryList.size() < 2) {
                host.showWarn("提示", "複式簿記至少需兩筆分錄");
                return;
            }

            List<VoucherEntry> entries = new ArrayList<>();
            int line = 1;
            for (EditableEntry ee : entryList) {
                if (ee.account == null) {
                    host.showWarn("提示", "分錄科目不可為空");
                    return;
                }
                entries.add(new VoucherEntry(line++, ee.account.id(), ee.memo, ee.debit, ee.credit));
            }

            try {
                if (existing == null) {
                    voucherService.createDraft(datePicker.getValue().toString(), summaryField.getText(), preparerField.getText(), entries);
                    host.showInfo("成功", "已成功建立傳票草稿！");
                } else {
                    voucherService.updateDraft(existing.id(), datePicker.getValue().toString(), summaryField.getText(), preparerField.getText(), entries);
                    host.showInfo("成功", "已更新傳票草稿！");
                }
                stage.close();
                loadVouchers();
                host.refreshAudits();
            } catch (Exception ex) {
                host.showError("儲存失敗", ex.getMessage());
            }
        });

        Button btnCancel = new Button("取消");
        btnCancel.setOnAction(e -> stage.close());
        HBox bottomBox = new HBox(12, btnSave, btnCancel);
        bottomBox.setAlignment(Pos.CENTER_RIGHT);

        root.getChildren().addAll(headerGrid, entryBtnBox, table, balanceLabel, bottomBox);
        stage.setScene(new Scene(root, 720, 520));
        stage.showAndWait();
    }

    private void showEntryEditDialog(List<Account> accounts, EditableEntry initial, java.util.function.Consumer<EditableEntry> onSave) {
        Stage stage = new Stage();
        stage.initModality(Modality.APPLICATION_MODAL);
        stage.setTitle(initial == null ? "新增分錄" : "修改分錄");

        GridPane grid = new GridPane();
        grid.setPadding(new Insets(16));
        grid.setHgap(10);
        grid.setVgap(10);

        ComboBox<Account> accCombo = new ComboBox<>(FXCollections.observableArrayList(accounts));
        accCombo.setCellFactory(lv -> new ListCell<>() {
            @Override
            protected void updateItem(Account item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? "" : item.getDisplayName());
            }
        });
        accCombo.setButtonCell(new ListCell<>() {
            @Override
            protected void updateItem(Account item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? "" : item.getDisplayName());
            }
        });
        if (!accounts.isEmpty()) accCombo.setValue(accounts.get(0));

        TextField memoField = new TextField();
        TextField debitField = new TextField("0.00");
        TextField creditField = new TextField("0.00");

        grid.add(new Label("會計科目:"), 0, 0);
        grid.add(accCombo, 1, 0);
        grid.add(new Label("備註摘要:"), 0, 1);
        grid.add(memoField, 1, 1);
        grid.add(new Label("借方金額:"), 0, 2);
        grid.add(debitField, 1, 2);
        grid.add(new Label("貸方金額:"), 0, 3);
        grid.add(creditField, 1, 3);

        Button btnOk = new Button("確認");
        btnOk.setOnAction(e -> {
            try {
                BigDecimal d = new BigDecimal(debitField.getText().trim().replace(",", ""));
                BigDecimal c = new BigDecimal(creditField.getText().trim().replace(",", ""));
                if (d.compareTo(BigDecimal.ZERO) > 0 && c.compareTo(BigDecimal.ZERO) > 0) {
                    host.showWarn("提示", "同一分錄不可同時有借方與貸方金額");
                    return;
                }
                if (d.compareTo(BigDecimal.ZERO) == 0 && c.compareTo(BigDecimal.ZERO) == 0) {
                    host.showWarn("提示", "借方或貸方金額必須有一方大於 0");
                    return;
                }
                onSave.accept(new EditableEntry(accCombo.getValue(), memoField.getText().trim(), d, c));
                stage.close();
            } catch (Exception ex) {
                host.showError("輸入格式錯誤", "請輸入正確的金額數值");
            }
        });

        Button btnCancel = new Button("取消");
        btnCancel.setOnAction(e -> stage.close());
        HBox box = new HBox(8, btnOk, btnCancel);
        box.setAlignment(Pos.CENTER_RIGHT);
        grid.add(box, 1, 4);

        stage.setScene(new Scene(grid, 380, 240));
        stage.showAndWait();
    }

    @FXML
    public void onFtsSearch() {
        String query = ftsField.getText();
        if (query == null || query.trim().isEmpty()) {
            ftsTable.getItems().clear();
            return;
        }

        try {
            List<Voucher> list = ftsDao.search(query.trim());
            ftsTable.setItems(FXCollections.observableArrayList(list));
            host.setStatus("全文檢索找到 " + list.size() + " 筆符合傳票（SQLite FTS5 加速）");
        } catch (SQLException e) {
            host.showError("全文檢索異常", e.getMessage());
        }
    }

    @FXML
    public void onManageAttachments() {
        Voucher selected = voucherTable.getSelectionModel().getSelectedItem();
        if (selected == null) {
            host.showWarn("請先選取", "請先選擇一張傳票再管理原始憑證。");
            return;
        }
        try {
            var list = attachmentService.listByVoucher(selected.id());
            StringBuilder sb = new StringBuilder();
            sb.append("傳票 ").append(selected.voucherNo()).append(" 的原始憑證附件\n\n");
            if (list.isEmpty()) {
                sb.append("（尚無附件）\n");
            } else {
                for (var a : list) {
                    sb.append("#").append(a.id()).append("  ")
                      .append(a.fileName()).append("  (")
                      .append(a.fileSize()).append(" bytes)  ")
                      .append(a.uploadedBy()).append("  ")
                      .append(a.uploadedAt()).append("\n");
                }
            }
            sb.append("\n請選擇操作：");

            Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
            alert.setTitle("原始憑證");
            alert.setHeaderText(sb.toString());
            ButtonType upload = new ButtonType("上傳附件");
            ButtonType openDir = new ButtonType("開啟資料夾");
            ButtonType del = new ButtonType("刪除所選附件");
            ButtonType cancel = new ButtonType("關閉", ButtonBar.ButtonData.CANCEL_CLOSE);
            alert.getButtonTypes().setAll(upload, openDir, del, cancel);

            var result = alert.showAndWait();
            if (result.isEmpty() || result.get() == cancel) return;

            if (result.get() == upload) {
                FileChooser chooser = new FileChooser();
                chooser.setTitle("選擇原始憑證檔案（PDF / 圖片）");
                chooser.getExtensionFilters().addAll(
                        new FileChooser.ExtensionFilter("文件與圖片", "*.pdf", "*.png", "*.jpg", "*.jpeg", "*.gif"),
                        new FileChooser.ExtensionFilter("所有檔案", "*.*")
                );
                File file = chooser.showOpenDialog(voucherTable.getScene().getWindow());
                if (file != null) {
                    attachmentService.addAttachment(selected.id(), file.toPath(), null, host.getOperator());
                    host.showInfo("上傳成功", "已掛載原始憑證：\n" + file.getName());
                    host.setStatus("已上傳原始憑證至傳票 " + selected.voucherNo());
                }
            } else if (result.get() == openDir) {
                Path dir = Paths.get("attachments");
                if (!Files.exists(dir)) Files.createDirectories(dir);
                if (java.awt.Desktop.isDesktopSupported()) {
                    java.awt.Desktop.getDesktop().open(dir.toFile());
                } else {
                    host.showInfo("附件目錄", dir.toAbsolutePath().toString());
                }
            } else if (result.get() == del) {
                if (list.isEmpty()) {
                    host.showWarn("無附件", "此傳票尚無附件可刪除。");
                    return;
                }
                TextInputDialog dialog = new TextInputDialog();
                dialog.setTitle("刪除附件");
                dialog.setHeaderText("請輸入要刪除的附件編號（id）");
                dialog.setContentText("附件 ID:");
                dialog.showAndWait().ifPresent(idStr -> {
                    try {
                        long id = Long.parseLong(idStr.trim());
                        attachmentService.deleteAttachment(id, host.getOperator());
                        host.showInfo("已刪除", "附件 #" + id + " 已刪除");
                    } catch (Exception ex) {
                        host.showError("刪除失敗", ex.getMessage());
                    }
                });
            }
        } catch (Exception e) {
            host.showError("原始憑證操作失敗", e.getMessage());
        }
    }

    public static class EditableEntry {
        public Account account;
        public String memo;
        public BigDecimal debit;
        public BigDecimal credit;

        public EditableEntry(Account account, String memo, BigDecimal debit, BigDecimal credit) {
            this.account = account;
            this.memo = memo == null ? "" : memo;
            this.debit = debit == null ? BigDecimal.ZERO : debit;
            this.credit = credit == null ? BigDecimal.ZERO : credit;
        }

        public String getAccountDisplay() {
            return account == null ? "" : account.getDisplayName();
        }
    }
}
