# 會計資料處理作業手冊（JAVA-FINAL，schema v8）

> 本文件描述本系統作業程序。系統為教學／內部記帳系統，**不得宣稱已通過正式法規合規認證**。
> 對外申報、報稅仍須經財政部官方平台與專業人員覆核。
>
> 正式內部控制制度文件（與程式功能分開驗收）：[IC-01 使用者權限管理](internal-control-01-access.md)、
> [IC-02 程式變更授權](internal-control-02-change.md)、[IC-03 資料輸入與輸出驗證](internal-control-03-validation.md)、
> [IC-04 備份及復原程序](internal-control-04-backup.md)、[IC-05 定期稽核程序](internal-control-05-audit.md)、
> [IC-06 人員交接程序](internal-control-06-handover.md)。

## 1. 資料輸入授權規範
- 登入後始得操作；正式環境（預設 `LEDGER_ENV=PRODUCTION`）禁止匿名。
- 角色白名單（fail-closed，未列出者一律拒絕）：

| 動作 | 允許角色 |
|---|---|
| 建立／修改／刪除傳票草稿、期初建草稿、年結建草稿 | MAKER |
| 審核過帳、結帳、反結帳、作廢草稿、發起紅字沖銷、備份、還原、年結覆核、銷毀核准 | CHECKER |
| 附件上傳／刪除、科目主檔新增 | MAKER、CHECKER |
| 人員帳號新增／停用／重設密碼 | ADMIN（僅此） |
| AUDITOR | 全系統唯讀，無任何寫入權限 |

- 制單與審核不得為同一人（職責分離）；沖銷發起人不得自行審核。
- 停用帳號立即使 Session 失效（跨執行緒撤銷，世代＋1；被撤銷者後續操作
  一律拒絕，不得退回測試身分）。
- 多租戶：租戶資料庫位於 `data/tenants/<uuid>.db`（UUID v3 衍生），須經
  `tenant_acl` 授權方可由 `DbManager.getForTenant` 開啟；未授權、路徑穿越、
  符號連結／Junction 跳脫皆拒絕；既有 `data/<租戶>.db` 舊庫仍可開啟。
  兩層授權（v8）：開啟租戶庫除租戶 ACL 外，另須目前使用者持有
  `user_tenants` 個人授權（兩者缺一即拒絕，fail-closed）；個人授權僅
  ADMIN 可核發／撤銷（`grantUser`／`revokeUser`），ADMIN 本人開啟租戶庫
  亦須個人授權。以檔案路徑開啟帳套（UI 選帳套，`DbManager.switchDatabase`
  ／`getForDb`）時，目標若為已註冊租戶的資料庫（DB 內部
  `system_meta.client_id` 優先、路徑檔名次之判定；改檔名複製、新建檔名
  冒用已註冊租戶皆受管制），同樣須通過兩層授權，拒絕時不切換現行帳套；
  備份／還原已註冊租戶庫亦須操作者持有兩層授權。預設教學庫
  `data/client_A.db` 與未註冊本地帳套維持原行為（2026-12-12 B1）；
  未登入且無測試身分者一律拒絕開啟租戶庫。
- 連線租用（lease）制（v8）：`DbManager.get()`／`getForTenant()` 每次皆回傳
  一條專屬租用連線，`close()` 即真正釋放；交易內部不得再以 `get()` 取得
  第二條連線，交易範圍內的工作一律共用外層傳入的同一條 `Connection`
  （固定資產取得／處分／耐用年限變更、調整分錄登記與已提列查詢皆已改為
  conn 傳遞；其餘交易流程原本即為 conn 傳遞）。
