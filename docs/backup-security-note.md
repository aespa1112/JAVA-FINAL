# 備份安全操作說明（P0-04）

> 適用系統：JAVA-FINAL（schema v17，2026-12-23 AQ 批同步；備份機制自 v11 起陸續補齊）｜程式：`BackupService`、`BackupController`
> 相關制度文件：`docs/internal-control-04-backup.md`（IC-04 備份及復原程序）
>
> 本文件說明程式實作的備份加密、金鑰保管與輪替、自動排程、異地備份、
> 完整性驗證與復原演練如何操作；實體保管與金鑰交接等管理程序見 IC-04。

## 1. 備份加密

- 新備份一律加密寫出，檔名為 `<帳套>_<yyyyMMdd_HHmmss>.db.enc`，不再產出明文 `.db` 備份。
- 演算法：**AES-256-GCM**（256 位元金鑰、12 位元組隨機 IV、128 位元驗證標籤）。
- 加密檔格式（檔頭起）：

  | 欄位 | 長度 | 內容 |
  |---|---|---|
  | magic | 4 位元組 | ASCII `ENC1`（供識別加密備份） |
  | 金鑰版本長度 | 1 位元組 | 其後版本字串的位元組數 |
  | 金鑰版本 | N 位元組 | UTF-8，例如 `v1` |
  | IV | 12 位元組 | 每次備份隨機產生 |
  | 密文 | 其餘 | AES-256-GCM 密文（驗證標籤附於尾端） |

- 備份流程：備份前 `PRAGMA wal_checkpoint(TRUNCATE)`＋`integrity_check`，
  以 `VACUUM INTO` 產出一致性快照到擁有者專屬暫存目錄，AP 批起連同
  附件檔與簽名圖檔打包為 ZIP bundle（見 §1.1）後加密寫出，明文暫存
  加密完成後覆寫刪除。金鑰庫不可用時備份直接失敗，**不產出明文備份**
  （fail-closed）。

### 1.1 附件／簽名圖檔納入備份（AP 批，2026-12-23，不升 schema）

- 新備份明文內容為 ZIP bundle（`ZIP_BUNDLE_V1`）置於同一 `ENC1`
  加密容器內：`database.db`（VACUUM 快照）＋`manifest.json`（格式、
  建立時間、database 與每檔的相對路徑 `zipPath`／`storedPath`、
  SHA-256、大小、HMAC 已驗證標記）＋`attachments/`（附件檔，
  沿用 `attachments/<帳套>/<傳票>/<檔>`）＋`signatures/`（簽名圖檔，
  由 `attachments/<帳套>/signatures/<使用者>/<檔>` 對映為
  `signatures/<帳套>/<使用者>/<檔>`；還原落點以 manifest 的
  `storedPath` 為準）。
- 打包範圍：DB 引用之未銷毀附件（ACTIVE／VOID）與未銷毀簽名圖檔
  版本；已銷毀（DESTROYED／destroyed_at）不打包。打包逐檔驗證
  檔案存在、SHA-256 與 DB 紀錄、HMAC（既有
  `AttachmentService`／`SignatureImageService` 驗證路徑、共用外部
  keystore 與金鑰版本），異常如實寫入 manifest `integrity` 宣告
  （`MISSING`／`SHA_MISMATCH`／`HMAC_MISMATCH`／`KEY_MISSING`，
  正常為 `OK`）而不中止備份——銷毀前備份正是為遺失／竄改項目
  銷毀前留存，不得被其阻擋。無 HMAC 簽章的 legacy 附件以
  manifest 雜湊保護、標記 `hmacVerified=false`。
- 還原：解密後展開 bundle，驗證 manifest 雜湊／大小、ZIP 項目與
  manifest 完全對應（無多餘／缺漏／重複、路徑穿越拒絕）、與展開
  DB 的附件／簽名紀錄逐筆對照（集合一致、DB SHA-256 與 HMAC
  相符，或 manifest `integrity` 異常宣告與 DB／HMAC 現況一致）；
  未宣告之不一致拒絕還原（目標庫與圖檔皆未動）並寫審計
  `RESTORE_BUNDLE_MISMATCH`。宣告異常者如實還原（遺失者不安裝、
  竄改者還原竄改內容），`RESTORE` 審計記載 `integrityIssues`
  筆數，還原後附件／簽名驗證仍呈現 `FILE_MISSING`／`MISMATCH`，
  不假裝完好。通過後 DB 與圖檔一併還原：圖檔安裝至
  `storedPath` 落點，既有同名檔先暫存，還原中途失敗時圖檔與 DB
  一併回復；bundle 外的既有檔案**不刪除**（還原不清除未知檔案，
  孤兒檔須人工複核）。`RESTORE` 審計記載 bundle 格式與檔案數。
