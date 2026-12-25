# Windows runner 視覺驗證（Batch BD）

本機 Linux 無 Windows、無 Microsoft JhengHei，遠端／後台主畫面、
表頭字型命中與傳票 PDF 中文呈現無法目視確認。本批以 GitHub
Actions `windows-latest` runner（真 Windows）補驗，不需在本機
安裝 Windows。

## 組成

- `tools/windows-visual/WindowsVisualHarness.java`：截圖 harness，
  放 `tools/` 不進任何產品 fat jar（BB／BC 物理隔離不受影響），
  不改生產程式碼。同一 JVM 內以隔離暫存目錄種子帳套
  （`data/windows-visual-ledger.db`，相對路徑安全檢查要求）、
  in-process 啟動客戶伺服器與系統伺服器，系統連結設定完成且
  心跳 ACTIVE（Grace 顯示 ONLINE），依序登入並 Scene snapshot：
  1. `01-desktop-main.png` 桌面主畫面（表頭字型證據）
  2. `02-workstation-login.png`／`03-workstation-main.png` 遠端工作站
  3. `04-customer-admin-login.png`／`05-customer-admin-main.png`
     客戶伺服器後台
  4. `06-customer-admin-system-link.png` 系統連結分頁（Grace 顯示）
  5. `07-system-admin-login.png`／`08-system-admin-main.png` 系統後台
  6. `voucher-sample.pdf` 範例傳票 PDF（MSung-Light 參照字型），
     workflow 以 Edge headless（CDP 導航後實等 12 秒再截圖，
     `--screenshot` 會在 PDF viewer 渲染前就拍到空白灰畫面，
     2026-12-25 實測）截為 `09-voucher-pdf-edge.png`，並以
     像素顏色數檢查非空白，全空白使 job 明確失敗
- `.github/workflows/windows-visual.yml`：`windows-latest`、
  Temurin 17；先印 Windows 版本與 JhengHei 字型存在性，缺字型時
  嘗試 `Add-WindowsCapability Language.Fonts.Hant`，仍缺則明確
  失敗、不以替代字型宣稱通過；編譯並以軟體渲染
  （`-Dprism.order=sw`）跑 harness；Edge headless 截 PDF；
  截圖與診斷上傳 artifact `windows-visual`（`if: always()`）；
  最後驗證預期產物齊全，缺任一使 job 失敗。
- 診斷檔：`diagnostics.txt`（OS／Java／字型家族／表頭實際字型／
  每張截圖尺寸）、`runner-diagnostics.txt`、`edge-diagnostics.txt`
  （Edge 路徑／版本／截圖大小）。

## 觸發與判讀

- 相關路徑（harness、workflow、net 套件、HeaderFont、
  VoucherPdfExportService、resources）的 PR 自動觸發——這是
  合併前實跑路徑。`workflow_dispatch` 需本檔已在預設分支
  （main）才生效，供合併後手動重跑。
- 到 Actions 執行頁下載 artifact `windows-visual`，逐張目視：
  中文無豆腐字、表頭字型診斷為 Microsoft JhengHei、系統連結
  分頁 Grace 狀態與到期時間可見、Edge 截圖中 PDF 中文呈現。
- harness 任一預期截圖失敗 exit code 非 0；登入失敗另存
  `*-FAILED.png` 與狀態標籤文字於診斷，供迭代修正。

## 已知限制

- runner 映像（Windows Server 系）與使用者 Windows 11 zh_TW
  桌面不完全相同：字型集、顯示縮放、DirectWrite 細節可能有差；
  JhengHei 若靠 capability 安裝補上，證明的是「有字型時命中」，
  不等同 zh_TW 桌面預設環境。桌面實機確認仍是最終證據。
- Edge headless `--screenshot` 實測拍到空白灰畫面（viewer 未
  渲染，三組參數皆然），已改 CDP 實等截圖＋非空白檢查。
  Acrobat 呈現不在本驗證範圍。
- PowerShell 傳含點號的 `-D` 參數給 `mvn.cmd` 會被截斷
  （`-Dmdep.outputFile` 變 `.outputFile`，2026-12-25 實測），
  workflow 內 `-D` 參數一律加引號。
- harness 使用測試身分與種子帳號（`ledger.test`），僅供 CI；
  截圖為 Scene snapshot（軟體渲染），非桌面合成器截圖，
  視窗邊框／DPI 縮放行為不在範圍。
- 本機 Linux dry-run 僅證明流程（登入、截圖、PDF 產生）可通，
  內文字型無 CJK 時呈豆腐字屬預期，不是 Windows 證據。

## 首次實跑結果（2026-12-25，PR #49）

- runner：Windows Server 2025 Datacenter（build 26100），
  Microsoft JhengHei 原生存在（未靠 capability 安裝）。
- 桌面／工作站／客戶後台（含系統連結 Grace ONLINE）／
  系統後台主畫面中文全正常、無豆腐字；表頭字型診斷
  `headerFont.chosen=Microsoft JhengHei`，76 個表頭 label
  實測皆命中。
- 傳票 PDF 在 Edge（159.0.4402.55）中文完整渲染
  （MSung-Light 參照字型由 Edge 解析），表格框線與合計
  位置正常；種子長帳號名（visual_maker／visual_checker）
  在制單／審核／核准同一行有輕微重疊，屬長名稱排版觀察，
  非字型問題。
- `windows-visual`／`test`／`package` 三 check 全綠；
  upload-artifact v4 有 Node 20 棄用警告（非失敗）。
