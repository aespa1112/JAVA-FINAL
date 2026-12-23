# 傳票名稱、簽核、保管、期限規則說明（P0-01／P0-02／P1-04）

> 適用：JAVA-FINAL 現行 schema v17（2026-12-23 AQ 批同步標頭）。

法源：商業會計處理準則第 6 條（記帳憑證欄位）、第 7 條（原始憑證管理）；
商業會計法第 34 條（逐日登帳，最遲兩個月）、第 38 條（保存年限）。
本文件只說明本系統的用法與設定，不新增法條解釋。

## 1. 傳票名稱（種類）

- 傳票名稱指傳票種類名稱，三種：**轉帳傳票、收款傳票、付款傳票**，預設轉帳傳票。
- 儲存於 `vouchers.voucher_name`（schema v9）。與內部 `voucher_type`
 （`NORMAL`／`YEAR_END_CLOSE`／`YEAR_END_REVERSE`，年結識別用）不同，兩者並存；
  兩者皆已貫穿 Model（`Voucher.voucherName`／`voucherType`）、DAO 讀寫與
  查詢過濾（`VoucherDao.findAll(..., voucherTypeFilter)`）及匯出欄位（E3）。
- 建立草稿時在傳票編輯對話框選種類；修改草稿不更動種類；紅字沖銷沿用原傳票種類。
- 程式：`Voucher.VoucherKind`、`VoucherService.createDraft(..., VoucherKind, ...)`。

## 2. 公司名稱（商業名稱）

- 目前設定存於 `system_meta`，鍵 `company_name`，未設定時為空字串。
- **逐張快照（E1，schema v11）**：建立傳票時自 `system_meta.company_name`
  快照寫入 `vouchers.company_name`（單一建立路徑，含調整／年結／期初／
  沖銷草稿）；公司日後改名不影響舊傳票，已過帳後受唯讀觸發器保護。
  草稿修改保留建立時快照。舊傳票於 v11 遷移時以目前 `system_meta` 值
  回填；未設定時維持 NULL，不發明名稱。
- **未設定警告（E2）**：只警告、不阻擋建立。建立傳票時警告寫入審計
  （`COMPANY_NAME_MISSING_WARNING`），UI 建立成功訊息與系統分頁提示
  顯示警告（`VoucherService.companyNameWarning()`）。
- **過帳強制（AJ 批）**：`company_name` 空白時 `VoucherService.post`
  一律拒絕過帳並提示 CHECKER 補設定（服務層落位，本機 UI 與 socket
  路徑一致）；建立草稿仍只警告＋審計。檢查對象為目前設定值，
  補設定後既有草稿即可過帳，但其建立時快照不回填（匯出如實顯示
  未設定）。警告文字同步改為強制敘述（未設定前不得過帳）。
- **開新帳套初始化（AJ 批）**：帳套選擇畫面新增公司名稱欄位，
  新增帳套必填；進入帳套後若 `company_name` 空白且欄位有填，
  以 `VoucherService.initializeCompanyNameIfBlank(name, operator)`
  寫入（僅空白時、審計 `COMPANY_NAME_SET`、僅 MAKER／CHECKER，
  ADMIN／AUDITOR 拒絕；已設定不覆寫）。日後改名仍僅 CHECKER。
- **測試種子（AJ 批揭露）**：僅測試模式（`ledger.test`／
  `LEDGER_ENV=TEST`）新帳套於 `DbManager.seedNewDatabaseDefaults`
  種入 `company_name='測試公司（TEST）'`，為既有測試相容措施；
  正式新帳套不種入，維持空白待填，未填前不得過帳。
- 設定位置：系統分頁「商業名稱」欄位；僅 **CHECKER** 可改，其餘角色唯讀。
- 用途：傳票匯出採逐張快照（快照為空如實顯示未設定，不以目前設定回填）。
- 程式：`VoucherService.getCompanyName()`／`setCompanyName(name, operator)`／
  `initializeCompanyNameIfBlank(name, operator)`（AJ 批）。
- 注意：系統分頁控制器 `SystemTabController`／`system-tab.fxml` 已接進
  `main.fxml`（`<fx:include fx:id="systemTab" source="system-tab.fxml"/>`），
  可直接在系統分頁設定；亦可由程式呼叫上述方法設定。

## 3. 簽名／蓋章（簽核歷程＋簽名圖檔，K 批 schema v14；銷毀政策 L5 v15 區段 3）

