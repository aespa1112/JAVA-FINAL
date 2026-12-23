package com.ledger.controller.system;

import com.ledger.config.SessionContext;
import com.ledger.model.FixedAsset;
import com.ledger.model.OperatorRole;
import com.ledger.model.Voucher;
import com.ledger.dao.RegulationVersionDao.RegulationChangeType;
import com.ledger.dao.RegulationVersionDao.RegulationVersion;
import com.ledger.dao.TaxRateVersionDao.TaxRateVersion;
import com.ledger.service.AdjustmentService;
import com.ledger.service.FixedAssetService;
import com.ledger.service.RegulationVersionService;
import com.ledger.service.SignatureImageService;
import com.ledger.service.TaxRateVersionService;
import com.ledger.service.VoucherService;
import com.ledger.util.MoneyUtil;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.DatePicker;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.stage.FileChooser;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 系統設定分頁：商業名稱（company_name）設定。
 *
 * <p>商業會計處理準則第 6 條：記帳憑證應載明商業名稱；本系統將商業名稱存於
 * system_meta（鍵 company_name，未設定時為空字串），傳票匯出表頭帶出。
 * 僅 CHECKER 可修改；其餘角色欄位唯讀（MAKER／AUDITOR 可見、ADMIN 不可見亦不可改）。</p>
 *
 * <p>系統設定分頁已接進 MainController／main.fxml（「系統設定」分頁）。</p>
 *
 * <p>C3：同分頁另含法規版本登記簿（現行版本列表、歷史查詢、新版本登記）。
 * 登記僅限 CHECKER，由 {@link RegulationVersionService} 服務層強制；UI 只傳
 * 目前登入操作者、不做自己的角色判斷，權限不足時顯示服務層訊息。
 * P4：登記表單含結構化過渡欄位（適用年度必填、異動類型下拉、官方
 * 來源／公告文號必填；異動類型選項來自服務層列舉、為系統登記分類
 * 而非法規列舉，不預選）；舊紀錄原文顯示。
 * 2026-07-03 修正已依官方本文登記為處理準則 v2（R 批，schema v16），
 * UI 不預填推測內容。</p>
 *
 * <p>C2：同分頁另含固定資產折舊方法與用量區塊（方法屬會計政策，故置於
 * 系統設定）。方法選擇／變更（含用量型預估總量輸入）、預估總量變更
 * true-up、每月用量登錄與依用量提列草稿。CHECKER 強制在
 * {@link FixedAssetService} 服務層；UI 只傳目前登入操作者、不做自己的
 * 角色判斷，權限不足時顯示服務層訊息。</p>
 *
 * <p>C4：同分頁折舊區塊後另含固定資產清單唯讀檢視（置於折舊區塊旁，
 * 因尚無資產專頁且方法／用量操作以編號查詢，清單供對照編號與現況）。
 * 資料沿用 {@link FixedAssetService#listAssets(String)} 既有唯讀查詢，
 * 可依狀態篩選；不新增、不修改資產，金額以 minor units 經
 * {@link MoneyUtil#format(long)} 顯示為元。清單查詢本身無角色限制，
 * 沿用本頁慣例（法規／用量列表同為可見唯讀），不另創角色規則。</p>
 * <p>I1：折舊區塊另含批次折舊入口（H4 service 層
 * {@link FixedAssetService#depreciateAllActiveAssetsWithReport} 的 UI）：
 * 月份欄位沿用用量登錄的 YYYY-MM 格式，草稿日期為該月 1 日；結果清單
 * 逐筆明示已建立草稿與跳過資產（編號＋原因分類＋說明），不靜默跳過。
 * UI 只傳目前登入操作者、不做自己的角色判斷：批次建立的是折舊草稿，
 * 制單人僅 MAKER、由服務層強制（CHECKER 不得兼任制單），過帳須由
 * 另一位 CHECKER 執行，權限不足時顯示服務層訊息。</p>
 * <p>D4：同分頁另含必要附件規則設定（P0-02）：顯示現行模式／適用種類／
 * 金額門檻，可切換 WARN／ENFORCE、勾選適用傳票種類、設定門檻。
 * CHECKER 強制在 {@link VoucherService#setAttachmentRule} 服務層；
 * UI 只傳目前登入操作者、不做自己的角色判斷。AG 批起全新帳套
 * 預設 WARN＋收款／付款傳票啟用，既有帳套未設定者維持未啟用。</p>
 * <p>K 批：同分頁另含本人簽名圖檔上傳／更換與預覽（PNG／JPEG、
 * 512KB 上限、更換保留舊版本）。本人／角色強制在
 * {@link SignatureImageService} 服務層；UI 只傳目前登入操作者、
 * 不做自己的角色判斷，權限不足時顯示服務層訊息。內部簽核圖檔，
 * 不是政府 CA 電子簽章、不具電子簽章法效力（UI 明示）。</p>
 * <p>N1：同分頁另含統一編號（company_tax_id）設定，比照商業名稱
 * 僅 CHECKER 可改、服務層驗檢查碼並寫審計；稅務匯出欄位預填此設定
 * 且可修改，未設定維持人工輸入，不發明統編值。</p>
 * <p>M1：同分頁另含稅率版本登記入口（現行版本列表＋登記未來生效
 * 版本）。稅別下拉選項來自 {@link TaxRateVersionService#knownTaxTypes()}
 * 服務層列舉（既有稅別＋WH_*_RES／_NONRES），UI 不另寫清單；登記
 * 僅限 CHECKER 與審計皆在服務層強制，UI 只以目前登入 Session 操作、
 * 不做自己的角色判斷（registerRate 不接受操作者參數，服務層以
 * Session 為準），權限不足時顯示服務層訊息。費率以百分比數值輸入
 * （如 5 表示 5%）；生效日須為未來日期（本入口用途為預先登記未來
 * 生效版本，服務層本身不限制日期）。不預填任何新費率。</p>
 * <p>Q 批：同分頁另含固定資產取得／處分／報廢入口（此前僅
 * {@link FixedAssetService} 服務層）。三者皆建立傳票草稿並同步
 * 登記／更新資產主檔；制單人為目前操作者，僅 MAKER 可制單由
 * 服務層經 {@code VoucherService.createDraft} 白名單強制（本服務
 * 不自行過帳，過帳須由另一位 CHECKER 執行），UI 只傳目前登入
 * 操作者、不做自己的角色判斷，權限不足時顯示服務層訊息。金額
 * 以元輸入、經 {@link MoneyUtil#toMinor(String)} 轉為分
 * （minor units）傳入服務層。處分／報廢於建立草稿時即標記
 * DISPOSED／RETIRED，草稿作廢回復 ACTIVE（AJ 批，見 VoucherService.voidDraft），UI 明示。</p>
 */
public class SystemTabController {

    @FXML private TextField companyNameField;
    @FXML private Button saveCompanyNameButton;
    @FXML private Label companyNameHint;
    @FXML private TextField companyTaxIdField;
    @FXML private Button saveCompanyTaxIdButton;
    @FXML private Label companyTaxIdHint;

    @FXML private ListView<String> regulationCurrentList;
    @FXML private ComboBox<String> regulationNameCombo;
    @FXML private ListView<String> regulationHistoryList;
    @FXML private TextField regulationVersionField;
    @FXML private DatePicker regulationEffectiveDatePicker;
    @FXML private TextField regulationApplicableYearField;
    @FXML private TextField regulationPolicyVersionField;
    @FXML private ComboBox<String> regulationChangeTypeCombo;
    @FXML private TextField regulationSourceRefField;
    @FXML private TextField regulationNoteField;
    @FXML private Button registerRegulationButton;
    @FXML private Label regulationHint;

    @FXML private ListView<String> taxRateCurrentList;
    @FXML private ComboBox<String> taxRateTypeCombo;
    @FXML private TextField taxRatePercentField;
    @FXML private DatePicker taxRateEffectiveDatePicker;
    @FXML private TextField taxRateNoteField;
    @FXML private Button registerTaxRateButton;
    @FXML private Label taxRateHint;

    @FXML private TextField depreciationAssetCodeField;
    @FXML private Button depreciationQueryButton;
    @FXML private Label depreciationCurrentLabel;
    @FXML private ComboBox<String> depreciationMethodCombo;
    @FXML private DatePicker depreciationEffectiveDatePicker;
    @FXML private TextField depreciationEstimatedTotalField;
    @FXML private Button changeDepreciationMethodButton;
    @FXML private TextField depreciationNewTotalField;
    @FXML private DatePicker depreciationTotalAsOfDatePicker;
    @FXML private Button changeEstimatedTotalButton;
    @FXML private TextField depreciationUsagePeriodField;
    @FXML private TextField depreciationUsageField;
    @FXML private Button recordUsageButton;
    @FXML private TextField depreciationUsageReasonField;
    @FXML private Button correctUsageButton;
    @FXML private DatePicker depreciationVoucherDatePicker;
    @FXML private Button depreciateUsageAssetButton;
    @FXML private TextField batchDepreciationPeriodField;
    @FXML private Button batchDepreciationButton;
    @FXML private ListView<String> batchDepreciationResultList;
    @FXML private ListView<String> depreciationUsageList;
    @FXML private Label depreciationHint;

    @FXML private TextField assetAcquireCodeField;
    @FXML private TextField assetAcquireNameField;
    @FXML private TextField assetAcquireAccountField;
    @FXML private TextField assetAcquireCostField;
    @FXML private TextField assetAcquireSalvageField;
    @FXML private TextField assetAcquireLifeField;
    @FXML private TextField assetAcquireAccDepField;
    @FXML private TextField assetAcquireDepExpenseField;
    @FXML private TextField assetAcquirePaymentField;
    @FXML private DatePicker assetAcquireDatePicker;
    @FXML private ComboBox<String> assetAcquireMethodCombo;
    @FXML private TextField assetAcquireEstimatedTotalField;
    @FXML private Button acquireAssetButton;
    @FXML private TextField assetRemoveCodeField;
    @FXML private DatePicker assetRemoveDatePicker;
    @FXML private TextField assetDisposeProceedsField;
    @FXML private TextField assetDisposeProceedsAccountField;
    @FXML private Button disposeAssetButton;
    @FXML private Button retireAssetButton;
    @FXML private Label assetLifecycleHint;

    @FXML private ComboBox<String> assetStatusFilterCombo;
    @FXML private Button refreshAssetListButton;
    @FXML private Label assetListHint;
    @FXML private TableView<FixedAsset> assetTable;
    @FXML private TableColumn<FixedAsset, String> colAssetCode;
    @FXML private TableColumn<FixedAsset, String> colAssetName;
    @FXML private TableColumn<FixedAsset, String> colAssetAccount;
    @FXML private TableColumn<FixedAsset, String> colAssetCost;
    @FXML private TableColumn<FixedAsset, String> colAssetSalvage;
    @FXML private TableColumn<FixedAsset, String> colAssetLife;
    @FXML private TableColumn<FixedAsset, String> colAssetStartDate;
    @FXML private TableColumn<FixedAsset, String> colAssetStatus;
    @FXML private TableColumn<FixedAsset, String> colAssetMethod;
    @FXML private TableColumn<FixedAsset, String> colAssetEstimatedTotal;

    @FXML private Label attachmentRuleCurrentLabel;
    @FXML private ComboBox<String> attachmentRuleModeCombo;
    @FXML private CheckBox attachmentRuleTransferCheck;
    @FXML private CheckBox attachmentRuleReceiptCheck;
    @FXML private CheckBox attachmentRulePaymentCheck;
    @FXML private TextField attachmentRuleThresholdField;
    @FXML private Button saveAttachmentRuleButton;
    @FXML private Label attachmentRuleHint;

    @FXML private ImageView signatureImagePreview;
    @FXML private Label signatureCurrentLabel;
    @FXML private Button uploadSignatureButton;
    @FXML private Label signatureHint;

    private VoucherService voucherService;
    private RegulationVersionService regulationService;
    private FixedAssetService fixedAssetService;
    private SignatureImageService signatureImageService;
    private TaxRateVersionService taxRateVersionService;

    @FXML
    public void initialize() {
        voucherService = new VoucherService();
        regulationService = new RegulationVersionService();
        fixedAssetService = new FixedAssetService();
        signatureImageService = new SignatureImageService();
        taxRateVersionService = new TaxRateVersionService();
        refreshCompanyName();
        refreshCompanyTaxId();
        initRegulationRegistry();
        initTaxRateRegistry();
        initDepreciationSection();
        initAssetLifecycleSection();
        initAssetListSection();
        initAttachmentRuleSection();
        initSignatureSection();
    }

    /** 依目前登入者角色決定欄位是否可編輯；僅 CHECKER 可改。 */
    public void refreshCompanyName() {
        if (companyNameField == null) {
            return;
        }
        companyNameField.setText(voucherService.getCompanyName());
        OperatorRole role = currentRole();
        boolean editable = role == OperatorRole.CHECKER;
        companyNameField.setEditable(editable);
        companyNameField.setDisable(false);
        if (saveCompanyNameButton != null) {
            saveCompanyNameButton.setDisable(!editable);
        }
        if (companyNameHint != null) {
            // E2：未設定只警告、不阻擋；新傳票快照將為空
            String warn = voucherService.companyNameWarning().map(w -> "⚠ " + w + " ").orElse("");
            companyNameHint.setText(warn + (editable
                    ? "僅會計師（CHECKER）可修改商業名稱；建立傳票時快照寫入該張傳票，改名不影響舊傳票。"
                    : "商業名稱僅會計師（CHECKER）可修改；目前角色為 " + role + "，唯讀。"));
        }
    }

    @FXML
    public void onSaveCompanyName() {
        if (companyNameField == null) {
            return;
        }
        if (currentRole() != OperatorRole.CHECKER) {
            if (companyNameHint != null) {
                companyNameHint.setText("權限不足：僅會計師（CHECKER）可修改商業名稱。");
            }
            return;
        }
        try {
            voucherService.setCompanyName(companyNameField.getText(), SessionContext.getUser());
            if (companyNameHint != null) {
                companyNameHint.setText("已儲存商業名稱：" + companyNameField.getText().trim());
            }
        } catch (Exception e) {
            if (companyNameHint != null) {
                companyNameHint.setText("儲存失敗：" + e.getMessage());
            }
        }
    }

    /** 依目前登入者角色決定統編欄位是否可編輯；僅 CHECKER 可改（N1）。 */
    public void refreshCompanyTaxId() {
        if (companyTaxIdField == null) {
            return;
        }
        companyTaxIdField.setText(voucherService.getCompanyTaxId());
        OperatorRole role = currentRole();
        boolean editable = role == OperatorRole.CHECKER;
        companyTaxIdField.setEditable(editable);
        companyTaxIdField.setDisable(false);
        if (saveCompanyTaxIdButton != null) {
            saveCompanyTaxIdButton.setDisable(!editable);
        }
        if (companyTaxIdHint != null) {
            String warn = voucherService.companyTaxIdWarning().map(w -> "⚠ " + w + " ").orElse("");
            companyTaxIdHint.setText(warn + (editable
                    ? "僅會計師（CHECKER）可修改統一編號；稅務匯出欄位將預填此設定（可修改），清空儲存表示未設定、維持人工輸入。"
                    : "統一編號僅會計師（CHECKER）可修改；目前角色為 " + role + "，唯讀。"));
        }
    }

    @FXML
    public void onSaveCompanyTaxId() {
        if (companyTaxIdField == null) {
            return;
        }
        if (currentRole() != OperatorRole.CHECKER) {
            if (companyTaxIdHint != null) {
                companyTaxIdHint.setText("權限不足：僅會計師（CHECKER）可修改統一編號。");
            }
            return;
        }
        try {
            voucherService.setCompanyTaxId(companyTaxIdField.getText(), SessionContext.getUser());
            refreshCompanyTaxId();
            if (companyTaxIdHint != null) {
                String saved = companyTaxIdField.getText() == null ? "" : companyTaxIdField.getText().trim();
                companyTaxIdHint.setText(saved.isEmpty()
                        ? "已清除統一編號設定；稅務匯出維持人工輸入。"
                        : "已儲存統一編號：" + saved);
            }
        } catch (Exception e) {
            if (companyTaxIdHint != null) {
                companyTaxIdHint.setText("儲存失敗：" + e.getMessage());
            }
        }
    }

    // ---- 法規版本登記簿（C3） ----

    private void initRegulationRegistry() {
        regulationNameCombo.setItems(
                FXCollections.observableArrayList(RegulationVersionService.KNOWN_REGULATIONS));
        // P4：異動類型選項來自列舉標籤（系統登記分類），不預選，
        // 未選由服務層拒絕並顯示訊息。
        if (regulationChangeTypeCombo != null) {
            regulationChangeTypeCombo.setItems(FXCollections.observableArrayList(
                    java.util.Arrays.stream(RegulationChangeType.values())
                            .map(RegulationChangeType::label).toList()));
        }
        if (!RegulationVersionService.KNOWN_REGULATIONS.isEmpty()) {
            regulationNameCombo.setValue(RegulationVersionService.KNOWN_REGULATIONS.get(0));
        }
        // 首次載入失敗（如資料庫尚未就緒）不阻擋分頁開啟，留待按「重新整理」重試。
        try {
            onRefreshRegulations();
        } catch (Exception e) {
            regulationHint.setText("法規版本載入失敗：" + e.getMessage());
        }
    }

    private static String describe(RegulationVersion v) {
        return v.regulationName() + " " + v.version()
                + "（生效日 " + v.effectiveDate()
                + (v.applicableYear() != null ? "，適用年度 " + v.applicableYear() : "")
                + (v.policyVersion() != null && !v.policyVersion().isBlank()
                        ? "，政策版本 " + v.policyVersion() : "")
                + (v.structuredTransition()
                        ? "，異動類型 " + v.changeType().label()
                                + "，官方來源 " + v.sourceReference()
                        : "，舊紀錄（無結構化過渡欄位）")
                + "）" + (v.transitionNoteText() != null
                        ? " — " + v.transitionNoteText() : "");
    }

    /** 重新整理現行版本列表（每法規一列；未登記法規不在列內）。 */
    @FXML
    public void onRefreshRegulations() {
        try {
            List<String> rows = new ArrayList<>();
            for (RegulationVersion v : regulationService.listAllCurrent()) {
                rows.add(describe(v));
            }
            regulationCurrentList.setItems(FXCollections.observableArrayList(rows));
            regulationHint.setText("現行版本共 " + rows.size()
                    + " 部法規；處理準則現行標籤為 v2（2026-07-03 修正，2028-01-01 施行）。");
        } catch (Exception e) {
            regulationHint.setText("法規版本載入失敗：" + e.getMessage());
        }
    }

    /** 查詢所選法規全部歷史版本（最新在前，舊版保留）。 */
    @FXML
    public void onLoadRegulationHistory() {
        String name = regulationNameCombo.getValue();
        if (name == null || name.isBlank()) {
            regulationHint.setText("請先選取或輸入法規名稱。");
            return;
        }
        try {
            List<String> rows = new ArrayList<>();
            for (RegulationVersion v : regulationService.listHistory(name.trim())) {
                rows.add(describe(v));
            }
            regulationHistoryList.setItems(FXCollections.observableArrayList(rows));
            regulationHint.setText(rows.isEmpty()
                    ? "「" + name.trim() + "」尚未登記任何版本。"
                    : "「" + name.trim() + "」歷史版本共 " + rows.size() + " 筆（最新在前）。");
        } catch (Exception e) {
            regulationHint.setText("歷史版本查詢失敗：" + e.getMessage());
        }
    }

    /**
     * 登記新版本：傳目前登入操作者，CHECKER 強制、結構化過渡欄位
     * （適用年度／異動類型／官方來源）驗證與理由必填皆在服務層；
     * UI 不做自己的角色判斷、不預填修正內容。
     */
    @FXML
    public void onRegisterRegulation() {
        try {
            Integer applicableYear = null;
            String yearText = regulationApplicableYearField.getText();
            if (yearText != null && !yearText.isBlank()) {
                applicableYear = Integer.parseInt(yearText.trim());
            }
            String policyVersion = regulationPolicyVersionField.getText();
            RegulationVersion saved = regulationService.registerNewVersion(
                    SessionContext.getUser(),
                    regulationNameCombo.getValue(),
                    regulationVersionField.getText(),
                    regulationEffectiveDatePicker.getValue(),
                    new RegulationVersionService.TransitionDetails(
                            applicableYear,
                            RegulationChangeType.fromLabel(
                                    regulationChangeTypeCombo == null
                                            ? null : regulationChangeTypeCombo.getValue()),
                            regulationSourceRefField == null
                                    ? null : regulationSourceRefField.getText()),
                    policyVersion == null || policyVersion.isBlank() ? null : policyVersion.trim(),
                    regulationNoteField.getText());
            onRefreshRegulations();
            onLoadRegulationHistory();
            regulationHint.setText("已登記：" + describe(saved) + "（舊版保留為歷史）");
        } catch (NumberFormatException e) {
            regulationHint.setText("適用年度格式錯誤，請輸入西元年（如 2026）。");
        } catch (Exception e) {
            regulationHint.setText("登記失敗：" + e.getMessage());
        }
    }

    // ---- 稅率版本登記（M1） ----

    private void initTaxRateRegistry() {
        if (taxRateTypeCombo == null) {
            return;
        }
        // 下拉選項來自服務層列舉（既有定義），UI 不另寫一份清單。
        taxRateTypeCombo.setItems(
                FXCollections.observableArrayList(taxRateVersionService.knownTaxTypes()));
        if (!taxRateTypeCombo.getItems().isEmpty()) {
            taxRateTypeCombo.setValue(taxRateTypeCombo.getItems().get(0));
        }
        taxRateEffectiveDatePicker.setValue(LocalDate.now().plusDays(1));
        // 首次載入失敗（如資料庫尚未就緒）不阻擋分頁開啟，留待按「重新整理」重試。
        try {
            onRefreshTaxRates();
        } catch (Exception e) {
            taxRateHint.setText("稅率版本載入失敗：" + e.getMessage());
        }
    }

    /**
     * 現行版本列表列（M1）：每稅別一列——今日適用版本（生效日 ≤ 今日
     * 之最近者）與已登記的未來生效版本；查無適用版本時明示（計算時
     * 退回服務層 fallback）。稅別順序依 knownTaxTypes 列舉；版本表
     * 中不在列舉內的稅別（舊資料）亦列出，不靜默隱藏。
     */
    public static List<String> describeTaxRateVersions(
            List<String> knownTaxTypes, List<TaxRateVersion> versions, LocalDate today) {
        Map<String, List<TaxRateVersion>> byType = new LinkedHashMap<>();
        for (String taxType : knownTaxTypes) {
            byType.put(taxType, new ArrayList<>());
        }
        for (TaxRateVersion v : versions) {
            byType.computeIfAbsent(v.taxType(), k -> new ArrayList<>()).add(v);
        }
        List<String> rows = new ArrayList<>();
        for (Map.Entry<String, List<TaxRateVersion>> entry : byType.entrySet()) {
            List<TaxRateVersion> list = new ArrayList<>(entry.getValue());
            list.sort(Comparator.comparing(TaxRateVersion::effectiveDate)
                    .thenComparingLong(TaxRateVersion::id));
            TaxRateVersion current = null;
            List<TaxRateVersion> future = new ArrayList<>();
            for (TaxRateVersion v : list) {
                if (v.effectiveDate().isAfter(today)) {
                    future.add(v);
                } else {
                    current = v;
                }
            }
            StringBuilder row = new StringBuilder(entry.getKey()).append("：");
            if (current == null) {
                row.append("無適用版本（計算時退回服務層 fallback）");
            } else {
                row.append("現行 ").append(describeTaxRate(current));
            }
            for (TaxRateVersion v : future) {
                row.append("；未來生效 ").append(describeTaxRate(v));
            }
            rows.add(row.toString());
        }
        return rows;
    }

    private static String describeTaxRate(TaxRateVersion v) {
        return v.rate().multiply(new BigDecimal("100")).stripTrailingZeros().toPlainString()
                + "%（生效日 " + v.effectiveDate()
                + (v.fiscalYear() != null ? "，適用年度 " + v.fiscalYear() : "")
                + "）" + (v.note() != null && !v.note().isBlank() ? " — " + v.note() : "");
    }

    /** 費率百分比輸入解析（M1）：如 "5"／"5.5" 表示 5%／5.5%，轉小數稅率；須大於 0、小於 100。 */
    public static BigDecimal parseTaxRatePercent(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("請輸入費率（百分比數值，如 5 表示 5%）。");
        }
        BigDecimal percent;
        try {
            percent = new BigDecimal(text.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("費率格式錯誤，請輸入百分比數值（如 5 表示 5%）。", e);
        }
        if (percent.compareTo(BigDecimal.ZERO) <= 0
                || percent.compareTo(new BigDecimal("100")) >= 0) {
            throw new IllegalArgumentException("費率須大於 0%、小於 100%（百分比數值，如 5 表示 5%）。");
        }
        return percent.movePointLeft(2);
    }

    /** 重新整理現行稅率版本列表（每稅別一列，含已登記未來生效版本）。 */
    @FXML
    public void onRefreshTaxRates() {
        if (taxRateCurrentList == null) {
            return;
        }
        try {
            List<String> rows = describeTaxRateVersions(
                    taxRateVersionService.knownTaxTypes(),
                    taxRateVersionService.listAllVersions(), LocalDate.now());
            taxRateCurrentList.setItems(FXCollections.observableArrayList(rows));
            taxRateHint.setText("現行版本共 " + rows.size()
                    + " 個稅別；登記新版本僅限會計師（CHECKER），由服務層強制並寫審計。");
        } catch (Exception e) {
            taxRateHint.setText("稅率版本載入失敗：" + e.getMessage());
        }
    }

    /**
     * 登記未來生效稅率版本（M1）：CHECKER 強制與審計在服務層
     * （registerRate 以目前登入 Session 為準、不接受前端操作者），
     * UI 不做自己的角色判斷、不預填新費率。生效日須為未來日期
     * （本入口為預先登記未來生效版本；已生效版本之補登記不在此入口）。
     */
    @FXML
    public void onRegisterTaxRate() {
        if (taxRateTypeCombo == null) {
            return;
        }
        try {
            String taxType = taxRateTypeCombo.getValue();
            if (taxType == null || taxType.isBlank()) {
                taxRateHint.setText("請先選取稅別。");
                return;
            }
            BigDecimal rate = parseTaxRatePercent(taxRatePercentField.getText());
            LocalDate effective = taxRateEffectiveDatePicker.getValue();
            if (effective == null) {
                taxRateHint.setText("請先選取生效日。");
                return;
            }
            if (!effective.isAfter(LocalDate.now())) {
                taxRateHint.setText("生效日須為未來日期（本入口登記未來生效版本）："
                        + effective + " 不是未來日期。");
                return;
            }
            String note = taxRateNoteField.getText();
            TaxRateVersion saved = taxRateVersionService.registerRate(
                    taxType.trim(), rate, effective, null,
                    note == null || note.isBlank() ? null : note.trim());
            onRefreshTaxRates();
            taxRateHint.setText("已登記：" + saved.taxType() + " "
                    + describeTaxRate(saved) + "（舊版保留；生效日前計算仍用現行版本）");
        } catch (IllegalArgumentException e) {
            taxRateHint.setText(e.getMessage());
        } catch (Exception e) {
            taxRateHint.setText("登記失敗：" + e.getMessage());
        }
    }

    // ---- 固定資產折舊方法與用量（C2） ----

    private void initDepreciationSection() {
        if (depreciationMethodCombo == null) {
            return;
        }
        List<String> methods = new ArrayList<>();
        for (FixedAsset.DepreciationMethod method : FixedAsset.DepreciationMethod.values()) {
            methods.add(method.name() + " " + method.chineseName());
        }
        depreciationMethodCombo.setItems(FXCollections.observableArrayList(methods));
        depreciationMethodCombo.setValue(methods.get(0));
        LocalDate today = LocalDate.now();
        depreciationEffectiveDatePicker.setValue(today);
        depreciationTotalAsOfDatePicker.setValue(today);
        depreciationVoucherDatePicker.setValue(today);
        depreciationUsagePeriodField.setText(YearMonth.now().toString());
        batchDepreciationPeriodField.setText(YearMonth.now().toString());
    }

    private String depreciationAssetCode() {
        String code = depreciationAssetCodeField.getText();
        return code == null ? "" : code.trim();
    }

    private static Long parseOptionalLong(String text) {
        return text == null || text.isBlank() ? null : Long.parseLong(text.trim());
    }

    /** 查詢資產現行折舊方法、預估總量與每月用量歷史。 */
    @FXML
    public void onQueryDepreciationAsset() {
        String code = depreciationAssetCode();
        if (code.isBlank()) {
            depreciationHint.setText("請先輸入資產編號。");
            return;
        }
        try {
            FixedAsset asset = fixedAssetService.findByCode(code).orElse(null);
            if (asset == null) {
                depreciationCurrentLabel.setText("");
                depreciationUsageList.setItems(FXCollections.observableArrayList());
                depreciationHint.setText("固定資產登記簿無此資產編號：" + code);
                return;
            }
            Long total = asset.estimatedTotalForCurrentMethod();
            depreciationCurrentLabel.setText(asset.assetCode() + " " + asset.name()
                    + "｜" + asset.depreciationMethodName()
                    + (total != null ? "｜預估總量 " + total : "")
                    + "｜狀態 " + asset.status());
            List<String> rows = new ArrayList<>();
            // 含作廢歷史顯示狀態（VOID 標示作廢理由）；理論重算僅計 ACTIVE
            for (AdjustmentService.DepreciationUsage row
                    : fixedAssetService.listUsageHistoryIncludingVoid(code)) {
                rows.add(row.periodYearMonth() + " 用量 "
                        + row.usage().stripTrailingZeros().toPlainString()
                        + (row.estimatedTotal() != null ? "（預估總量 "
                                + row.estimatedTotal().stripTrailingZeros().toPlainString() + "）" : "")
                        + " 登錄者 " + row.operator()
                        + (row.voucherId() != null ? " 折舊草稿 #" + row.voucherId() : " 未提列")
                        + (row.isActive() ? "｜ACTIVE"
                                : "｜VOID（已作廢：" + row.voidReason() + "）"));
            }
            depreciationUsageList.setItems(FXCollections.observableArrayList(rows));
            depreciationHint.setText("用量歷史共 " + rows.size() + " 筆（含作廢列）。");
        } catch (Exception e) {
            depreciationHint.setText("查詢失敗：" + e.getMessage());
        }
    }

    /**
     * 變更折舊方法：傳目前登入操作者，CHECKER 強制在服務層；
     * 用量型方法須填預估總量（持久化至主檔）。
     */
    @FXML
    public void onChangeDepreciationMethod() {
        try {
            String selected = depreciationMethodCombo.getValue();
            if (selected == null || selected.isBlank()) {
                depreciationHint.setText("請先選取新折舊方法。");
                return;
            }
            String methodCode = selected.trim().split("\\s+")[0];
            LocalDate effective = depreciationEffectiveDatePicker.getValue();
            if (effective == null) {
                depreciationHint.setText("請先選取方法生效日。");
                return;
            }
            fixedAssetService.changeDepreciationMethod(depreciationAssetCode(), methodCode,
                    effective.toString(), SessionContext.getUser(),
                    parseOptionalLong(depreciationEstimatedTotalField.getText()));
            onQueryDepreciationAsset();
            onRefreshAssetList();
            depreciationHint.setText("已變更折舊方法為 " + selected
                    + "（生效日 " + effective + "；生效日前已提列不重算）。");
        } catch (NumberFormatException e) {
            depreciationHint.setText("預估總量格式錯誤，請輸入正整數或留空。");
        } catch (Exception e) {
            depreciationHint.setText("變更折舊方法失敗：" + e.getMessage());
        }
    }

    /** 變更預估總量：建立追補／迴轉草稿（制單人為目前操作者，過帳須另一位 CHECKER）。 */
    @FXML
    public void onChangeEstimatedTotal() {
        try {
            Long newTotal = parseOptionalLong(depreciationNewTotalField.getText());
            if (newTotal == null) {
                depreciationHint.setText("請先輸入新預估總量。");
                return;
            }
            LocalDate asOf = depreciationTotalAsOfDatePicker.getValue();
            if (asOf == null) {
                depreciationHint.setText("請先選取變更日。");
                return;
            }
            Voucher draft = fixedAssetService.changeEstimatedTotal(depreciationAssetCode(),
                    newTotal, asOf.toString(), SessionContext.getUser());
            onQueryDepreciationAsset();
            onRefreshAssetList();
            depreciationHint.setText(draft == null
                    ? "預估總量已更新為 " + newTotal + "（無須追補／迴轉）。"
                    : "預估總量已更新為 " + newTotal + "，true-up 草稿 " + draft.voucherNo()
                            + " 已建立，請由另一位 CHECKER 過帳。");
        } catch (NumberFormatException e) {
            depreciationHint.setText("新預估總量格式錯誤，請輸入正整數。");
        } catch (Exception e) {
            depreciationHint.setText("變更預估總量失敗：" + e.getMessage());
        }
    }

    /** 登錄每月用量（寫入用量歷史；更正須作廢重登，見 onCorrectUsage）。 */
    @FXML
    public void onRecordUsage() {
        try {
            String usageText = depreciationUsageField.getText();
            if (usageText == null || usageText.isBlank()) {
                depreciationHint.setText("請先輸入本期用量。");
                return;
            }
            fixedAssetService.recordUsage(depreciationAssetCode(),
                    depreciationUsagePeriodField.getText(),
                    new BigDecimal(usageText.trim()), SessionContext.getUser());
            onQueryDepreciationAsset();
            depreciationHint.setText("已登錄 " + depreciationUsagePeriodField.getText().trim()
                    + " 用量 " + usageText.trim() + "（更正須由 CHECKER 作廢重登）。");
        } catch (NumberFormatException e) {
            depreciationHint.setText("本期用量格式錯誤，請輸入數字。");
        } catch (Exception e) {
            depreciationHint.setText("登錄用量失敗：" + e.getMessage());
        }
    }

    /**
     * 用量作廢更正（H3）：以折舊月份＋本期用量欄位的新用量＋更正理由
     * 作廢重登；僅 CHECKER、已過帳月份須先紅字沖銷，皆由服務層強制，
     * UI 只傳目前登入操作者。
     */
    @FXML
    public void onCorrectUsage() {
        try {
            String usageText = depreciationUsageField.getText();
            if (usageText == null || usageText.isBlank()) {
                depreciationHint.setText("請先輸入更正後用量。");
                return;
            }
            String reason = depreciationUsageReasonField.getText();
            if (reason == null || reason.isBlank()) {
                depreciationHint.setText("請先輸入用量作廢更正理由。");
                return;
            }
            AdjustmentService.DepreciationUsage created = fixedAssetService.correctUsage(
                    depreciationAssetCode(), depreciationUsagePeriodField.getText(),
                    new BigDecimal(usageText.trim()), reason, SessionContext.getUser());
            onQueryDepreciationAsset();
            depreciationHint.setText("已作廢更正 " + created.periodYearMonth()
                    + " 用量為 " + created.usage().stripTrailingZeros().toPlainString()
                    + "（原列保留為 VOID，理論累計依新用量重算；"
                    + "如原列連結未過帳折舊草稿，已一併作廢且不自動重建，"
                    + "請依新用量重新提列）。");
        } catch (NumberFormatException e) {
            depreciationHint.setText("更正後用量格式錯誤，請輸入數字。");
        } catch (Exception e) {
            depreciationHint.setText("用量作廢更正失敗：" + e.getMessage());
        }
    }

    /**
     * 依用量提列折舊草稿：本期用量欄位有值時以該值提列並寫入用量歷史，
     * 留空時用已登錄的當月用量；預估總量欄位留空時用主檔現行估計。
     */
    @FXML
    public void onDepreciateUsageAsset() {
        try {
            LocalDate voucherDate = depreciationVoucherDatePicker.getValue();
            if (voucherDate == null) {
                depreciationHint.setText("請先選取提列日期。");
                return;
            }
            String usageText = depreciationUsageField.getText();
            BigDecimal usage = usageText == null || usageText.isBlank()
                    ? null : new BigDecimal(usageText.trim());
            String totalText = depreciationEstimatedTotalField.getText();
            BigDecimal total = totalText == null || totalText.isBlank()
                    ? null : new BigDecimal(totalText.trim());
            Voucher draft = fixedAssetService.depreciateAsset(voucherDate.toString(),
                    SessionContext.getUser(), depreciationAssetCode(), usage, total);
            onQueryDepreciationAsset();
            depreciationHint.setText("折舊草稿 " + draft.voucherNo() + " 已建立："
                    + draft.summary() + "，請由另一位 CHECKER 過帳。");
        } catch (NumberFormatException e) {
            depreciationHint.setText("用量／預估總量格式錯誤，請輸入數字或留空。");
        } catch (Exception e) {
            depreciationHint.setText("提列折舊失敗：" + e.getMessage());
        }
    }

    /**
     * 批次提列全部 ACTIVE 資產折舊草稿（I1）：月份欄位沿用用量登錄的
     * YYYY-MM 格式，草稿日期為該月 1 日。UI 只傳目前登入操作者、不做
     * 自己的角色判斷；制單人僅 MAKER 由服務層強制，過帳須另一位
     * CHECKER。結果逐筆列入結果清單：已建立草稿（傳票編號＋摘要）與
     * 跳過資產（編號＋原因分類＋說明），不靜默跳過；摘要計數顯示於
     * 提示列。整批失敗時清空結果清單（避免舊結果誤導），已建立的
     * 草稿不受影響（各資產以自身交易建立），提示至傳票清單確認。
     */
    @FXML
    public void onBatchDepreciateAllAssets() {
        String periodText = batchDepreciationPeriodField.getText() == null
                ? "" : batchDepreciationPeriodField.getText().trim();
        if (periodText.isBlank()) {
            depreciationHint.setText("請先輸入批次折舊月份（YYYY-MM）。");
            return;
        }
        YearMonth period;
        try {
            period = YearMonth.parse(periodText);
            if (!period.toString().equals(periodText)) {
                throw new java.time.format.DateTimeParseException(
                        "非 YYYY-MM 格式", periodText, 0);
            }
        } catch (java.time.format.DateTimeParseException e) {
            depreciationHint.setText("批次折舊月份格式錯誤，請輸入 YYYY-MM（如 2026-02）。");
            return;
        }
        try {
            FixedAssetService.BatchDepreciationResult result =
                    fixedAssetService.depreciateAllActiveAssetsWithReport(
                            period.atDay(1).toString(), SessionContext.getUser());
            batchDepreciationResultList.setItems(FXCollections.observableArrayList(
                    describeBatchDepreciationRows(result)));
            depreciationHint.setText(describeBatchDepreciationSummary(period, result));
        } catch (Exception e) {
            batchDepreciationResultList.setItems(FXCollections.observableArrayList());
            depreciationHint.setText("批次提列折舊失敗：" + e.getMessage()
                    + "（失敗前已建立的草稿不受影響，請至傳票清單確認）");
        }
    }

    /** 批次折舊結果逐筆列：已建立草稿在前、跳過資產（含原因）在後；皆空時明示無 ACTIVE 資產。 */
    public static List<String> describeBatchDepreciationRows(
            FixedAssetService.BatchDepreciationResult result) {
        List<String> rows = new ArrayList<>();
        for (Voucher draft : result.created()) {
            rows.add("已建立草稿 " + draft.voucherNo() + "｜" + draft.summary());
        }
        for (FixedAssetService.SkippedAsset skipped : result.skipped()) {
            rows.add("跳過 " + skipped.assetCode() + "｜"
                    + skipped.reason().chineseLabel() + "：" + skipped.detail());
        }
        if (rows.isEmpty()) {
            rows.add("（無 ACTIVE 資產，未建立任何草稿）");
        }
        return rows;
    }

    /** 批次折舊結果摘要：月份、草稿日期、已建立／跳過計數與過帳提醒。 */
    public static String describeBatchDepreciationSummary(
            YearMonth period, FixedAssetService.BatchDepreciationResult result) {
        if (result.created().isEmpty() && result.skipped().isEmpty()) {
            return "批次折舊（" + period + "）：無 ACTIVE 資產，未建立任何草稿。";
        }
        return "批次折舊（" + period + "，草稿日期 " + period.atDay(1)
                + "）：已建立草稿 " + result.created().size() + " 張，跳過 "
                + result.skipped().size() + " 筆（詳見批次折舊結果清單）；"
                + "草稿請由另一位 CHECKER 過帳。";
    }

    // ---- 固定資產取得／處分／報廢（Q 批） ----

    private void initAssetLifecycleSection() {
        if (assetAcquireMethodCombo == null) {
            return;
        }
        List<String> methods = new ArrayList<>();
        for (FixedAsset.DepreciationMethod method : FixedAsset.DepreciationMethod.values()) {
            methods.add(method.name() + " " + method.chineseName());
        }
        assetAcquireMethodCombo.setItems(FXCollections.observableArrayList(methods));
        assetAcquireMethodCombo.setValue(methods.get(0));
        LocalDate today = LocalDate.now();
        assetAcquireDatePicker.setValue(today);
        assetRemoveDatePicker.setValue(today);
    }

    private static String trimmed(TextField field) {
        String text = field == null ? null : field.getText();
        return text == null ? "" : text.trim();
    }

    /**
     * 金額欄位（元）轉分（minor units）：空白視為未填（回傳 null，
     * 由呼叫端決定必填或預設 0）；格式錯誤拋 NumberFormatException。
     */
    public static Long parseMoneyMinorOrNull(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        return MoneyUtil.toMinor(text.trim());
    }

    /**
     * 取得固定資產：建立取得草稿並登記主檔（同一交易，服務層）。
     * 制單人為目前操作者，僅 MAKER 由服務層強制；UI 不做角色判斷。
     */
    @FXML
    public void onAcquireAsset() {
        try {
            String code = trimmed(assetAcquireCodeField);
            String name = trimmed(assetAcquireNameField);
            String account = trimmed(assetAcquireAccountField);
            if (code.isBlank() || name.isBlank() || account.isBlank()) {
                assetLifecycleHint.setText("請先輸入資產編號、名稱與資產科目。");
                return;
            }
            Long costMinor = parseMoneyMinorOrNull(assetAcquireCostField.getText());
            if (costMinor == null) {
                assetLifecycleHint.setText("請先輸入成本（元）。");
                return;
            }
            Long salvageMinor = parseMoneyMinorOrNull(assetAcquireSalvageField.getText());
            String lifeText = trimmed(assetAcquireLifeField);
            if (lifeText.isBlank()) {
                assetLifecycleHint.setText("請先輸入耐用年限（月）。");
                return;
            }
            LocalDate date = assetAcquireDatePicker.getValue();
            if (date == null) {
                assetLifecycleHint.setText("請先選取取得日期。");
                return;
            }
            String selected = assetAcquireMethodCombo.getValue();
            String methodCode = selected == null || selected.isBlank()
                    ? null : selected.trim().split("\\s+")[0];
            Voucher draft = fixedAssetService.acquireAsset(code, name, account,
                    costMinor, salvageMinor == null ? 0L : salvageMinor,
                    Integer.parseInt(lifeText),
                    trimmed(assetAcquireAccDepField), trimmed(assetAcquireDepExpenseField),
                    date.toString(), trimmed(assetAcquirePaymentField),
                    SessionContext.getUser(), methodCode,
                    parseOptionalLong(assetAcquireEstimatedTotalField.getText()));
            onRefreshAssetList();
            assetLifecycleHint.setText("已取得資產 " + code + "，取得草稿 " + draft.voucherNo()
                    + " 已建立（成本 " + MoneyUtil.format(costMinor)
                    + " 元），請由另一位 CHECKER 過帳。");
        } catch (NumberFormatException e) {
            assetLifecycleHint.setText("成本／殘值／耐用年限／預估總量格式錯誤，請輸入數字。");
        } catch (Exception e) {
            assetLifecycleHint.setText("取得資產失敗：" + e.getMessage());
        }
    }

    /**
     * 處分固定資產：建立處分草稿並標記 DISPOSED（同一交易，服務層）。
     * 制單人為目前操作者，僅 MAKER 由服務層強制；UI 不做角色判斷。
     */
    @FXML
    public void onDisposeAsset() {
        try {
            String code = trimmed(assetRemoveCodeField);
            if (code.isBlank()) {
                assetLifecycleHint.setText("請先輸入處分資產編號。");
                return;
            }
            LocalDate date = assetRemoveDatePicker.getValue();
            if (date == null) {
                assetLifecycleHint.setText("請先選取處分日期。");
                return;
            }
            Long proceedsMinor = parseMoneyMinorOrNull(assetDisposeProceedsField.getText());
            if (proceedsMinor == null) {
                assetLifecycleHint.setText("請先輸入處分價金（元，無價金請用報廢）。");
                return;
            }
            Voucher draft = fixedAssetService.disposeAsset(code, date.toString(),
                    proceedsMinor, trimmed(assetDisposeProceedsAccountField),
                    SessionContext.getUser());
            onRefreshAssetList();
            assetLifecycleHint.setText("已處分資產 " + code + "（狀態 DISPOSED），處分草稿 "
                    + draft.voucherNo() + " 已建立：" + draft.summary()
                    + "，請由另一位 CHECKER 過帳。");
        } catch (NumberFormatException e) {
            assetLifecycleHint.setText("處分價金格式錯誤，請輸入數字（元）。");
        } catch (Exception e) {
            assetLifecycleHint.setText("處分資產失敗：" + e.getMessage());
        }
    }

    /**
     * 報廢固定資產（無價金）：建立報廢草稿並標記 RETIRED（同一交易，
     * 服務層）。制單人為目前操作者，僅 MAKER 由服務層強制。
     */
    @FXML
    public void onRetireAsset() {
        try {
            String code = trimmed(assetRemoveCodeField);
            if (code.isBlank()) {
                assetLifecycleHint.setText("請先輸入報廢資產編號。");
                return;
            }
            LocalDate date = assetRemoveDatePicker.getValue();
            if (date == null) {
                assetLifecycleHint.setText("請先選取報廢日期。");
                return;
            }
            Voucher draft = fixedAssetService.retireAsset(code, date.toString(),
                    SessionContext.getUser());
            onRefreshAssetList();
            assetLifecycleHint.setText("已報廢資產 " + code + "（狀態 RETIRED），報廢草稿 "
                    + draft.voucherNo() + " 已建立：" + draft.summary()
                    + "，請由另一位 CHECKER 過帳。");
        } catch (Exception e) {
            assetLifecycleHint.setText("報廢資產失敗：" + e.getMessage());
        }
    }

    // ---- 固定資產清單唯讀檢視（C4） ----

    private void initAssetListSection() {
        if (assetTable == null) {
            return;
        }
        assetStatusFilterCombo.setItems(FXCollections.observableArrayList(
                "全部", "ACTIVE 使用中", "DISPOSED 已處分", "RETIRED 已報廢"));
        assetStatusFilterCombo.setValue("全部");
        assetStatusFilterCombo.setOnAction(e -> onRefreshAssetList());
        colAssetCode.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().assetCode()));
        colAssetName.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().name()));
        colAssetAccount.setCellValueFactory(
                d -> new SimpleStringProperty(d.getValue().assetAccountCode()));
        colAssetCost.setCellValueFactory(
                d -> new SimpleStringProperty(MoneyUtil.format(d.getValue().costMinor())));
        colAssetSalvage.setCellValueFactory(
                d -> new SimpleStringProperty(MoneyUtil.format(d.getValue().salvageValueMinor())));
        colAssetLife.setCellValueFactory(
                d -> new SimpleStringProperty(describeUsefulLife(d.getValue().usefulLifeMonths())));
        colAssetStartDate.setCellValueFactory(
                d -> new SimpleStringProperty(d.getValue().startDate()));
        colAssetStatus.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().status()));
        colAssetMethod.setCellValueFactory(
                d -> new SimpleStringProperty(d.getValue().depreciationMethodName()));
        colAssetEstimatedTotal.setCellValueFactory(d -> {
            Long total = d.getValue().estimatedTotalForCurrentMethod();
            return new SimpleStringProperty(total == null ? "—" : String.valueOf(total));
        });
        // 首次載入失敗（如資料庫尚未就緒）不阻擋分頁開啟，留待按「重新整理」重試。
        try {
            onRefreshAssetList();
        } catch (Exception e) {
            assetListHint.setText("資產清單載入失敗：" + e.getMessage());
        }
    }

    /** 耐用年限顯示：月數為主，整年時附年數（如「60 個月（5 年）」）。 */
    static String describeUsefulLife(int usefulLifeMonths) {
        return usefulLifeMonths % 12 == 0
                ? usefulLifeMonths + " 個月（" + (usefulLifeMonths / 12) + " 年）"
                : usefulLifeMonths + " 個月";
    }

    /** 重新整理資產清單（唯讀；依狀態篩選，全部時不篩選）。 */
    @FXML
    public void onRefreshAssetList() {
        if (assetTable == null) {
            return;
        }
        try {
            String selected = assetStatusFilterCombo.getValue();
            String filter = selected == null || selected.startsWith("全部")
                    ? null : selected.trim().split("\\s+")[0];
            List<FixedAsset> assets = fixedAssetService.listAssets(filter);
            assetTable.setItems(FXCollections.observableArrayList(assets));
            assetListHint.setText("共 " + assets.size() + " 筆資產（唯讀）。");
        } catch (Exception e) {
            assetListHint.setText("資產清單載入失敗：" + e.getMessage());
        }
    }

    private OperatorRole currentRole() {
        String user = SessionContext.getUser();
        if (user == null || user.isBlank()) {
            return OperatorRole.AUDITOR;
        }
        return OperatorRole.resolve(user);
    }

    // ---- 必要附件規則（D4，P0-02） ----

    private void initAttachmentRuleSection() {
        attachmentRuleModeCombo.setItems(FXCollections.observableArrayList("WARN", "ENFORCE"));
        // 首次載入失敗（如資料庫尚未就緒）不阻擋分頁開啟，留待按「重新整理」重試。
        try {
            onRefreshAttachmentRule();
        } catch (Exception e) {
            attachmentRuleHint.setText("必要附件規則載入失敗：" + e.getMessage());
        }
    }

    /** 讀取現行必要附件規則並反映到欄位（唯讀顯示，任何角色可看）。 */
    @FXML
    public void onRefreshAttachmentRule() {
        if (attachmentRuleModeCombo == null) {
            return;
        }
        try {
            VoucherService.AttachmentRule rule = voucherService.getAttachmentRule();
            attachmentRuleModeCombo.setValue(rule.mode());
            attachmentRuleTransferCheck.setSelected(rule.types().contains("轉帳傳票"));
            attachmentRuleReceiptCheck.setSelected(rule.types().contains("收款傳票"));
            attachmentRulePaymentCheck.setSelected(rule.types().contains("付款傳票"));
            attachmentRuleThresholdField.setText(MoneyUtil.toMajor(rule.thresholdMinor()).toPlainString());
            attachmentRuleCurrentLabel.setText(describeAttachmentRule(rule));
            attachmentRuleHint.setText("設定僅限會計師（CHECKER），由服務層強制；變更會寫入審計紀錄。");
        } catch (Exception e) {
            attachmentRuleHint.setText("必要附件規則載入失敗：" + e.getMessage());
        }
    }

    static String describeAttachmentRule(VoucherService.AttachmentRule rule) {
        String modeText = "ENFORCE".equals(rule.mode()) ? "ENFORCE（強制）" : "WARN（警告）";
        String typesText = rule.types().isEmpty()
                ? "未啟用（未選適用種類）" : String.join("、", rule.types());
        String thresholdText = rule.thresholdMinor() <= 0
                ? "不限金額" : "借方總額達 " + MoneyUtil.format(rule.thresholdMinor()) + " 元";
        return modeText + "；適用種類：" + typesText + "；門檻：" + thresholdText;
    }

    /** 儲存必要附件規則；CHECKER 強制在服務層，UI 只傳目前操作者。 */
    @FXML
    public void onSaveAttachmentRule() {
        if (attachmentRuleModeCombo == null) {
            return;
        }
        try {
            List<String> types = new ArrayList<>();
            if (attachmentRuleTransferCheck.isSelected()) {
                types.add("轉帳傳票");
            }
            if (attachmentRuleReceiptCheck.isSelected()) {
                types.add("收款傳票");
            }
            if (attachmentRulePaymentCheck.isSelected()) {
                types.add("付款傳票");
            }
            String thresholdText = attachmentRuleThresholdField.getText() == null
                    ? "" : attachmentRuleThresholdField.getText().trim();
            long thresholdMinor = thresholdText.isEmpty() ? 0L : MoneyUtil.toMinor(thresholdText);
            voucherService.setAttachmentRule(
                    attachmentRuleModeCombo.getValue(), types, thresholdMinor, SessionContext.getUser());
            onRefreshAttachmentRule();
            attachmentRuleHint.setText("已儲存必要附件規則：" + attachmentRuleCurrentLabel.getText());
        } catch (Exception e) {
            attachmentRuleHint.setText("儲存失敗：" + e.getMessage());
        }
    }

    // ---- 簽名圖檔（K 批，本人上傳／預覽） ----

    private void initSignatureSection() {
        // 首次載入失敗（如資料庫尚未就緒）不阻擋分頁開啟，留待按「重新整理」重試。
        try {
            onRefreshSignature();
        } catch (Exception e) {
            if (signatureHint != null) {
                signatureHint.setText("簽名圖檔載入失敗：" + e.getMessage());
            }
        }
    }

    /** 顯示目前操作者自己的現行簽名預覽；未上傳明示未設定。 */
    @FXML
    public void onRefreshSignature() {
        if (signatureCurrentLabel == null) {
            return;
        }
        try {
            var current = signatureImageService.currentOwnSignature(SessionContext.getUser());
            if (current.isEmpty()) {
                signatureImagePreview.setImage(null);
                signatureCurrentLabel.setText(SignatureImageService.NOT_SET_LABEL);
                signatureHint.setText("尚未上傳簽名圖檔；未上傳不阻斷制單／過帳，"
                        + "傳票將明示未設定簽名圖檔。" + SignatureImageService.DISCLAIMER + "。");
                return;
            }
            var signature = current.get();
            byte[] bytes = signatureImageService.readSignatureImage(signature);
            signatureImagePreview.setImage(new Image(new ByteArrayInputStream(bytes)));
            signatureCurrentLabel.setText(signature.username() + " 簽名 v" + signature.version()
                    + "（" + signature.width() + "×" + signature.height()
                    + "，上傳於 " + signature.uploadedAt() + "）");
            signatureHint.setText("更換簽名保留舊版本；已快照傳票不受更換影響。"
                    + SignatureImageService.DISCLAIMER + "。");
        } catch (Exception e) {
            signatureImagePreview.setImage(null);
            signatureCurrentLabel.setText("簽名圖檔載入失敗");
            signatureHint.setText("簽名圖檔載入失敗：" + e.getMessage());
        }
    }

    /** 上傳／更換自己的簽名圖檔；本人／角色強制在服務層，UI 只傳目前操作者。 */
    @FXML
    public void onUploadSignature() {
        if (uploadSignatureButton == null) {
            return;
        }
        FileChooser chooser = new FileChooser();
        chooser.setTitle("選擇簽名圖檔（PNG／JPEG，上限 512KB）");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(
                "簽名圖檔（PNG／JPEG）", "*.png", "*.jpg", "*.jpeg"));
        File file = chooser.showOpenDialog(
                uploadSignatureButton.getScene() == null
                        ? null : uploadSignatureButton.getScene().getWindow());
        if (file == null) {
            return;
        }
        try {
            var uploaded = signatureImageService.uploadOwnSignature(
                    file.toPath(), SessionContext.getUser());
            onRefreshSignature();
            signatureHint.setText("已上傳簽名圖檔 v" + uploaded.version()
                    + "（舊版本保留）；之後建立／過帳的傳票將快照此版本。"
                    + SignatureImageService.DISCLAIMER + "。");
        } catch (Exception e) {
            signatureHint.setText("上傳失敗：" + e.getMessage());
        }
    }
}
