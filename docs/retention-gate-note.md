# 銷毀閘門預設值政策說明（P0-05，商業會計法第 38 條）

## 問題

商業會計法第 38 條：保存年限自「年度決算程序辦理終了之日」起算。
本系統以次年 6 月 30 日（股東常會承認財務報表期限）為未登錄年度的預設起算日。
舊行為：銷毀資格計算與銷毀核准直接以該預設值起算，審計紀錄中看不出該起算日
是「實際登錄的決算完成日」還是「未登錄時套用的預設值」——預設值在閘門上
實質等同實際完成日，違反第 38 條「自決算程序辦理終了之日起算」的本意。

## 決定（2026-12-11）：方案 (b)——允許但明確標示

未登錄實際決算完成日的年度，銷毀核准仍可通過，但必須明確標示為
「以預設日起算」並寫入審計紀錄：

- 核准時除 `DESTROY_APPROVE` 外，另於同一交易內寫一筆
  `DESTROY_APPROVED_WITH_DEFAULT_DATE` 審計紀錄，內文明確記載
  目標、會計年度、採用的預設起算日，以及「未登錄實際決算完成日，
  以預設次年 6 月 30 日起算；請儘速登記實際決算完成日」。
- `DESTROY_APPROVE` 內文同時註記起算依據：已登錄者
  `closingBasis=REGISTERED`，未登錄者
  `closingBasis=DEFAULT(未登錄實際決算完成日，以預設次年 6 月 30 日起算)`。
- 預設值本身保留為顯示用的 fallback，不刪除；純時間查詢
  （`isEligibleForDestruction`、`retentionExpiryDate`）仍以預設值計算供
  顯示與試算，但其結果不得單獨作為銷毀依據，實際銷毀前必須走核准流程。
- 正確做法是儘速以 `recordAnnualClosingCompletion` 登記實際決算完成日；
  已登錄實際完成日的核准不寫標示紀錄。

## 為何不選方案 (a)「未登錄時直接拒絕」

檢查既有測試對預設日起算銷毀的依賴後，方案 (a) 會立即破壞以下
無法由本項修改的既有測試（`RetentionAuditTest.java` 不在本項可改清單內）：

- `RetentionAuditTest` C03：2020 年度未登錄，以核心 overload 核准銷毀成功。
- `RetentionAuditTest` C08：2020 年度未登錄，以四參數舊簽章核准銷毀成功。
- `RetentionAuditTest` C18：2020 年度未登錄，已過帳附件經核准銷毀成功。
- `ComplianceAcceptanceTest` r12_p1_03 明確記載 main 模型「未登錄決算完成日者
  以次年 6 月 30 日為預設起算日」，並斷言 2019 年度憑證於 2035 年已屆滿
  （純時間查詢，不受方案 (b) 影響；方案 (a) 若擴及核准亦會衝擊其餘批次核准）。

方案 (b) 在不破壞既有測試的前提下，讓每一筆以預設值核准的銷毀都在審計鏈上
留下可追溯的標示；未來若要收緊為方案 (a)，須先將上述測試改為先登記實際
完成日再銷毀。

## 舊 API 旁路封堵（`setClosingCompletionDate`）

- 加入 CHECKER 角色檢查（`SessionContext.requireOperatorRole`，與
  `recordAnnualClosingCompletion` 同一白名單）：非 CHECKER 呼叫即拒絕。
- 禁止直接覆寫已登錄日期：已登錄者拋錯並指引走
  `correctAnnualClosingCompletion` 正式更正流程（僅能往後延、須附理由、
  留存更正歷程）；寫入改為 plain INSERT，不再以 upsert 覆寫。
- 日期規則不變：完成日必須晚於該年 12 月 31 日。

## 登記前未結檢查擴大（`hasUnsettledMattersForYear`）

舊版只查 `year_end_closings` 未完成狀態，但 `recordAnnualClosingCompletion`
的錯誤訊息寫「包含未過帳草稿」——現改為真的檢查：該年度存在 DRAFT 狀態
傳票（`vouchers.status = 'DRAFT'` 且 `voucher_date` 屬於該年度）即視為
未了結並阻擋登記。`vouchers` 表不存在時視為無（舊帳套相容）。

## UI 配合

Period 分頁「查詢決算完成日」已區分兩種狀態：已登錄者顯示
「已登記實際完成日」，未登錄者顯示「未登錄，顯示預設值」，並提醒
「銷毀核准若以預設日起算，將以『預設日起算』標示並寫入審計紀錄；
請儘速登記實際決算完成日」。

## 已知限制

- `requireEligibleForDestruction` 為事前檢查、不寫審計紀錄；以預設值通過
  該檢查者，標示責任在隨後的 `recordDestructionApproval` 核准紀錄。
- 標示僅證明「核准時未登錄實際完成日」，不回溯修正已核准紀錄的起算日；
  決算完成日事後登錄不改變已核准銷毀的效力，須另以人工覆核。
- 外部未了結事項（訴訟、稅務查核等）仍須人工於核准時另行確認，
  本服務不宣稱能自動偵測。