- 排程備份與銷毀前備份同走 `BackupService.backup` 路徑，自動涵蓋
  圖檔（銷毀前備份還原可回復圖檔；其保存／清理政策見 §8.1 不變）。
- 復原演練涵蓋圖檔：展開 bundle 並驗證 manifest 雜湊與 HMAC
  （不安裝圖檔），notes 記載 `bundle=ZIP_BUNDLE_V1; bundle_files=N;
  bundle_manifest_hmac=ok; bundle_integrity_issues=N`；銷毀前備份到期清理的後續備份解密抽驗
  同樣驗證 bundle。
- 舊格式相容：AP 批前純 DB 加密備份（解密後為 SQLite 明文）與舊
  明文備份維持可還原（明文仍須 CHECKER 明確確認，見 §3），演練
  notes 記載 `bundle=legacy-db-only`；舊備份不含圖檔，還原不動
  現行圖檔。

## 2. 金鑰保管

- 資料加密金鑰（DEK）：每版 32 位元組隨機產生，存於**外部 keystore**
  （與附件 HMAC keystore 相同模式、各自獨立的金鑰域）。
- keystore 位置：預設 `~/.ledger_security/backup_keys.properties`，
  可由系統屬性 `ledger.backup.keystore.path` 指定。
  **禁止**與 `data/`、備份目錄（`backup/`）、附件目錄（`attachments/`）共置；
  路徑含符號連結、讀取期間被替換（TOCTOU）時拒絕使用。
- keystore 內容（properties）：
  `active_version`（目前版本，如 `v1`）、`backup_key.<版本>`（DEK 經 KEK
  加密後的 `ENCv1:<iv hex>:<密文 hex>`）、`history.<版本>`（建立／輪替紀錄）。
- KEK（金鑰加密金鑰）：與 keystore 同目錄的 `.backup_kek_store.bin`
 （標記 `DPAPI:` 或 `PBKDF2`）與 `.backup_kek_salt.bin`。
  Windows 優先以 DPAPI（CurrentUser）保護，否則降級為 PBKDF2
  （PBKDF2WithHmacSHA256、120,000 次迭代、256 位元、鹽值 32 位元組）＋作業系統
  ACL 保護。keystore 檔與 KEK 檔權限皆收緊為僅擁有者可讀寫（POSIX 0600／
  Windows 僅擁有者 ACL），權限設定失敗時拒絕使用。
- **金鑰遺失＝備份無法解密。** keystore 與 KEK／鹽值檔須與備份檔分開保管、
  另行備份（IC-04 §3、§7）；金鑰檔本身絕對不要放進備份目錄或資料庫內。
- 備份檔頭記錄金鑰版本，輪替金鑰後舊備份仍可用舊版金鑰解密
  （keystore 保留舊版 `backup_key.<版本>`）。
- **金鑰輪替（F3）**：主工具列「輪替備份金鑰」（CHECKER-only＋
  `BACKUP_KEY_ROTATED` 稽核）產生新版資料加密金鑰（DEK）並啟用，
  新備份改用新版 DEK，舊版保留供舊備份還原。架構披露：備份檔實際
  加密金鑰為版本化 DEK（以 KEK 包裝存於外部 keystore）；輪替 DEK
  直接更換新備份的金鑰材料。僅換 KEK 重新包裝不會改變備份檔金鑰，
  且 keystore 與 KEK 儲存為兩個檔案、無法原子替換，中途崩潰可能使
  全部備份無法解密，故採 DEK 版本輪替。

## 3. 舊備份相容

- 無 `ENC1` 檔頭的檔案視為**未加密明文舊備份**，維持可還原，但須
  **CHECKER 明確確認**（F4：UI 專屬警告對話框／service 層
  `confirmPlaintext` 參數）；未確認拒絕還原並寫入
  `RESTORE_PLAINTEXT_DENIED` 稽核警告。
- 確認後還原舊備份時寫入審計 `RESTORE_LEGACY_PLAINTEXT`（並保留既有
  `RESTORE` 紀錄），提醒管理者該備份未加密；建議還原後立即重新備份，
  產出加密備份取代舊檔。