- 輔助租賃／上限／逾時回收（H2，2026-12-14）：系統型直連——租戶授權庫
  （`data/system/tenant_auth.db`，TenantSecurityService）、使用者帳號庫
  （`data/system_users.db`，AuthService）、備份檔／還原演練暫存庫
  （BackupService）——經 `DbManager.openAuxiliaryLease(path, kind)` 納入
  同一租賃登記記帳（kind 分 TENANT_AUTH／USER_AUTH／BACKUP），但不執行
  帳套 schema 遷移、不經租戶授權閘門（授權檢查本身即開啟授權庫，經閘門
  會遞迴）；入口以 kind＋路徑白名單（TENANT_AUTH／USER_AUTH 僅各自系統
  庫；BACKUP 僅既有檔案且不得為系統庫／租戶庫根目錄路徑）＋呼叫端檢查
  （正式環境僅對應服務可直接呼叫）限制用途，不得繞過授權開啟帳套庫。
  同時租賃總數（帳套＋輔助）上限 32 條（`MAX_ACTIVE_LEASES`），超過時
  新租賃以 SQLException 拒絕（訊息含目前數與上限）；授權檢查路徑在上限
  已滿時被拒即 fail-closed。非備份租賃開啟逾 30 分鐘
  （`LEASE_TIMEOUT_MILLIS`）未歸還者，於下一次新租賃開啟前掃描強制
  回收（不另開背景執行緒），回收盡力寫入目前帳套
  `LEASE_TIMEOUT_RECLAIMED` 審計（失敗僅 log 警告，不阻斷回收）；
  BACKUP 租賃豁免逾時回收（計入上限），避免長備份／演練中途斷連。
  `getActiveLeaseCount()` 為帳套＋輔助總數，另有
  `getActiveLeaseCountByKind(kind)` 依種類計數；
  `closeCurrent()`／`closeTenant()`／`closeAllTenants()` 僅關閉帳套
  租賃，不誤關輔助租賃。唯讀身分探測（讀 DB 內部 `client_id`）不納入
  記帳：其為唯讀、短命且位於授權判定路徑，納入會使上限已滿時的探測
  失敗改變授權判定面。

## 2. 會計科目代碼對照（摘要，v8 共 65 筆）
| 代碼前綴 | 類型 | 備註 |
|---------|------|------|
| 1xxx | 資產 ASSET | 含 1103 零用金、1104 約當現金、1142 進項稅額、1123 備抵呆帳、1511／1512 累計折舊、1701 電腦軟體、1711 累計攤銷；流動／非流動分類見 `classification` 欄位 |
| 2xxx | 負債 LIABILITY | 含 2123 應付設備款、2126 銷項稅額、2127 應付營業稅、2128 應付所得稅、2130 預收款項、2201 長期借款（NON_CURRENT） |
| 3xxx | 權益 EQUITY（3301 保留盈餘、3302 本期損益） | 年結後取結帳分錄實際餘額 |
| 4xxx | 收入 REVENUE | 銷貨收入一律以未稅淨額入帳（見第 3 節） |
| 5xxx | 費用 EXPENSE | 含 5208 折舊費用、5209 所得稅費用、5210 呆帳費用、5211 攤銷費用 |
| 6xxx | 製造成本 EXPENSE | 6101 直接材料、6102 直接人工、6103 製造費用、6201 勞務成本 |
| 7xxx | 營業外損益 | 7201 處分不動產、廠房及設備利益（REVENUE）、7202 處分不動產、廠房及設備損失（EXPENSE）；損益表列為營業外收支 |

僅末級（is_leaf）且啟用科目可入帳；統制科目（1100、1120、1200、1500、1700、2120、6100）不得直接記帳。
抵減科目（名稱含「累計」或「備抵」者，如 1123、1511、1711）正常方向為貸方。

## 3. 傳票、稅務與過帳
1. MAKER 建立 DRAFT（借貸必須平衡）。
2. CHECKER 審核過帳 → POSTED（不可刪改，僅紅字沖銷）。
3. 已結帳期間禁止新增／調整草稿至該期間。
4. **營業稅（5%，營業稅法第 10 條）**：銷貨／進貨一律以含稅總額經 `TaxService`
   拆分後入帳——稅額＝總額 × 5/105（HALF_UP 至**元**，因新臺幣記帳最小單位為元），
   淨額＝總額 − 稅額；入帳時再以分儲存。例：含稅銷貨 105,000 →
   借應收帳款 105,000／貸銷貨收入 100,000、銷項稅額 5,000；
   含稅 1,000 → 稅額 48、淨額 952。稅別：應稅 5%、零稅率、免稅、
   不可扣抵進項（營業稅法第 19 條，如交際應酬、職工福利、自用乘人小客車——
   其進項稅額併入成本／費用，不入 1142 進項稅額）。
   應納稅額＝銷項稅額 − 進項稅額（僅計已過帳傳票）；負數為留抵稅額。
   申報與繳納分錄（借 2126／貸 1142、2127；繳納借 2127／貸銀行存款）須由會計師另行建立，
   本系統不產生 401 申報書。
5. **作廢（VOID）**：僅 DRAFT 可由 CHECKER 附理由作廢，VOID 為終態、不可復原；
   已過帳傳票一律以紅字沖銷更正，不得直接作廢。