- 簽核紀錄存於 `voucher_signatures`（`voucher_id`、`signer_name`、`role`、`signed_at`，
  `UNIQUE(voucher_id, role)`；role 為 `PREPARER`／`REVIEWER`／`APPROVER`）。
- 過帳時自動記錄制單人（PREPARER）與審核人（REVIEWER）。
- 第三簽核人由 CHECKER 以 `VoucherService.recordApproval(voucherId, approverName, operator)`
  記錄；僅已過帳傳票可核准，核准人不得為制單人或審核人，每張傳票限一位核准人。
  **第三簽維持文字歷程，不做圖檔快照**（設計未核准擴大）。
- 查詢：`VoucherService.listSignatures(voucherId)`；傳票分頁有「簽核歷程」「記錄核准」按鈕。
- **定位：簽名圖檔為內部簽核圖檔，不是政府 CA 電子簽章、不具電子簽章法效力**；
  正式電子簽章維持系統外。UI 與匯出皆明示。
- **上傳（`SignatureImageService`）**：每位使用者一張自己的簽名圖，
  只能上傳／更換自己的（身分經 `SessionContext.resolveOperator` 強制，
  正式環境以 Session 為準、不信任前端傳入名稱；代他人上傳一律拒絕，
  ADMIN 亦不得代上傳）。角色白名單僅 MAKER／CHECKER；ADMIN 僅做
  使用者／租戶管理、AUDITOR 唯讀，皆不可上傳（唯讀角色不產生簽核
  圖檔，避免查核身分與簽核身分混淆）。格式僅 PNG／JPEG、上限
  512KB，以 magic bytes 判定實際格式（副檔名須相符）並以 ImageIO
  解碼＋尺寸 sanity 檢查（寬高 ≤4096px、總像素上限），非圖檔／
  損毀／超大一律拒絕。更換保留舊版本（`user_signatures` 版本號
  遞增、列不可 UPDATE／DELETE），上傳／更換寫入審計
  （`SIGNATURE_IMAGE_UPLOAD`／`SIGNATURE_IMAGE_REPLACE`）。
- **快照時點**：制單者簽名於建立草稿時、審核者（CHECKER）簽名於
  過帳時，各自快照當時簽名版本識別（`user_signatures.id`／
  `version`）＋圖檔 SHA-256 至傳票欄位
  （`preparer_signature_*`／`reviewer_signature_*`），在建立／過帳
  交易內完成（過帳與狀態轉 POSTED 同一 UPDATE），不事後改已過帳
  傳票；已過帳快照受 `trg_voucher_no_update` 全面保護。之後更換
  簽名不影響已快照傳票；草稿修改保留建立時快照、不重新快照。
  所有建立路徑（一般／調整／年結／期初／沖銷草稿）皆經
  `createDraftInternal`、所有過帳路徑皆經 `VoucherService.post`，
  快照行為一致；沖銷傳票制單人為原傳票制單人，快照其目前簽名，
  審核比照一般傳票。
- **無簽名不阻斷（政策決定）**：未上傳簽名仍可制單／過帳，快照
  欄位留空，傳票檢視與匯出明示「未設定簽名圖檔」；本批不強制
  上傳，是否強制屬政策決定，日後如需強制另行核准。
- **防竄改**：圖檔存於 `attachments/<帳套>/signatures/<使用者>/`，
  比照附件以 SHA-256＋HMAC-SHA256 保護，共用附件外部 keystore 與
  金鑰輪替機制（`key_version` 隨版本列記錄，舊版金鑰保留供驗證）。
  `verifyVoucherSignatures(voucherId)` 查傳票快照與圖檔現況
  （存在性、SHA-256、HMAC），結構化回報 `NOT_SET`／`VERIFIED`／
  `RECORD_MISSING`／`FILE_MISSING`／`HASH_MISMATCH`／
  `HMAC_MISMATCH`／`KEY_MISSING`／`DESTROYED`（L5 已銷毀），
  竄改或遺失明示、不靜默；
  檢視（`voucherSignatureViews`）驗證通過才給圖檔 bytes。