- 舊備份無 `.sha256` sidecar 且無 `backup_records` 紀錄時，checksum 視為
  「無參照」放行（見 §5）；有參照者一律比對。
- AP 批前純 DB 加密備份（`ENC1` 容器內為 SQLite 明文、無 bundle）
  同樣相容還原，僅不含附件／簽名圖檔（見 §1.1）。

## 4. 異地備份

- 第二備份目錄以帳套級設定存放於 `system_meta` 鍵 `backup_offsite_dir`，
  僅 CHECKER 可設定／清除（UI：備份相關畫面的「設定異地備份目錄」；
  留空即清除設定）。目錄須為**絕對路徑**，不得與主備份目錄相同，
  不得位於 `data/` 或 `attachments/` 內。
- 備份時同步複製一份**加密備份＋`.sha256` sidecar**到第二目錄，
  複製後對異地複本重新計算 SHA-256 並與主備份比對，
  結果寫入 `backup_records.offsite_path`／`offsite_verified`（1＝驗證通過）。
- 異地複製或驗證失敗**不拖垮主備份**，但寫入審計 `BACKUP_OFFSITE_FAILED`
  並記 `offsite_verified=0`；管理者應定期檢查 `backup_records` 是否有
  未驗證的異地備份。
- **本系統不提供雲端上傳。**「異地」指本機另一路徑（例如不同辦公室的目錄、
  外接儲存媒體），須由企業以實體程序落實離線保管，不得對外宣稱有雲端備份。

## 5. 檔案級完整性驗證

- 備份時對寫出的加密檔計算 **SHA-256**，寫入兩處：
  備份檔旁的 sidecar 檔（`<備份檔名>.sha256`，內容為
  `<hex>␣␣<檔名>`，與 `sha256sum` 格式相容）與 `backup_records.sha256_hex`。
- 還原／演練前先比對 checksum：sidecar 優先，其次查 `backup_records`
  （以檔案絕對路徑比對）。**不符即拒絕還原**，並寫入審計
  `RESTORE_CHECKSUM_MISMATCH`；現行帳套不受影響（拒絕發生在關閉現行連線之前）。
- 加密備份另有 GCM 驗證標籤：解密時標籤不符亦拒絕還原
  （訊息為「備份解密失敗（金鑰不符或檔案已竄改）」）。
- 還原前後皆執行 `PRAGMA integrity_check`（還原前驗證解密後明文，
  還原後驗證目標庫）；未通過即中止。
- 還原前檔案完整性檢查為**三態結果**（I4，
  `BackupService.checkFileIntegrity`）：通過／損壞（integrity_check
  非 ok、非 SQLite 檔）／**無法檢查附原因**（連線租賃已達上限＝
  系統忙、路徑不符備份檢查允許範圍、檔案不存在等，原因以結構化
  原因碼區分、不比對訊息措辭）。無法檢查對檔案好壞沒有結論，
  **絕不誤報通過**：還原在此狀態維持拒絕（fail-safe），訊息明示
  「目前無法進行完整性檢查」與原因，排除原因（如釋放連線）後再試，
  不再一律誤報檔案損壞。

## 6. 備份／還原紀錄表

`backup_records`（schema v9 已建表）：

| 欄位 | 內容 |
|---|---|
| `created_at` | 紀錄時間（`yyyy-MM-dd HH:mm:ss`） |
| `operator` | 操作人 |
| `file_path` | 備份檔絕對路徑 |
| `file_size_bytes` | 備份檔大小（位元組） |
| `sha256_hex` | 備份檔 SHA-256 |
| `encrypted` | 1＝加密備份；0＝未加密（還原舊備份時寫入的列） |
| `offsite_path` | 異地複本絕對路徑（無異地為空） |
| `offsite_verified` | 1＝異地複本 SHA-256 驗證通過 |

- 每次**備份**寫入一筆（備份完成後寫入現行庫）。
- 每次**還原**寫入一筆（還原成功後寫入已還原的新庫，描述所用的備份檔；
  異地資訊沿用還原前查到的原紀錄）。
- 還原另寫審計：`RESTORE`（既有）、舊備份加寫 `RESTORE_LEGACY_PLAINTEXT`、
  checksum 不符加寫 `RESTORE_CHECKSUM_MISMATCH`；異地設定變更寫
  `BACKUP_OFFSITE_DIR_SET`、異地失敗寫 `BACKUP_OFFSITE_FAILED`。

