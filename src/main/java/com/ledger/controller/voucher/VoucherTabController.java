package com.ledger.controller.voucher;

import com.ledger.config.SessionContext;
import com.ledger.controller.TabHost;
import com.ledger.dao.AccountDao;
import com.ledger.dao.AuditDao;
import com.ledger.dao.CustodyDao.CustodyRecord;
import com.ledger.dao.FiscalPeriodDao;
import com.ledger.dao.FtsDao;
import com.ledger.dao.VoucherDao;
import com.ledger.model.Account;
import com.ledger.model.OperatorRole;
import com.ledger.model.Voucher;
import com.ledger.model.Voucher.VoucherKind;
import com.ledger.model.VoucherEntry;
import com.ledger.service.AdjustmentService;
import com.ledger.service.AttachmentService;
import com.ledger.service.CustodyService;
import com.ledger.service.OciSourceService;
import com.ledger.service.SignatureImageService;
import com.ledger.service.VoucherExportService;
import com.ledger.service.VoucherPdfExportService;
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
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Modality;
import javafx.stage.Stage;

import java.io.ByteArrayInputStream;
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
    @FXML private TableColumn<Voucher, String> colVoucherName;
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

    @FXML private ImageView preparerSignatureImage;
    @FXML private ImageView reviewerSignatureImage;
    @FXML private Label signatureStatusLabel;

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
    private VoucherExportService exportService;
    private VoucherPdfExportService pdfExportService;
    private CustodyService custodyService;
    private AdjustmentService adjustmentService;
    private OciSourceService ociSourceService;
    private SignatureImageService signatureImageService;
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
        exportService = new VoucherExportService();
        pdfExportService = new VoucherPdfExportService();
        custodyService = new CustodyService();
        adjustmentService = new AdjustmentService();
        ociSourceService = new OciSourceService();
        signatureImageService = new SignatureImageService();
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
        if (colVoucherName != null) {
            colVoucherName.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().voucherName()));
        }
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
            refreshSignatureViews(newV);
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

    /**
     * K 批：顯示選取傳票的制單／審核簽名圖檔狀態。圖檔 bytes 與狀態
     * 由 {@link SignatureImageService#voucherSignatureViews(long)} 提供
     * （驗證通過才給圖）；未設定明示「未設定簽名圖檔」，竄改／遺失
     * 明示異常。內部簽核圖檔，不是政府 CA 電子簽章（FXML 明示）。
     */
    private void refreshSignatureViews(Voucher selected) {
        if (signatureStatusLabel == null) {
            return;
        }
        if (selected == null) {
            preparerSignatureImage.setImage(null);
            reviewerSignatureImage.setImage(null);
            signatureStatusLabel.setText(SignatureImageService.NOT_SET_LABEL);
            return;
        }
        try {
            var views = signatureImageService.voucherSignatureViews(selected.id());
            StringBuilder sb = new StringBuilder();
            for (var view : views) {
                ImageView target = "PREPARER".equals(view.role())
                        ? preparerSignatureImage : reviewerSignatureImage;
                target.setImage(view.imageBytes() == null ? null
                        : new Image(new ByteArrayInputStream(view.imageBytes())));
                String roleName = "PREPARER".equals(view.role()) ? "制單" : "審核";
                if (sb.length() > 0) {
                    sb.append("；");
                }
                sb.append(roleName).append("簽名：");
                if (!view.configured()) {
                    sb.append(SignatureImageService.NOT_SET_LABEL);
                } else if (view.status() == SignatureImageService.VerificationStatus.VERIFIED) {
                    sb.append(view.signerName()).append(" v").append(view.version())
                            .append("（已驗證）");
                } else {
                    sb.append(view.signerName()).append(" v").append(view.version())
                            .append("（").append(view.status()).append("：")
                            .append(view.message()).append("）");
                }
            }
            signatureStatusLabel.setText(sb.toString());
        } catch (Exception e) {
            preparerSignatureImage.setImage(null);
            reviewerSignatureImage.setImage(null);
            signatureStatusLabel.setText("簽名圖檔狀態載入失敗：" + e.getMessage());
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
            // 逾兩個月期限或必要附件規則（WARN）要求例外理由：提示輸入理由後以例外核准重試一次。
            if (e.getMessage() != null && e.getMessage().contains("例外理由")) {
                TextInputDialog reasonDialog = new TextInputDialog();
                reasonDialog.setTitle("例外核准");
                reasonDialog.setHeaderText(e.getMessage());
                reasonDialog.setContentText("例外理由（將寫入審計紀錄）:");
                reasonDialog.showAndWait().ifPresent(reason -> {
                    if (reason == null || reason.isBlank()) {
                        host.showWarn("提示", "未填寫例外理由，過帳已取消。");
                        return;
                    }
                    try {
                        voucherService.post(selected.id(), operator, reason.trim());
                        host.showInfo("過帳成功（例外核准）", "傳票 " + selected.voucherNo() + " 已過帳。\n例外理由已寫入審計紀錄。");
                        loadVouchers();
                        host.refreshReports();
                        host.refreshAudits();
                    } catch (Exception ex) {
                        host.showError("過帳受阻", ex.getMessage());
                    }
                });
                return;
            }
            host.showError("過帳受阻", e.getMessage());
        }
    }

    /**
     * 調整傳票過帳入口（G5）：選取調整分錄草稿後經
     * {@link AdjustmentService#postAdjustment} 過帳。CHECKER 與逾期例外理由
     * 由服務層強制，UI 只傳 SessionContext 目前操作者、不自做角色檢查；
     * 逾期要求例外理由時提示輸入並重試一次（比照一般過帳／年結作法）。
     */
    @FXML
    public void onPostAdjustment() {
        Voucher selected = voucherTable.getSelectionModel().getSelectedItem();
        if (selected == null) {
            host.showWarn("提示", "請先選取要過帳的調整傳票草稿");
            return;
        }
        String operator = SessionContext.getUser();
        try {
            adjustmentService.postAdjustment(selected.id(), operator);
            host.showInfo("調整傳票過帳成功",
                    "傳票 " + selected.voucherNo() + " 已成功過帳！\n審核人: " + operator);
            loadVouchers();
            host.refreshReports();
            host.refreshAudits();
        } catch (Exception e) {
            if (e.getMessage() != null && e.getMessage().contains("例外理由")) {
                TextInputDialog reasonDialog = new TextInputDialog();
                reasonDialog.setTitle("例外核准");
                reasonDialog.setHeaderText(e.getMessage());
                reasonDialog.setContentText("例外理由（將寫入審計紀錄）:");
                reasonDialog.showAndWait().ifPresent(reason -> {
                    if (reason == null || reason.isBlank()) {
                        host.showWarn("提示", "未填寫例外理由，調整傳票過帳已取消。");
                        return;
                    }
                    try {
                        adjustmentService.postAdjustment(selected.id(), operator, reason.trim());
                        host.showInfo("調整傳票過帳成功（例外核准）",
                                "傳票 " + selected.voucherNo() + " 已過帳。\n例外理由已寫入審計紀錄。");
                        loadVouchers();
                        host.refreshReports();
                        host.refreshAudits();
                    } catch (Exception ex) {
                        host.showError("調整傳票過帳受阻", ex.getMessage());
                    }
                });
                return;
            }
            host.showError("調整傳票過帳受阻", e.getMessage());
        }
    }

    /**
     * 應計收入／預收實現快速入口（AF 批）：選類型與借方科目
     * （應計收入：1122 應收帳款／1125 合約資產；預收實現：
     * 2135 合約負債／2130 預收款項）帶入調整草稿。UI 僅入口與帶入，
     * MAKER 建草稿與職責分離由服務層強制；過帳走既有調整傳票過帳。
     */
    @FXML
    public void onAccruedAdjustment() {
        String operator = host.getOperator();
        if (OperatorRole.resolve(operator) != OperatorRole.MAKER) {
            host.showWarn("權限不足", "僅記帳員（制單人）可建立應計／預收調整草稿。");
            return;
        }
        try {
            List<Account> accounts = accountDao.findAll();
            List<Account> revenueAccounts = accounts.stream()
                    .filter(a -> "REVENUE".equals(a.type()) && a.isLeaf() && a.enabled())
                    .toList();
            ComboBox<String> typeCombo = new ComboBox<>(FXCollections.observableArrayList(
                    "應計收入", "預收收入實現"));
            typeCombo.setValue("應計收入");
            ComboBox<String> debitCombo = new ComboBox<>();
            Runnable refreshDebit = () -> {
                List<String> options = "應計收入".equals(typeCombo.getValue())
                        ? List.of(AdjustmentService.DEFAULT_RECEIVABLE_CODE + " 應收帳款（無條件收款權）",
                                  AdjustmentService.DEFAULT_CONTRACT_ASSET_CODE + " 合約資產（未具無條件收款權）")
                        : List.of(AdjustmentService.DEFAULT_CONTRACT_LIABILITY_CODE + " 合約負債",
                                  "2130 預收款項（非合約負債部分）");
                debitCombo.setItems(FXCollections.observableArrayList(options));
                debitCombo.setValue(options.get(0));
            };
            refreshDebit.run();
            typeCombo.valueProperty().addListener((o, ov, nv) -> refreshDebit.run());
            ComboBox<Account> revenueCombo = new ComboBox<>(
                    FXCollections.observableArrayList(revenueAccounts));
            revenueCombo.setConverter(new javafx.util.StringConverter<>() {
                @Override public String toString(Account a) {
                    return a == null ? "" : a.code() + " " + a.name();
                }
                @Override public Account fromString(String s) { return null; }
            });
            if (!revenueAccounts.isEmpty()) {
                revenueCombo.setValue(revenueAccounts.get(0));
            }
            DatePicker datePicker = new DatePicker(LocalDate.now());
            TextField amountField = new TextField();
            amountField.setPromptText("金額（元）");
            TextField descField = new TextField();
            descField.setPromptText("說明（選填）");

            GridPane grid = new GridPane();
            grid.setHgap(10);
            grid.setVgap(8);
            grid.setPadding(new Insets(12));
            grid.addRow(0, new Label("調整類型:"), typeCombo);
            grid.addRow(1, new Label("借方科目:"), debitCombo);
            grid.addRow(2, new Label("收入科目:"), revenueCombo);
            grid.addRow(3, new Label("傳票日期:"), datePicker);
            grid.addRow(4, new Label("金額（元）:"), amountField);
            grid.addRow(5, new Label("說明:"), descField);

            Dialog<ButtonType> dialog = new Dialog<>();
            dialog.setTitle("應計／預收調整草稿");
            dialog.setHeaderText("建立調整草稿（MAKER 制單，CHECKER 以「調整傳票過帳」審核）");
            dialog.getDialogPane().setContent(grid);
            dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
            dialog.showAndWait().ifPresent(button -> {
                if (button != ButtonType.OK) {
                    return;
                }
                try {
                    if (revenueCombo.getValue() == null || datePicker.getValue() == null) {
                        host.showWarn("提示", "請選取收入科目與傳票日期");
                        return;
                    }
                    String debitCode = debitCombo.getValue().substring(0, 4);
                    long amountMinor = MoneyUtil.toMinor(amountField.getText().trim());
                    Voucher created = "應計收入".equals(typeCombo.getValue())
                            ? adjustmentService.createAccruedRevenueDraft(
                                    datePicker.getValue().toString(), operator, debitCode,
                                    revenueCombo.getValue().code(), amountMinor, descField.getText())
                            : adjustmentService.createUnearnedRevenueDraft(
                                    datePicker.getValue().toString(), operator, debitCode,
                                    revenueCombo.getValue().code(), amountMinor, descField.getText());
                    host.showInfo("調整草稿已建立",
                            "傳票 " + created.voucherNo() + "（" + typeCombo.getValue()
                                    + "）已建立為草稿，請由 CHECKER 審核過帳。");
                    loadVouchers();
                    host.refreshAudits();
                } catch (Exception e) {
                    host.showError("建立調整草稿失敗", e.getMessage());
                }
            });
        } catch (Exception e) {
            host.showError("應計／預收調整失敗", e.getMessage());
        }
    }


    /**
     * OCI 來源草稿入口（AR 批）：FVOCI 評價（3401）／外幣換算
     * （3402）／精算再衡量（3403）三來源輸入差額帶入草稿。評價、
     * 匯率與精算結果由使用者輸入，系統不取價、不判斷適用性；
     * MAKER 建草稿與職責分離由服務層強制，過帳走既有審核過帳。
     */
    @FXML
    public void onOciSource() {
        String operator = host.getOperator();
        if (OperatorRole.resolve(operator) != OperatorRole.MAKER) {
            host.showWarn("權限不足", "僅記帳員（制單人）可建立 OCI 分錄草稿。");
            return;
        }
        try {
            List<Account> counterpartyAccounts = accountDao.findAll().stream()
                    .filter(a -> a.isLeaf() && a.enabled() && !a.code().startsWith("34"))
                    .toList();
            ComboBox<String> sourceCombo = new ComboBox<>(FXCollections.observableArrayList(
                    "FVOCI評價（3401）", "外幣換算（3402）", "精算再衡量（3403）"));
            sourceCombo.setValue("FVOCI評價（3401）");
            TextField labelField = new TextField();
            ComboBox<Account> counterpartyCombo = new ComboBox<>(
                    FXCollections.observableArrayList(counterpartyAccounts));
            counterpartyCombo.setConverter(new javafx.util.StringConverter<>() {
                @Override public String toString(Account a) {
                    return a == null ? "" : a.code() + " " + a.name();
                }
                @Override public Account fromString(String str) { return null; }
            });
            if (!counterpartyAccounts.isEmpty()) {
                counterpartyCombo.setValue(counterpartyAccounts.get(0));
            }
            DatePicker datePicker = new DatePicker(LocalDate.now());
            Label labelCaption = new Label("資產標識:");
            Label fieldACaption = new Label("帳面金額（元）:");
            Label fieldBCaption = new Label("公允價值（元）:");
            Label fieldCCaption = new Label("新匯率:");
            TextField fieldA = new TextField();
            TextField fieldB = new TextField();
            TextField fieldC = new TextField();
            TextField descField = new TextField();
            descField.setPromptText("說明（選填）");
            Runnable refreshFields = () -> {
                String source = sourceCombo.getValue();
                if (source.startsWith("FVOCI")) {
                    labelCaption.setText("資產標識:");
                    fieldACaption.setText("帳面金額（元）:");
                    fieldBCaption.setText("公允價值（元）:");
                    fieldCCaption.setVisible(false);
                    fieldC.setVisible(false);
                } else if (source.startsWith("外幣")) {
                    labelCaption.setText("幣別／營運機構:");
                    fieldACaption.setText("外幣金額:");
                    fieldBCaption.setText("原匯率（TWD/單位）:");
                    fieldCCaption.setText("新匯率（TWD/單位）:");
                    fieldCCaption.setVisible(true);
                    fieldC.setVisible(true);
                } else {
                    labelCaption.setText("計畫標識:");
                    fieldACaption.setText("精算損益（元，正=利益）:");
                    fieldBCaption.setVisible(false);
                    fieldB.setVisible(false);
                    fieldCCaption.setVisible(false);
                    fieldC.setVisible(false);
                    return;
                }
                fieldBCaption.setVisible(true);
                fieldB.setVisible(true);
            };
            refreshFields.run();
            sourceCombo.valueProperty().addListener((o, ov, nv) -> refreshFields.run());

            GridPane grid = new GridPane();
            grid.setHgap(10);
            grid.setVgap(8);
            grid.setPadding(new Insets(12));
            grid.addRow(0, new Label("OCI 來源:"), sourceCombo);
            grid.addRow(1, labelCaption, labelField);
            grid.addRow(2, new Label("對方科目:"), counterpartyCombo);
            grid.addRow(3, new Label("傳票日期:"), datePicker);
            grid.addRow(4, fieldACaption, fieldA);
            grid.addRow(5, fieldBCaption, fieldB);
            grid.addRow(6, fieldCCaption, fieldC);
            grid.addRow(7, new Label("說明:"), descField);

            Dialog<ButtonType> dialog = new Dialog<>();
            dialog.setTitle("OCI 分錄草稿");
            dialog.setHeaderText("建立 OCI 草稿（MAKER 制單，CHECKER 審核過帳；"
                    + "評價／匯率／精算結果由使用者輸入，系統不取價、不判斷適用性）");
            dialog.getDialogPane().setContent(grid);
            dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
            dialog.showAndWait().ifPresent(button -> {
                if (button != ButtonType.OK) {
                    return;
                }
                try {
                    if (counterpartyCombo.getValue() == null || datePicker.getValue() == null) {
                        host.showWarn("提示", "請選取對方科目與傳票日期");
                        return;
                    }
                    String date = datePicker.getValue().toString();
                    String counterparty = counterpartyCombo.getValue().code();
                    String source = sourceCombo.getValue();
                    Voucher created;
                    if (source.startsWith("FVOCI")) {
                        created = ociSourceService.createFvociValuationDraft(
                                date, operator, labelField.getText(),
                                MoneyUtil.toMinor(fieldA.getText().trim()),
                                MoneyUtil.toMinor(fieldB.getText().trim()),
                                counterparty, descField.getText());
                    } else if (source.startsWith("外幣")) {
                        created = ociSourceService.createFxTranslationDraft(
                                date, operator, labelField.getText(),
                                new java.math.BigDecimal(fieldA.getText().trim()),
                                new java.math.BigDecimal(fieldB.getText().trim()),
                                new java.math.BigDecimal(fieldC.getText().trim()),
                                counterparty, descField.getText());
                    } else {
                        created = ociSourceService.createActuarialDraft(
                                date, operator, labelField.getText(),
                                MoneyUtil.toMinor(fieldA.getText().trim()),
                                counterparty, descField.getText());
                    }
                    host.showInfo("OCI 草稿已建立",
                            "傳票 " + created.voucherNo() + "（" + source
                                    + "）已建立為草稿，請由 CHECKER 審核過帳。");
                    loadVouchers();
                    host.refreshAudits();
                } catch (Exception e) {
                    host.showError("建立 OCI 草稿失敗", e.getMessage());
                }
            });
        } catch (Exception e) {
            host.showError("OCI 分錄失敗", e.getMessage());
        }
    }

    /**
     * 逾期草稿清單（AF 批）：建立超過
     * {@link VoucherService#OVERDUE_DRAFT_DAYS} 天仍未過帳的草稿唯讀清單；
     * 選取後跳轉至傳票清單該草稿。不自動作廢、不阻擋任何操作。
     */
    @FXML
    public void onOverdueDrafts() {
        try {
            List<VoucherService.OverdueDraft> overdue = voucherService.listOverdueDrafts();
            if (overdue.isEmpty()) {
                host.showInfo("逾期草稿",
                        "目前沒有建立超過 " + VoucherService.OVERDUE_DRAFT_DAYS + " 天未過帳的草稿。");
                return;
            }
            ListView<VoucherService.OverdueDraft> listView = new ListView<>(
                    FXCollections.observableArrayList(overdue));
            // AI 批：加寬清單，避免傳票號碼／摘要在預設寬度被截斷。
            listView.setPrefWidth(720);
            listView.setCellFactory(lv -> new ListCell<>() {
                @Override
                protected void updateItem(VoucherService.OverdueDraft item, boolean empty) {
                    super.updateItem(item, empty);
                    setText(empty || item == null ? null
                            : item.voucher().voucherNo() + "｜" + item.voucher().voucherDate()
                                    + "｜建立 " + item.ageDays() + " 天｜制單 "
                                    + item.voucher().preparer() + "｜" + item.voucher().summary());
                }
            });
            listView.getSelectionModel().select(0);
            Dialog<ButtonType> dialog = new Dialog<>();
            dialog.setTitle("逾期草稿清單");
            dialog.setHeaderText("建立超過 " + VoucherService.OVERDUE_DRAFT_DAYS
                    + " 天未過帳的草稿（唯讀提醒，不自動作廢）");
            dialog.getDialogPane().setContent(listView);
            dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
            dialog.showAndWait().ifPresent(button -> {
                VoucherService.OverdueDraft selected = listView.getSelectionModel().getSelectedItem();
                if (button == ButtonType.OK && selected != null) {
                    voucherStatusFilter.setValue("DRAFT");
                    loadVouchers();
                    voucherTable.getItems().stream()
                            .filter(v -> v.id() == selected.voucher().id())
                            .findFirst()
                            .ifPresent(v -> {
                                voucherTable.getSelectionModel().select(v);
                                voucherTable.scrollTo(v);
                            });
                }
            });
        } catch (Exception e) {
            host.showError("逾期草稿查詢失敗", e.getMessage());
        }
    }

    @FXML
    public void onExportVoucher() {
        Voucher selected = voucherTable.getSelectionModel().getSelectedItem();
        if (selected == null) {
            host.showWarn("提示", "請先選取要匯出的傳票");
            return;
        }
        FileChooser chooser = new FileChooser();
        chooser.setTitle("匯出傳票 " + selected.voucherNo());
        chooser.setInitialFileName(selected.voucherNo() + ".csv");
        chooser.getExtensionFilters().addAll(
                new FileChooser.ExtensionFilter("CSV", "*.csv"),
                new FileChooser.ExtensionFilter("Excel", "*.xlsx"));
        File file = chooser.showSaveDialog(voucherTable.getScene().getWindow());
        if (file == null) {
            return;
        }
        try {
            if (file.getName().toLowerCase().endsWith(".xlsx")) {
                exportService.exportVoucherXlsx(selected.id(), file.toPath());
            } else {
                exportService.exportVoucherCsv(selected.id(), file.toPath());
            }
            host.showInfo("匯出成功", "傳票 " + selected.voucherNo() + " 已匯出至:\n" + file.getAbsolutePath());
        } catch (Exception e) {
            host.showError("匯出失敗", e.getMessage());
        }
    }

    /**
     * AD：傳票列印 PDF（僅已過帳，服務層拒絕草稿／作廢）。
     * 列印為唯讀動作，沿用傳票檢視權限，不做角色檢查、不寫入資料。
     */
    @FXML
    public void onPrintVoucherPdf() {
        Voucher selected = voucherTable.getSelectionModel().getSelectedItem();
        if (selected == null) {
            host.showWarn("提示", "請先選取要列印的傳票");
            return;
        }
        FileChooser chooser = new FileChooser();
        chooser.setTitle("列印傳票 PDF " + selected.voucherNo());
        chooser.setInitialFileName(selected.voucherNo() + ".pdf");
        chooser.getExtensionFilters().add(
                new FileChooser.ExtensionFilter("PDF", "*.pdf"));
        File file = chooser.showSaveDialog(voucherTable.getScene().getWindow());
        if (file == null) {
            return;
        }
        try {
            pdfExportService.exportVoucherPdf(selected.id(), file.toPath());
            host.showInfo("列印 PDF 成功", "傳票 " + selected.voucherNo()
                    + " 已產生 PDF 至:\n" + file.getAbsolutePath());
        } catch (Exception e) {
            host.showError("列印 PDF 失敗", e.getMessage());
        }
    }

    /** E4：依日期區間批次匯出傳票（單一 xlsx／CSV，含公司名稱快照與 voucher_type）。 */
    @FXML
    public void onExportVouchersBatch() {
        javafx.scene.control.DatePicker startPicker =
                new javafx.scene.control.DatePicker(java.time.LocalDate.now().withDayOfMonth(1));
        javafx.scene.control.DatePicker endPicker =
                new javafx.scene.control.DatePicker(java.time.LocalDate.now());
        javafx.scene.control.Dialog<javafx.util.Pair<java.time.LocalDate, java.time.LocalDate>> dialog =
                new javafx.scene.control.Dialog<>();
        dialog.setTitle("批次匯出傳票");
        dialog.setHeaderText("選擇傳票日期區間（含起訖日），匯出為單一檔案（表頭列加明細列）");
        javafx.scene.layout.GridPane grid = new javafx.scene.layout.GridPane();
        grid.setHgap(10);
        grid.setVgap(10);
        grid.add(new javafx.scene.control.Label("起始日期:"), 0, 0);
        grid.add(startPicker, 1, 0);
        grid.add(new javafx.scene.control.Label("結束日期:"), 0, 1);
        grid.add(endPicker, 1, 1);
        dialog.getDialogPane().setContent(grid);
        dialog.getDialogPane().getButtonTypes().addAll(
                javafx.scene.control.ButtonType.OK, javafx.scene.control.ButtonType.CANCEL);
        dialog.setResultConverter(button -> button == javafx.scene.control.ButtonType.OK
                && startPicker.getValue() != null && endPicker.getValue() != null
                ? new javafx.util.Pair<>(startPicker.getValue(), endPicker.getValue()) : null);
        var range = dialog.showAndWait();
        if (range.isEmpty()) {
            return;
        }
        FileChooser chooser = new FileChooser();
        chooser.setTitle("批次匯出傳票");
        chooser.setInitialFileName("vouchers_" + range.get().getKey() + "_" + range.get().getValue() + ".csv");
        chooser.getExtensionFilters().addAll(
                new FileChooser.ExtensionFilter("CSV", "*.csv"),
                new FileChooser.ExtensionFilter("Excel", "*.xlsx"));
        File file = chooser.showSaveDialog(voucherTable.getScene().getWindow());
        if (file == null) {
            return;
        }
        try {
            int count = file.getName().toLowerCase().endsWith(".xlsx")
                    ? exportService.exportVouchersXlsx(range.get().getKey().toString(),
                            range.get().getValue().toString(), file.toPath())
                    : exportService.exportVouchersCsv(range.get().getKey().toString(),
                            range.get().getValue().toString(), file.toPath());
            host.showInfo("批次匯出完成", "共匯出 " + count + " 張傳票至:\n" + file.getAbsolutePath()
                    + (count == 0 ? "\n（區間內無傳票，檔案僅含表頭）" : ""));
        } catch (Exception e) {
            host.showError("批次匯出失敗", e.getMessage());
        }
    }

    @FXML
    public void onShowSignatures() {
        Voucher selected = voucherTable.getSelectionModel().getSelectedItem();
        if (selected == null) {
            host.showWarn("提示", "請先選取要查看的傳票");
            return;
        }
        try {
            var list = voucherService.listSignatures(selected.id());
            StringBuilder sb = new StringBuilder();
            sb.append("傳票 ").append(selected.voucherNo())
              .append("（").append(selected.voucherName()).append("）簽核歷程\n\n");
            if (list.isEmpty()) {
                sb.append("（尚無簽核紀錄：過帳時自動記錄制單人與審核人）\n");
            } else {
                for (var s : list) {
                    String roleName = switch (s.role()) {
                        case "PREPARER" -> "制單人";
                        case "REVIEWER" -> "審核人";
                        case "APPROVER" -> "核准人";
                        default -> s.role();
                    };
                    sb.append(roleName).append("：").append(s.signerName())
                      .append("（").append(s.signedAt()).append("）\n");
                }
            }
            Alert alert = new Alert(Alert.AlertType.INFORMATION);
            alert.setTitle("簽核歷程");
            alert.setHeaderText(sb.toString());
            alert.showAndWait();
        } catch (Exception e) {
            host.showError("查詢簽核歷程失敗", e.getMessage());
        }
    }

    @FXML
    public void onRecordApproval() {
        Voucher selected = voucherTable.getSelectionModel().getSelectedItem();
        if (selected == null) {
            host.showWarn("提示", "請先選取要核准的傳票");
            return;
        }
        if (!"POSTED".equalsIgnoreCase(selected.status())) {
            host.showWarn("提示", "僅已過帳傳票可記錄核准人。");
            return;
        }
        OperatorRole role = OperatorRole.resolve(host.getOperator());
        if (role != OperatorRole.CHECKER) {
            host.showWarn("權限不足", "僅會計師（審核人）可記錄核准人。");
            return;
        }
        TextInputDialog dialog = new TextInputDialog();
        dialog.setTitle("記錄核准人");
        dialog.setHeaderText("傳票 " + selected.voucherNo() + " 的第三簽核人（核准人）");
        dialog.setContentText("核准人姓名:");
        dialog.showAndWait().ifPresent(name -> {
            if (name == null || name.isBlank()) {
                host.showWarn("提示", "核准人姓名不可為空。");
                return;
            }
            try {
                voucherService.recordApproval(selected.id(), name.trim(), host.getOperator());
                host.showInfo("已記錄", "核准人 " + name.trim() + " 已記錄於傳票 " + selected.voucherNo());
                host.refreshAudits();
            } catch (Exception e) {
                host.showError("記錄核准人失敗", e.getMessage());
            }
        });
    }

    @FXML
    public void onRegisterCustody() {
        Voucher selected = voucherTable.getSelectionModel().getSelectedItem();
        if (selected == null) {
            host.showWarn("提示", "請先選取要登記保管的傳票");
            return;
        }
        openCustodyDialog(selected);
    }

    private void openCustodyDialog(Voucher voucher) {
        Stage stage = new Stage();
        stage.initModality(Modality.APPLICATION_MODAL);
        stage.setTitle("另行保管登記 — 傳票 " + voucher.voucherNo());

        VBox root = new VBox(10);
        root.setPadding(new Insets(16));

        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(8);
        TextField custodianField = new TextField(host.getOperator());
        TextField locationField = new TextField();
        locationField.setPromptText("例如：憑證櫃 A-3");
        DatePicker custodyDatePicker = new DatePicker(LocalDate.now());
        TextField custodyNoField = new TextField();
        custodyNoField.setPromptText("保管編號（有效列唯一），例如 CUS-2026-0001");
        TextField notesField = new TextField();
        notesField.setPromptText("備註（選填）");
        grid.add(new Label("保管人:"), 0, 0);
        grid.add(custodianField, 1, 0);
        grid.add(new Label("保管處所:"), 0, 1);
        grid.add(locationField, 1, 1);
        grid.add(new Label("保管日期:"), 0, 2);
        grid.add(custodyDatePicker, 1, 2);
        grid.add(new Label("保管編號:"), 0, 3);
        grid.add(custodyNoField, 1, 3);
        grid.add(new Label("備註:"), 0, 4);
        grid.add(notesField, 1, 4);

        ListView<String> recordList = new ListView<>();
        List<CustodyRecord> currentRecords = new ArrayList<>();
        Runnable refreshRecords = () -> {
            try {
                ObservableList<String> items = FXCollections.observableArrayList();
                currentRecords.clear();
                // 含作廢歷史顯示狀態（VOID 標示作廢理由）；調閱／更正由服務層把關
                for (CustodyRecord r : custodyService.listByVoucherIncludingVoid(voucher.id())) {
                    currentRecords.add(r);
                    items.add(r.custodyNo() + "｜" + r.custodian() + "｜" + r.storageLocation()
                            + "｜" + r.custodyDate()
                            + (r.isActive() ? "｜ACTIVE"
                                    : "｜VOID（已作廢：" + r.voidReason() + "）")
                            + "（id=" + r.id() + "）");
                }
                recordList.setItems(items);
            } catch (Exception e) {
                host.showError("查詢保管紀錄失敗", e.getMessage());
            }
        };
        refreshRecords.run();
        // 選取紀錄時以原資料預填欄位，作廢更正只需改錯處並填理由
        recordList.getSelectionModel().selectedIndexProperty().addListener((o, ov, nv) -> {
            int idx = nv.intValue();
            if (idx >= 0 && idx < currentRecords.size()) {
                CustodyRecord r = currentRecords.get(idx);
                custodianField.setText(r.custodian());
                locationField.setText(r.storageLocation());
                custodyDatePicker.setValue(LocalDate.parse(r.custodyDate()));
                custodyNoField.setText(r.custodyNo());
                notesField.setText(r.notes() == null ? "" : r.notes());
            }
        });

        Button btnRegister = new Button("登記保管");
        btnRegister.setOnAction(e -> {
            if (custodyDatePicker.getValue() == null) {
                host.showWarn("提示", "請選擇保管日期");
                return;
            }
            try {
                CustodyRecord created = custodyService.registerCustody(
                        voucher.id(), null,
                        custodianField.getText(), locationField.getText(),
                        custodyDatePicker.getValue().toString(), custodyNoField.getText(),
                        notesField.getText(), host.getOperator());
                host.showInfo("登記成功", "已登記另行保管：" + created.custodyNo());
                custodyNoField.clear();
                refreshRecords.run();
                host.refreshAudits();
            } catch (Exception ex) {
                host.showError("登記失敗", ex.getMessage());
            }
        });

        TextField accessByField = new TextField(host.getOperator());
        TextField purposeField = new TextField();
        purposeField.setPromptText("調閱事由（必填）");
        Button btnAccess = new Button("登記調閱");
        btnAccess.setOnAction(e -> {
            String sel = recordList.getSelectionModel().getSelectedItem();
            if (sel == null || !sel.contains("id=")) {
                host.showWarn("提示", "請先在清單選取一筆保管紀錄再登記調閱。");
                return;
            }
            Long custodyId = parseCustodyId(sel);
            if (custodyId == null) {
                host.showError("調閱失敗", "無法解析保管紀錄編號");
                return;
            }
            try {
                custodyService.recordAccess(custodyId, accessByField.getText(), purposeField.getText(), host.getOperator());
                host.showInfo("調閱已登記", "調閱紀錄已寫入 custody_access_log。");
                purposeField.clear();
                host.refreshAudits();
            } catch (Exception ex) {
                host.showError("調閱登記失敗", ex.getMessage());
            }
        });
        HBox accessBox = new HBox(8, new Label("調閱人:"), accessByField,
                new Label("事由:"), purposeField, btnAccess);

        // 作廢更正（H1）：選取紀錄後欄位已預填原資料，改錯處＋填理由送出；
        // 僅 CHECKER 由服務層強制，UI 只傳 host.getOperator()
        TextField voidReasonField = new TextField();
        voidReasonField.setPromptText("作廢更正理由（必填）");
        Button btnCorrect = new Button("作廢更正所選紀錄");
        btnCorrect.setOnAction(e -> {
            String sel = recordList.getSelectionModel().getSelectedItem();
            Long custodyId = sel == null ? null : parseCustodyId(sel);
            if (custodyId == null) {
                host.showWarn("提示", "請先在清單選取一筆保管紀錄再作廢更正。");
                return;
            }
            if (custodyDatePicker.getValue() == null) {
                host.showWarn("提示", "請選擇保管日期");
                return;
            }
            try {
                CustodyRecord created = custodyService.correctCustody(
                        custodyId, voidReasonField.getText(),
                        custodianField.getText(), locationField.getText(),
                        custodyDatePicker.getValue().toString(), custodyNoField.getText(),
                        notesField.getText(), host.getOperator());
                host.showInfo("更正成功", "原紀錄已作廢保留，新紀錄編號：" + created.custodyNo());
                voidReasonField.clear();
                refreshRecords.run();
                host.refreshAudits();
            } catch (Exception ex) {
                host.showError("作廢更正失敗", ex.getMessage());
            }
        });
        HBox correctBox = new HBox(8, new Label("更正理由:"), voidReasonField, btnCorrect);

        Button btnClose = new Button("關閉");
        btnClose.setOnAction(e -> stage.close());
        HBox bottomBox = new HBox(12, btnRegister, btnClose);
        bottomBox.setAlignment(Pos.CENTER_RIGHT);

        root.getChildren().addAll(new Label("傳票 " + voucher.voucherNo() + "（" + voucher.voucherName() + "）"),
                grid, new Label("既有保管紀錄含作廢歷史（點選一筆可登記調閱／作廢更正）:"),
                recordList, accessBox, correctBox, bottomBox);
        stage.setScene(new Scene(root, 640, 560));
        stage.showAndWait();
    }

    /** 自保管清單顯示字串尾端「（id=N）」解析保管紀錄 id；解析失敗回傳 null。 */
    private static Long parseCustodyId(String item) {
        try {
            String idPart = item.substring(item.lastIndexOf("id=") + 3, item.lastIndexOf("）"));
            return Long.parseLong(idPart.trim());
        } catch (Exception e) {
            return null;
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

        ComboBox<VoucherKind> kindCombo = new ComboBox<>(FXCollections.observableArrayList(VoucherKind.values()));
        kindCombo.setCellFactory(lv -> new ListCell<>() {
            @Override
            protected void updateItem(VoucherKind item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? "" : item.displayName());
            }
        });
        kindCombo.setButtonCell(new ListCell<>() {
            @Override
            protected void updateItem(VoucherKind item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? "" : item.displayName());
            }
        });
        kindCombo.setValue(existing == null ? VoucherKind.TRANSFER : existing.voucherKind());
        if (existing != null) {
            // 修改草稿不更動傳票種類（種類隨建立時決定，沿用原值）
            kindCombo.setDisable(true);
        }

        Label deadlineWarnLabel = new Label();
        deadlineWarnLabel.setStyle("-fx-text-fill: #92400e; -fx-font-weight: bold;");
        Runnable updateDeadlineWarn = () -> {
            if (datePicker.getValue() == null) {
                deadlineWarnLabel.setText("");
                return;
            }
            deadlineWarnLabel.setText(VoucherService.postingDeadlineWarning(datePicker.getValue().toString())
                    .orElse(""));
        };
        datePicker.valueProperty().addListener((o, ov, nv) -> updateDeadlineWarn.run());
        updateDeadlineWarn.run();

        headerGrid.add(new Label("傳票日期:"), 0, 0);
        headerGrid.add(datePicker, 1, 0);
        headerGrid.add(new Label("制單人:"), 2, 0);
        headerGrid.add(preparerField, 3, 0);
        headerGrid.add(new Label("傳票摘要:"), 0, 1);
        headerGrid.add(summaryField, 1, 1, 3, 1);
        headerGrid.add(new Label("傳票種類:"), 0, 2);
        headerGrid.add(kindCombo, 1, 2);
        headerGrid.add(new Label("（轉帳／收款／付款傳票；修改草稿不更動種類）"), 2, 2, 2, 1);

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

        table.getColumns().setAll(java.util.List.of(colAcc, colMemo, colDebit, colCredit));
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
                    voucherService.createDraft(datePicker.getValue().toString(), summaryField.getText(),
                            kindCombo.getValue(), preparerField.getText(), entries);
                    // E2：公司名稱未設定只警告、不阻擋建立
                    String companyWarn = voucherService.companyNameWarning()
                            .map(w -> "\n注意：" + w).orElse("");
                    host.showInfo("成功", "已成功建立傳票草稿！"
                            + (deadlineWarnLabel.getText().isEmpty() ? "" : "\n注意：" + deadlineWarnLabel.getText())
                            + companyWarn);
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

        root.getChildren().addAll(headerGrid, deadlineWarnLabel, entryBtnBox, table, balanceLabel, bottomBox);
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