- **保存／銷毀政策（L5）**：被任一傳票快照引用（含草稿）的版本
  不得銷毀（三時點重驗、明示引用數）；傳票列本不銷毀，被引用
  版本實務上長期保留。未被引用者可經雙人 `SIGNATURE` 批次銷毀
  （不受保存年限閘門約束，流程／備份／證明不減，執行人不得為
  申請人）；現行版本可銷毀，銷毀後視為未設定、不回退舊版；
  離職／停用不自動刪除。詳見 `docs/retention-gate-note.md`
  「簽名圖檔保存／銷毀政策」。
- **UI**：系統分頁「簽名圖檔（本人）」上傳／更換與預覽（明示
  保存／銷毀政策）；期間分頁「申請簽名銷毀」預覽引用狀況並申請
  雙人批次；傳票分頁
  選取傳票顯示制單／審核簽名圖或未設定提示與驗證狀態。UI 只傳
  目前操作者、不自做角色檢查。JavaFX 視覺已於 2026-12-22 本機 Xvfb 驗證（10 畫面渲染、125%／150% 縮放模擬、表頭字型偵測落 Noto Sans CJK TC）；Windows 桌面仍待確認（表頭實際落微軟正黑體、範例傳票 PDF 中文呈現）；
  圖檔預覽渲染未在 Xvfb 截圖涵蓋範圍，桌面確認時一併看
  （靜態接線檢查見 `FxmlWiringTest`）。

## 4. 傳票匯出與列印 PDF（AD 批）

- 單張：`VoucherExportService.exportVoucherCsv(voucherId, target)`／
  `exportVoucherXlsx(voucherId, target)`。
- **批次（E4）**：`exportVouchersCsv(startDate, endDate, target)`／
  `exportVouchersXlsx(...)` 依日期區間（含起訖日）匯出單一檔案，
  表頭列加明細列，每列含公司名稱快照、傳票號碼／日期／名稱、
  `voucher_type`、狀態、科目、摘要、金額、制單／審核／核准人、
  制單／審核簽名版本與 SHA-256（K 批）；
  空區間產生僅含表頭的檔案並回傳 0 張，不合法區間拒絕。
- 公式注入防護沿用 `ReportService` 模式：CSV 以 tab 前綴中和 `=`、`+`、`-`、`@`
  開頭文字並加引號；xlsx 一律 STRING 儲存格、危險開頭加單引號，永不建立公式儲存格；
  xlsx 以 SXSSF 串流寫入。
- 傳票分頁「匯出傳票」「批次匯出」按鈕可選 CSV 或 xlsx。
- **簽名欄位（K 批）**：單張與批次匯出（CSV／xlsx，共用列建構、
  行為一致）皆加制單／審核簽名版本與 SHA-256 欄位；未設定時版本
  欄明示「未設定簽名圖檔」。**xlsx 不嵌入簽名圖片**（僅版本與
  雜湊，圖片呈現由 AD 批列印 PDF 嵌入）。
- **列印 PDF（AD 批）**：`VoucherPdfExportService.exportVoucherPdf(voucherId, target)`，
  傳票分頁「列印 PDF」按鈕存檔。零新依賴手寫最小 PDF 1.4
  產生器（純 JDK；既有依賴無 PDF 能力、新依賴本機無法驗證）。
  中文字型採 Adobe 標準 CJK 參照（MSung-Light／
  UniCNS-UCS2-H）不內嵌子集：呈現依賴閱讀器提供的 CJK
  字型，字形／字寬跨閱讀器可能略有差異；Poppler 系閱讀器
  需 poppler-data 提供 UniCNS-UCS2-H CMap，缺之中文不呈現
  （2026-12-22 本機實測；Acrobat／Chrome 內建對映）。
  identity CMap 替代方案實測字形錯位，不採（已知限制）；
  附 ToUnicode CMap，文字可搜尋／複製。ASCII 金額用
  Helvetica。僅已過帳傳票可列印，草稿／作廢拒絕；列印為
  唯讀動作、沿用傳票檢視權限。內容含公司名稱快照、傳票
  號碼／日期／名稱／摘要、分錄明細、借貸合計、制單／審核／
  核准簽名欄；簽名圖僅驗證通過時嵌入（JPEG 直嵌
  DCTDecode、PNG／GIF 解碼嵌入、透明 SMask），未設定或
  異常留姓名與空白欄並註明；PDF 明示簽名圖為內部簽核、
  非政府 CA 電子簽章。分錄多列自動分頁、表頭重複、頁碼。

## 5. 必要附件規則（原始憑證）