## 7. 復原演練

- UI：備份相關畫面的「復原演練」（CHECKER-only），選取備份檔後執行。
- 程式流程（`BackupService.runRestoreDrill`）：
  1. 比對 checksum（不符即演練失敗，不拋例外，照常寫 FAIL 紀錄）；
  2. 解密（如為加密備份）到暫存資料庫；
  3. 對暫存庫執行 `PRAGMA integrity_check`，並讀取 `schema_version` 與
     `client_id` 記入結果說明；
  4. 業務內容檢查（N3，暫存庫連線上唯讀執行）：已過帳傳票逐張借貸
     平衡（借方合計＝貸方合計且分錄筆數大於 0）、審計雜湊鏈驗證
     （`AuditDao.verifyAuditChain(Connection)` 連線版；舊庫缺雜湊欄位
     時僅對暫存副本補欄）、傳票／已過帳傳票／分錄筆數記入 notes；
     任一不符演練記 FAIL 並在 notes 指出原因（不平衡傳票編號、雜湊鏈
     損壞列，清單截斷並記載總數），不拋例外（維持現行回傳慣例）；
  5. 刪除暫存庫。**全程不動現行帳套。**
- 結果寫入 `restore_drill_records`：`drill_at`、`operator`、
  `backup_id`（關聯 `backup_records`，無紀錄者為空）、`result`
  （`PASS`／`FAIL`）、`notes`（加密狀態、checksum 狀態、integrity_check
  結果、schema 版本、client_id、傳票／分錄筆數、業務檢查結果或失敗
  原因）；另寫審計 `RESTORE_DRILL`。
- 演練驗證「備份檔可解密、可開啟、結構完整」並做上述業務內容檢查
  （借貸平衡、審計雜湊鏈、筆數）；科目餘額與報表正確性仍須另以
  報表核對，演練不重算餘額；AP 批起另驗 bundle 圖檔 manifest／HMAC（不安裝）；
  演練排程與結果追蹤見 IC-04。

## 8. 自動排程與保留份數（F1／F2）

- 程式內排程：啟動時檢查、運行中每 30 分鐘檢查；**程式須開啟且
  CHECKER 已登入才會執行**（不做外部 CLI 排程，未登入／非 CHECKER
  跳過不備份，不繞過 session 規則）。
- 設定（主工具列「備份排程」，CHECKER-only＋`BACKUP_SCHEDULE_SET`
  稽核，存 `system_meta`）：啟用／停用、模式（間隔小時或每日時間）、
  保留份數（預設 14）；備份目錄沿用既有備份設定，排程備份走既有
  加密路徑（含異地副本與紀錄），稽核 `BACKUP`＋`BACKUP_SCHEDULED`。
- AG 批（2026-12-23，不升 schema）：**全新帳套**初始化時即寫入排程
  啟用、間隔 24 小時、保留 14 份，開箱即排程（仍僅程式開啟且
  CHECKER 登入時執行，不開 session 後門；異地目錄仍須另行設定）；
  **既有帳套不自動啟用**，未設定者維持停用，須由 CHECKER 自行啟用。
  附件／簽名圖檔納入備份不在本批（AP 批已納入，見 §1.1）。
  本批不改變整體 FAIL 判定與教學／內部原型定位。
- 失敗寫入 `BACKUP_SCHEDULED_FAILED` 稽核並保存訊息，下次 CHECKER
  登入時 UI 提示、確認後清除；不做 email 等外部通知。
- 修剪：排程備份成功後，僅刪除系統自己建立且有 `backup_records`
  紀錄的加密備份（含 sidecar 與異地副本），保留最新 N 份、永遠保留
  最後一份成功備份，未知檔案不刪（`BACKUP_PRUNED` 稽核）。手動備份
  不觸發修剪。備份是副本，修剪舊備份不牴觸 5／10 年保存年限——
  正本（帳簿與憑證）保存在帳套內，保存年限約束正本而非備份副本。
  例外：銷毀前備份豁免修剪，見 §8.1。

## 8.1 銷毀前備份保存政策（O 批＋P 批 P1／P2，2026-12-16，不升 schema；現行 schema v17，AQ 帳冊銷毀前備份同政策）