6. **期初餘額**：MAKER 建 `[OPENING BALANCE]` 草稿，另一位 CHECKER 過帳；
   同一日重複匯入、借貸不平衡皆拒絕。

## 4. 決算調整、月結與年結
- **決算調整（`AdjustmentService`）**：直線法折舊（以 1511 累計折舊為貸方，
  月提＝成本／耐用月數 HALF_UP，不得超過成本）、攤銷（5211／1711）、
  應計費用／收入、預付攤銷、預收實現、存貨盤點、備抵呆帳提列。
  調整分錄皆為平衡傳票（MAKER 制單、CHECKER 過帳），不直接改資料庫，
  摘要以「【調整】」前綴標示。
  固定資產登記於 `fixed_assets` 表（資產代號、成本、估計殘值、耐用月數、累計折舊科目、
  折舊費用科目）。系統設定分頁折舊區塊後有固定資產清單唯讀檢視
  （`FixedAssetService.listAssets`，可依 ACTIVE／DISPOSED／RETIRED 篩選；
  列編號、名稱、資產科目、成本、殘值、耐用年限、起始日、狀態、現行折舊方法，
  用量型另列主檔預估總量），不新增、不修改資產。取得時可登記估計殘值（預設 0，須 0 ≤ 殘值 < 成本）；
  可折舊總額＝成本 − 殘值，月提＝可折舊總額／耐用月數 HALF_UP，
  累計提列以可折舊總額為上限，帳面價值最低為殘值。取得建立借資產／貸現金（或應付）草稿；
  每月折舊借 5208／貸 1511，累計提列以可折舊總額為上限；同一資產同一月份僅能提列
  一次折舊（登記簿路徑：草稿建立時檢查，過帳時由 `VoucherService.post` 委派
  `AdjustmentService.assertNoDuplicateMonthlyDepreciation` 再檢查一次，補上先建兩張
  草稿再逐張過帳的缺口；未登記資產的通用調整路徑不受此限，其上限仍由提足檢查控管）。
  作廢或已被已過帳紅字沖銷沖銷的原分錄不計入，故不阻擋同月重提；耐用年限追補／迴轉
  分錄不受重複提列檢查影響。已提列累計數（`accumulatedDepreciationPosted`）以摘要完整
  分隔標籤「（資產編號：FA-001）」／「資產編號：FA-001，」比對並跳脫 LIKE 萬用字元，
  前綴相同的編號（如 FA-001／FA-0010）不互相誤計；已被已過帳紅字沖銷沖銷的原分錄不計入。
  處分／報廢按理論帳面價值衡量損益
  （利益入 7201、損失入 7202，營業外損益），若有月份漏提或多提，差額於同一張分錄
  以折舊費用補提或迴轉，處分後累計折舊歸零；耐用年限變更依新年限追補
  或迴轉折舊，追補額以已過帳累計數為準。
- 月結：CHECKER 鎖定 `fiscal_periods`；有未過帳草稿時拒絕結帳。
  資料庫觸發器另行把關：傳票不得移入已結帳期間，傳票日期年月須與所屬期間一致。
- 年結前：十二個月均須 CLOSED、無 DRAFT、無未完成沖銷草稿、年度結帳紀錄唯一。
- 年結產生 `voucher_type=YEAR_END_CLOSE` 傳票，並寫入 `year_end_closings` 狀態機；
  收入費用結轉至 3302，再將淨利／淨損結轉至 3301。
- 年結後報表：3301／3302 以已過帳結帳分錄實際餘額為準（B08／B09 測試覆蓋）；
  反結後回復未結帳計算。
- 反結：僅 CHECKER；後續年度已結者須先反結；產生紅字草稿待第二人過帳。

## 5. 報表（EAS 分層）
- 損益表分層：銷貨收入、銷貨成本、毛利、營業費用、營業利益、營業外收支、
  稅前淨利、所得稅費用（5209）、稅後淨利。
- 資產負債表：流動／非流動分類（`accounts.classification`）、權益含 3301／3302。
- 權益變動表：期初權益、本期淨利、股利、其他綜合損益（佔位）、期末權益。
- 現金流量表（完整間接法）：營運／投資／籌資三分段，營運資金變動、折舊／
  攤銷／呆帳加回、處分損益調整，非現金交易（如賒購設備）單獨揭露，
  推算期末現金須與帳列現金一致（另勾稽資產負債表現金）。
