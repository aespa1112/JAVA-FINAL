# 銷毀閘門預設值政策說明（P0-05，商業會計法第 38 條）

## 問題

商業會計法第 38 條：保存年限自「年度決算程序辦理終了之日」起算。
本系統以次年 6 月 30 日（股東常會承認財務報表期限）為未登錄年度的預設起算日。
舊行為：銷毀資格計算與銷毀核准直接以該預設值起算，審計紀錄中看不出該起算日
是「實際登錄的決算完成日」還是「未登錄時套用的預設值」——預設值在閘門上
實質等同實際完成日，違反第 38 條「自決算程序辦理終了之日起算」的本意。

## 決定（2026-12-11，改為拒絕制）：未登錄實際完成日者直接拒絕

未登錄實際決算完成日的年度，銷毀核准一律拒絕，不寫入 `destruction_log`；
錯誤訊息須明確指出該年度尚未登記實際決算完成日、須先登記後再申請銷毀。
正確做法是以 `recordAnnualClosingCompletion` 登記實際決算完成日後再申請銷毀。

- 預設值本身保留為顯示用的 fallback，不刪除；純時間查詢
  （`isEligibleForDestruction`、`retentionExpiryDate`）仍以預設值計算供
  顯示與試算，但其結果不得單獨作為銷毀依據，實際銷毀前必須走核准流程。
- 核准成功的 `DESTROY_APPROVE` 內文一律註記起算依據
  `closingBasis=REGISTERED`；已登錄實際完成日的核准不寫其他標示紀錄。
- `DESTROY_APPROVED_WITH_DEFAULT_DATE` 為方案 (b) 時期的歷史審計動作，
  拒絕制下不再產生；既有資料庫中若留有該動作紀錄，為歷史紀錄，
  決算完成日事後登錄不改變已核准銷毀的效力，須另以人工覆核。

## 為何由方案 (b) 改為拒絕制

2026-12-11 初版採方案 (b)「允許但明確標示」，是為不破壞當時既有測試對
預設日起算銷毀的依賴：

- `RetentionAuditTest` C03：2020 年度未登錄，以核心 overload 核准銷毀成功。
- `RetentionAuditTest` C08：2020 年度未登錄，以四參數舊簽章核准銷毀成功。
- `RetentionAuditTest` C18：2020 年度未登錄，已過帳附件經核准銷毀成功。
- `ComplianceAcceptanceTest` r12_p1_03 明確記載 main 模型「未登錄決算完成日者
  以次年 6 月 30 日為預設起算日」，並斷言 2019 年度憑證於 2035 年已屆滿
  （純時間查詢，不受拒絕制影響；其餘批次核准皆已登錄實際完成日）。

2026-12-11 使用者決定改為拒絕制後，上述測試已配合調整為先登記實際
完成日再銷毀（C03、C08、C18），另 `RetentionGateTest` G01、G03 改為斷言
未登錄年度拒絕銷毀；r12_p1_03 的純時間查詢斷言與已登錄批次核准不受影響。

## 舊 API 旁路封堵（`setClosingCompletionDate`）

- 加入 CHECKER 角色檢查（`SessionContext.requireOperatorRole`，與
  `recordAnnualClosingCompletion` 同一白名單）：非 CHECKER 呼叫即拒絕。
- 禁止直接覆寫已登錄日期：已登錄者拋錯並指引走
  `correctAnnualClosingCompletion` 正式更正流程（僅能往後延、須附理由、
  留存更正歷程）；寫入改為 plain INSERT，不再以 upsert 覆寫。
- 日期規則與新 API 統一：完成日不得早於該年 12 月 31 日（12 月 31 日當日
  可接受，與 `recordAnnualClosingCompletion` 同一規則；2026-12-12 A 批統一，
  原舊 API「必須晚於 12/31」的嚴格規則已廢止）。

## 登記前未結檢查擴大（`hasUnsettledMattersForYear`）

舊版只查 `year_end_closings` 未完成狀態，但 `recordAnnualClosingCompletion`
的錯誤訊息寫「包含未過帳草稿」——現改為真的檢查：該年度存在 DRAFT 狀態
傳票（`vouchers.status = 'DRAFT'` 且 `voucher_date` 屬於該年度）即視為
未了結並阻擋登記。`vouchers` 表不存在時視為無（舊帳套相容）。

## UI 配合

Period 分頁「查詢決算完成日」已區分兩種狀態：已登錄者顯示
「已登記實際完成日」，未登錄者顯示「未登錄，顯示預設值」，並提醒
「未登錄實際決算完成日的年度，銷毀核准一律拒絕；請先登記實際決算完成日
後再申請銷毀」。

## 已知限制

- `requireEligibleForDestruction` 為事前檢查、不寫審計紀錄；核准流程的拒絕
  由 `DESTROY_DENIED` 審計日誌留存，核心與批次 overload 一致（G 批
  2026-12-14 補齊批次 overload，內文含 batchId；寫入盡力而為，
  失敗不掩蓋原拒絕原因）。
- 拒絕制僅阻擋「未登錄實際完成日」的核准；決算完成日事後登錄不改變已核准
  銷毀的效力，須另以人工覆核。
- 外部未了結事項（訴訟、稅務查核等）仍須人工於核准時另行確認，
  本服務不宣稱能自動偵測。