銷毀（附件／保管／簽名雙人批次）執行前自動備份走既有加密備份路徑。
AP 批起備份為 ZIP bundle，**含附件／簽名圖檔本身**（見 §1.1）——
還原該備份可回到銷毀前的資料庫與圖檔狀態（回復窗口即本政策的
90 天保存理由）；AP 批前建立的銷毀前備份僅含資料庫。此備份的
保存政策如下：

- **標記與修剪豁免**：執行前備份於記錄批次備份路徑的同一交易內，
  在 `system_meta`（鍵 `destruction_pre_backup:<備份 SHA-256>`）標記
  與銷毀批次的關聯（批次編號、備份路徑與 SHA-256、備份時間、保存
  狀態、清理依據；標記編碼 v2，舊 v1 標記仍可讀、缺欄以批次／備份
  紀錄推導），執行完成回填銷毀執行時間與依據 `EXECUTED`；標記失敗
  隨交易回滾、銷毀中止。
  標記者**豁免排程份數修剪**（份數超限也不刪、不計入保留份數，
  保留份數只計一般備份），不會被悄悄修剪。O 批上線前既有批次／
  銷毀證明所指的執行前備份（無標記者）以批次／證明參照推導，
  同受豁免與下列清理政策。
- **到期自動清理（兩條件皆滿才刪）**：(1) 距起算點滿 **90 天**
  （常數 `BackupService.PRE_DESTRUCTION_BACKUP_RETENTION_DAYS`，
  文件明示、可依內部政策調整常數後重新部署，不提供執行期設定）；
  起算點為已執行者之銷毀執行時間、未實際執行者之備份時間（見下
  「未執行批次」）。(2) 起算點後已有一份**經唯讀解密抽驗通過**的
  成功加密備份（`backup_records` 加密紀錄、建立時間晚於起算點、
  檔案仍存在；後續銷毀批次的執行前備份亦可滿足）。解密抽驗（P2，
  比照復原演練暫存作法）：候選最新至舊至多 3 份逐份驗 checksum
  （有參照時）、加密檔頭、AES-GCM 解密、解密後 `integrity_check`
  與帳套基本表（`system_meta`／`vouchers`）；解密至擁有者權限
  暫存檔、唯讀檢查、不動現行帳套，檢查後覆寫（fsync）刪除暫存
  明文，不留殘留。任一份通過即滿足；全部驗不過（檔案竄改／損壞、
  金鑰遺失或版本不存在、非加密檔、解密後非完整帳套）視為條件
  未滿、**不刪**銷毀前備份，並寫警告審計
  `PRE_DESTRUCTION_BACKUP_DECRYPT_VERIFY_FAILED`（含失敗原因）。
  舊明文備份（`encrypted=0`）不計入候選、不作為刪除依據，須重新
  建立加密備份。兩條件缺一不刪。清理檢查掛在既有
  時機——**排程備份成功後**（本次排程備份即可能滿足條件二）與
  **銷毀執行後**——不新增背景執行緒、兩時機皆 CHECKER 登入情境，
  不破壞 session 規則（排程仍僅 CHECKER 登入時跑、不開後門）。
  兩時機皆未發生時備份保留更久（fail-safe 方向，不會提早消失）。
  刪除含 sidecar 與異地副本（比照既有修剪範圍），覆寫（fsync）
  後刪除，寫審計 `PRE_DESTRUCTION_BACKUP_EXPIRED_DELETED`；
  單份清理失敗不中斷主流程，記錄警告與審計
  `PRE_DESTRUCTION_BACKUP_CLEANUP_FAILED`，標記保留下次再試。
  目標為符號連結或非一般檔案時整份中止不刪（不跟隨連結）。
- **到期前提前刪除**：CHECKER 可於期間分頁「提前刪除銷毀前備份」
  提前刪除某批次全部保存中的銷毀前備份，**須填理由**（服務層
  強制 CHECKER 與理由，UI 僅傳目前操作者），覆寫（fsync）刪除
  含 sidecar 與異地副本，逐份寫審計
  `PRE_DESTRUCTION_BACKUP_EARLY_DELETED`（含理由）。批次尚未執行
  時提前刪除亦安全（日後執行重新備份並重新標記）；執行中銷毀的
  執行前備份受銷毀鎖保護，不會被競態刪除。
- **證明不可變**：刪除事實（時間、刪除者、理由、自動／提前）
  記於標記紀錄與審計；不可變銷毀證明內容不改，批次列的
  `backup_path`／`backup_sha256` 保留為歷史參照不清除。