- 報表只計已過帳傳票；CSV 與 xlsx 匯出欄位與金額一致，僅匯出已過帳傳票。
  公式注入防護：xlsx 文字儲存格永不為公式，=／+／-／@ 開頭者（含前導空白）
  加單引號前綴；CSV 則加 tab 前綴。
  xlsx 以 POI SXSSF 串流寫入（記憶體僅保留最近 100 列，其餘 flush 至暫存檔，
  完成後 dispose 釋放；報表與單張傳票匯出皆然），大報表（如總分類帳明細）
  不因列數膨脹記憶體；匯出內容、欄位與公式注入防護與串流化前相同。
- 比較期報表：試算表、資產負債表、損益表、權益變動表、現金流量表皆有
  本期＋上期欄位版本（CSV 與 xlsx 欄位一致）；總分類帳為逐筆明細，不做比較期欄位。
  報表分頁的比較期 Excel 匯出按鈕以上期區間 DatePicker（預設去年同期）
  指定上期；資產負債表比較期僅用截止日（本期截止日＝查詢結束日）。

## 6. 備份復原與資料保存程序
1. 使用系統「一鍵備份」或 `BackupService.backup`（僅 CHECKER）。
2. 還原前確認僅 CHECKER 操作，並先備份現行庫。
3. 還原後執行 `PRAGMA integrity_check`。
4. **保存年限（商業會計法第 38 條，強制執行）**：憑證 5 年、帳簿及報表 10 年，
   自年度決算程序辦理終了之日起算，翌日起方可銷毀；未設定終了日時預設為
   次年 6 月 30 日（股東會承認期限），CHECKER 可以 `retention_closing` 登記
   實際決算程序終了日（不得早於該年 12 月 31 日，12 月 31 日當日可接受），屆滿日即以該日為起算基準；
   期間分頁「決算完成日」操作列提供查詢、登記、更正（須附理由、僅能往後）
   與更正歷程查看；登記／更正僅 CHECKER，由 `RetentionPolicyService` 強制，
   UI 僅傳遞目前登入操作人並呈現服務層的權限錯誤，不另設角色檢查；
   未屆滿、未了結事項（期間未結帳、傳票非 POSTED、沖銷未完成、查無紀錄）、
   未登記實際決算完成日、無 CHECKER 核准或無理由者，`RetentionPolicyService` 一律拒絕銷毀核准，
   並寫入 `destruction_log` 與審計日誌。年度決算終了日可由 CHECKER 更正
   （須附理由、僅能往後，歷次更正留存於 `annual_closing_completion_history`）；
   銷毀核准以批次管理，同一資料＋標的不重複核准。
   屆滿後實際銷毀（J 批，schema v13）走期間分頁「保存屆滿銷毀（雙人批次）」：
   CHECKER 申請（確認系統列出的附件／保管清單與銷毀前雜湊）→ 另一位
   CHECKER 核准（申請≠核准；系統僅一位 CHECKER 時須另建第二位帳號）
   → CHECKER 執行。銷毀範圍僅附件檔案與保管索引對應關係，傳票列與
   分錄列保留；附件／保管紀錄列標記已銷毀保留備查。執行前系統自動
   加密備份，備份失敗中止銷毀；執行後寫入不可變銷毀證明。部分失敗
   時依畫面清單修復後重跑未銷毀項。申請、核准、執行三時點皆重新
   驗證屆滿、實際完成日登記與未了結事項，條件變化即拒絕。
   外部未了結事項（如訴訟、稅務查核）
   無系統內狀態可查，須由人工另行確認。
   會計年度為曆年制；商業會計法第 6 條允許之非曆年制會計年度，本系統不支援
   （期間模型以曆年月建置，為已知限制）。
5. 帳套檔：`data/client_*.db`；租戶庫：`data/tenants/<uuid>.db`；
   租戶授權庫：`data/system/tenant_auth.db`；系統帳號：`data/system_users.db`。
   建議定期離線備份；備份檔本身無加密、無異地備份排程，正式環境請另行規劃。

## 7. 系統定期稽核程序
- 執行「報表勾稽檢查」：試算借貸平衡、試算 vs 總帳、資負平衡、損益 vs 3302。
- 抽查審計日誌 `audit_log` 與 `data/auth_audit.log`。
- 執行 `AuditDao.verifyAuditChain()` 驗證 SHA-256 雜湊鏈；
  驗證失敗表示日誌曾被竄改（舊版無雜湊列標示為 `LEGACY_NO_HASH`，無法驗證）。
  雜湊鏈僅能偵測竄改，不能使檔案防竄改。