- 設定存於 `system_meta`：
  - `attachment_rule_mode`：`WARN`（預設）／`ENFORCE`；
  - `attachment_rule_types`：適用傳票名稱清單，以逗號分隔
    （如 `收款傳票,付款傳票`；全新帳套初始化即寫入此二種類＝規則
    啟用，既有帳套未設定時為空＝規則未啟用）；
  - `attachment_rule_threshold_minor`：金額門檻（分，傳票借方總額達門檻才適用；預設 0）。
- 設定方法：`VoucherService.setAttachmentRule(mode, types, thresholdMinor, operator)`，
  僅 CHECKER 可改；讀取：`getAttachmentRule()`。系統設定分頁「必要附件規則」
  區塊提供設定 UI（2026-12-13 D 批）：顯示現行規則、切換模式、勾選適用
  種類、設定門檻（元）；CHECKER 強制在服務層，UI 只傳目前操作者。
- 過帳檢查（`VoucherService.post`）：種類在清單內、金額達門檻、且無狀態為
  `ACTIVE` 的附件時——
  - `WARN`：須由 CHECKER 填寫例外理由方可過帳（`post(id, reviewer, reason)`），
    理由寫入審計紀錄（`ATTACH_RULE_WARN_EXCEPTION`）；未填理由即拒絕並提示。
  - `ENFORCE`：一律拒絕過帳，即使有例外理由。
- AG 批（2026-12-23，不升 schema）：**全新帳套**初始化時即寫入
  `WARN`＋收款傳票、付款傳票＋門檻 0，規則開箱啟用——收款／付款
  傳票無有效附件過帳須 CHECKER 填例外理由（轉帳傳票不適用）；
  **既有帳套不自動改變**，未設定者維持種類清單為空、規則未啟用，
  須由 CHECKER 自行設定適用種類啟用（或調整模式／門檻／種類）。
  本批不改變整體 FAIL 判定與教學／內部原型定位。

## 6. 另行保管索引

- 原始憑證未能隨傳票裝訂時，另行保管並編製索引備查。
- 程式：`CustodyService.registerCustody(voucherId, attachmentId, custodian,
  storageLocation, custodyDate, custodyNo, notes, operator)`，
  至少須對應一張傳票或一個附件；保管人、處所、日期、編號必填；
  保管編號 `custody_no` 僅有效列（`ACTIVE`）唯一（schema v12 partial
  unique index），重複登記報錯。
- 作廢更正（schema v12，H1）：登記錯誤不改寫歷史——
  `CustodyService.correctCustody(custodyId, voidReason, custodian,
  storageLocation, custodyDate, custodyNo, notes, operator)` 僅 CHECKER
  可執行、理由必填；原列標記 `VOID`（`void_reason`／`voided_by`／
  `voided_at`）保留備查，同交易插入新列（`supersedes_id` 指向原列、
  對應傳票／附件沿用原列），寫入 `CUSTODY_VOID_CORRECT` 審計。
  作廢後可沿用同一保管編號重登；新編號與其他有效列衝突時拒絕；
  已作廢列不可重複作廢。預設查詢（`listByVoucher`／`listAll`）僅回
  有效列，含歷史查詢用 `listByVoucherIncludingVoid`／
  `listAllIncludingVoid`。
- 調閱登記：`CustodyService.recordAccess(custodyId, accessedBy, purpose, operator)`，
  調閱人、時間（系統時間）、事由寫入 `custody_access_log`；
  已作廢紀錄不可登記調閱（請用更正後紀錄），既有調閱紀錄保留可查。
- 權限：登記保管僅 MAKER／CHECKER；作廢更正僅 CHECKER；
  調閱登記 MAKER／CHECKER／AUDITOR 可；ADMIN 不可操作。
- UI：傳票分頁「保管登記」按鈕開啟對話框（登記＋含作廢歷史清單＋
  調閱登記＋作廢更正；選取紀錄預填原資料，改錯處並填理由送出，
  CHECKER 強制在服務層）。

## 7. 已過帳附件作廢閘門