- **未執行批次（P1）**：備份後閘門／清單重驗失敗中止時標記清理
  依據 `EXECUTION_ABORTED`（審計
  `PRE_DESTRUCTION_BACKUP_NOT_EXECUTED`；批次維持 APPROVED／
  PARTIALLY_EXECUTED 可重跑，重跑會重新備份、本份不再被執行流程
  需要），批次取消時同交易標記 `BATCH_CANCELLED`（取消審計含標記
  份數）。未實際執行者自**備份時間**起算 90 天納入到期清理
  （設計理由：該備份未對應任何銷毀、無回復窗口需求，90 天為保守
  寬限；仍須起算點後解密抽驗通過的後續備份，不因取消立即刪除）。
  若該批次其後實際銷毀（含部分執行），起算點延後至實際銷毀時間，
  不比回復窗口更早清理；**部分執行後取消剩餘項目者，已執行備份
  依據與起算點不變**（仍自銷毀執行起算）。O 批前 legacy 未執行
  批次（批次列有備份路徑、無執行時間）同以備份紀錄時間推導納入；
  備份時間無從查證（無 `backup_records` 紀錄）者不自動清理
  （fail-safe），仍可 CHECKER 填理由提前刪除。提前刪除路徑不變。

## 9. 權限

備份、還原、復原演練、異地目錄設定、排程設定、金鑰輪替、銷毀前
備份到期清理與提前刪除皆僅 **CHECKER** 可執行
（`SessionContext.requireOperatorRole` 白名單；ADMIN、MAKER、AUDITOR
一律拒絕）。還原拒絕訊息維持舊版措辭「僅會計師（Bob）有權操作備份還原」。

## 10. 已知限制

- 金鑰庫（keystore＋KEK＋鹽值）遺失或毀損時，所有加密備份皆無法解密，
  無後門可救回；須落實 IC-04 的金鑰異地保管。
- 異地備份為本機第二目錄複製，非雲端上傳、非即時同步；第二目錄的實體
  隔離（不同建築／離線媒體）由企業程序保證，程式只驗證複製完整性。
- 備份／還原／演練過程短暫使用明文暫存（F5）：備份快照置於備份
  目錄內的擁有者專屬暫存目錄，解密／演練暫存限制擁有者讀寫，用後
  覆寫（fsync）刪除。SQLite `VACUUM INTO` 須落盤為檔案、JDBC 未提供
  串流序列化，無法完全避免明文落盤；SSD 磨損均衡與檔案系統日誌使
  覆寫不保證物理抹除。Windows 以擁有者 ACL 取代 POSIX 權限，語意
  相近但非完全等同；權限強化失敗時記錄警告並繼續（不中斷備份）。
- 還原前的安全快照（`safety_pre_restore_<時間戳>.db`）為明文
  （限制擁有者讀寫），留存於備份檔所在目錄供還原失敗救回。
  M 批起還原成功後系統自動保留最近 3 份
  （`BackupService.SAFETY_PRE_RESTORE_RETENTION_COUNT`，排序以檔名
  時間戳新到舊為準），逾此覆寫（fsync）刪除並寫審計
  （`SAFETY_SNAPSHOT_PRUNED`）；只清理符合命名模式的一般檔案，
  符號連結不跟隨、不刪除目標；清理失敗不中斷還原，僅記錄警告
  （審計 `SAFETY_SNAPSHOT_PRUNE_FAILED`）。仍須依 IC-04 人工複核
  備份目錄（系統自動清理＋人工複核）。覆寫不保證 SSD 物理抹除，
  見上。
- 排程僅在程式開啟且 CHECKER 登入時執行；程式關閉期間不會備份，
  長假後首次登入才補跑到期備份（不補跑多次）。
- 復原演練業務檢查限於已過帳傳票借貸平衡、審計雜湊鏈與傳票／分錄筆數（N3），AP 批起另驗 bundle manifest 雜湊與圖檔 HMAC；科目餘額與報表正確性仍須另行核對，演練不安裝圖檔。
- 完整性檢查無法執行時（租賃上限已滿、路徑拒絕等）還原一律拒絕，
  不提供「略過檢查強制還原」的後門；系統忙時須待連線釋放後重試，
  演練在此情形記 FAIL 並於 notes 帶拒絕原因訊息。
- 跨客戶還原防護維持既有規則（`system_meta.client_id` 內容比對優先，
  其次檔名比對）；UI 以檔案路徑選取帳套的路徑仍不在本輪範圍內。