- 檢視登入失敗鎖定與停用帳號。

## 8. 原始憑證管理
- 傳票可掛載附件（AttachmentService）：上傳時計算 SHA-256 存入資料庫，
  讀取時驗證雜湊，不符即拒絕；舊檔無雜湊者標示 `UNVERIFIED_LEGACY`、可讀但不宣稱已驗證。
  另以 HMAC-SHA256 簽章防偽冒，簽章金鑰存於帳套外的外部 keystore
  （預設 `~/.ledger_security/`，可由 `ledger.hmac.keystore.path` 指定），
  可由 CHECKER／ADMIN 輪替（舊版金鑰保留供驗證舊附件）；附件可作廢（void），
  作廢須附理由並留審計軌跡。
- 大小上限 10 MB；副檔名白名單 pdf／jpg／jpeg／png／txt／csv／xlsx（`.gif`、`.exe` 等拒絕）。
- 附件與傳票 ID 關聯保存；已過帳傳票附件不可直接刪除，且不得早於其傳票
  保存年限屆滿前銷毀；屆滿後實際銷毀須經 J 批雙人批次流程（申請與核准
  為不同 CHECKER、執行前自動備份、銷毀證明），單人核准刪除路徑已封堵；
  銷毀後附件紀錄列標記已銷毀保留備查，審計軌跡完整。

## 9. 升級（schema v4 → v5 → v6 → v7 → v8）
- 新建帳套由 `schema.sql` 直接建立 v8 結構（65 筆科目、classification、fixed_assets、
  audit_log 雜湊欄位、retention_closing、期間一致性觸發器）。
- 舊帳套（v3）由 `DbManager.migrateToV4` 在交易內升級：補 audit_log 雜湊欄位、
  attachment／destruction_log 欄位、classification＋fixed_assets、31 筆新增科目
  （INSERT OR IGNORE，冪等）。升級失敗整筆回滾，版本號不前進。
- 舊帳套（v4）由 `DbManager.migrateToV5` 在交易內升級：`fixed_assets` 補處分／
  報廢欄位（disposal_date／disposal_proceeds_minor／retired_date／
  disposal_voucher_id），status CHECK 擴充含 RETIRED。升級失敗整筆回滾，版本號不前進。
- 舊帳套（v5）由 `DbManager.migrateToV6` 在交易內升級：`fixed_assets` 補殘值欄位
  （`salvage_value_minor`，預設 0，CHECK 0 ≤ 殘值 < 成本；舊資產殘值皆為 0，
  折舊行為不變）、補 7201／7202 營業外損益科目（INSERT OR IGNORE，冪等）、
  新建 `retention_closing` 表、新增三個期間一致性觸發器。
  升級失敗整筆回滾，版本號不前進。
- 舊帳套（v6）由 `DbManager.migrateToV7` 在交易內升級（r8–r13 移植）：
  新建 `annual_closing_completion_history` 表（決算終了日更正歷史）、
  `destruction_log` 補批次／紀錄日／起算日／狀態欄位與重複核准唯一索引、
  `voucher_attachments` 補 HMAC 簽章（`digital_signature`、`key_version` 等）欄位；
  遷移後執行 `verifyAndRepairSchemaIntegrity`（核心表與版本號檢查）。
  升級失敗整筆回滾，版本號不前進。
- 舊帳套（v7）由 `DbManager.migrateToV8` 在交易內升級：補入 r13 種子科目
  1103 零用金、1104 約當現金、2123 應付設備款（CURRENT）、2201 長期借款
  （NON_CURRENT），INSERT OR IGNORE，冪等；若舊庫曾自行建立同代號科目，
  不覆寫（請人工核對名稱／分類）。升級失敗整筆回滾，版本號不前進。
- 遷移檔備查：`MIGRATION-v4-tax-chart.sql`、`MIGRATION-v4-audit-retention.sql`、
  `MIGRATION-v4-adjust-eas.sql`（三者合併為單一 v4，版本號只升一次）、
  `MIGRATION-v5-fixed-assets.sql`（v4 → v5）、
  `MIGRATION-v6-optimization.sql`（v5 → v6）、
  `MIGRATION-v7-port-r8-r13.sql`（v6 → v7）、
  `MIGRATION-v8-seed-accounts.sql`（v7 → v8）。