- `AttachmentService.voidAttachment`：所屬傳票已過帳時，作廢僅限 CHECKER、
  理由必填，並寫入 `ATTACH_VOID` 審計紀錄；檔案保留、狀態改為 `VOID`、
  歷程可查。作廢不是銷毀，**不經保存年限屆滿閘門**——保存年限閘門
  （商業會計法第 38 條）只約束真正刪除檔案的銷毀路徑。
  三參數 `deleteAttachment(attachmentId, reason, operator)`
  單人刪除路徑自 J 批起**已封堵、不可執行刪除**：僅做保存閘門
  檢查（年限屆滿＋實際決算完成日登記＋未了結判定，草稿／作廢
  傳票附件亦受年限與完成日兩道檢查），檢查通過後仍拒絕並寫
  `DESTROY_DENIED` 審計、導向保存屆滿雙人批次流程
  （`DestructionExecutionService`，申請≠核准、執行人≠申請人、
  執行前備份、銷毀證明）；已銷毀附件重複呼叫亦拒絕。
  二參數 `deleteAttachment(attachmentId, operator)` 草稿直接刪除
  為草稿修正路徑（保存時鐘未起算），維持不設閘門，僅 MAKER／
  CHECKER 可執行。
  若作廢也要等保存年限屆滿，已過帳傳票的錯寫憑證（如發票字軌繕寫錯誤）
  在屆滿前將永遠無法作廢更正，故作廢與銷毀分開把關。
  草稿傳票附件維持原規則（MAKER／CHECKER、理由必填）。

## 8. 登帳期限（最遲兩個月）

- 規則：傳票日期早於過帳日往前推兩個月之日（嚴格小於 `今天 − 2 個月`），
  `post` 阻擋；恰滿兩個月當日不逾期；未來日期不視為逾期（法條針對遲延登帳）。
- 適用起始日：2026-01-01（本期期初）。此日之前的傳票日期視為歷史資料移轉，
  不溯及期限檢查，否則 2026 年以前的歷史傳票將永遠無法過帳；
  2026-01-01 之後的傳票一律受兩個月期限約束（見 PD-06）。
- 檢查放在 `VoucherService.createDraft`／`post`（Java 層），未用 DB 觸發器取今天日期。
- `createDraft` 只警告：寫入審計紀錄 `POSTING_DEADLINE_WARNING`，
  並可由 `VoucherService.postingDeadlineWarning(voucherDate)` 取得警告文字供 UI 顯示。
- `post` 阻擋時，CHECKER 可以例外核准：`post(id, reviewer, exceptionReason)`，
  例外理由必填，寫入審計紀錄（`POST_DEADLINE_EXCEPTION`）。
- 例外通道涵蓋所有過帳路徑（檢查都在 `VoucherService.post` 內）：
  調整分錄 `AdjustmentService.postAdjustment(id, checker, exceptionReason)`、
  年度結帳 `YearEndClosingService.reviewAndPostYearEnd(year, reviewer, exceptionReason)`
  （含 `closeYear` 四參數版）、年度反結帳
  `confirmReopenYear(year, reviewer, exceptionReason)`（含 `reopenYear` 五參數版）、
  期初餘額 `OpeningBalanceService.postOpeningBalance(id, reviewer, exceptionReason)`。
  結帳／反結傳票日期為該年度 12 月 31 日，作業延遲至次年逾兩個月才過帳時
  須附例外理由；期間分頁審核年結／反結遇此情形會提示輸入理由後重試。
  期初餘額不再以固定字串理由自動滿足例外，逾期時須由 CHECKER 明確提供理由。
- 不回溯阻擋既有已過帳傳票（只在 `post` 當下檢查）。

## 9. 應計／預收調整入口與逾期草稿清單（AF 批）

- 傳票分頁「應計／預收調整」快速入口：應計收入借方選
  1122 應收帳款（無條件收款權）或 1125 合約資產（未具無條件
  收款權，處理準則第 15 條）；預收收入實現借方選 2135 合約
  負債（第 25 條）或 2130 預收款項（非合約負債部分）。選科目
  與收入科目、金額、日期後帶入調整草稿
  （`AdjustmentService.createAccruedRevenueDraft`／
  `createUnearnedRevenueDraft`）；UI 僅入口與帶入，MAKER 制單、
  不同 CHECKER 以「調整傳票過帳」審核，職責分離由服務層強制。
  系統不自動判別收款權／合約負債性質，由制單人選科目。
- 傳票分頁「逾期草稿」清單：草稿建立超過 7 天
  （`VoucherService.OVERDUE_DRAFT_DAYS` 系統設計常數，不做
  設定 UI）仍未過帳者唯讀列示，選取跳轉至傳票清單該草稿；
  不自動作廢、不阻擋任何操作。未來日期傳票維持不限制
  （登帳期限僅針對遲延登帳，見 §8）。
