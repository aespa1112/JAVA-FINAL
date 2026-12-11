# 備份安全操作說明（P0-04）

> 適用系統：JAVA-FINAL（schema v9）｜程式：`BackupService`、`BackupController`
> 相關制度文件：`docs/internal-control-04-backup.md`（IC-04 備份及復原程序）
>
> 本文件說明程式實作的備份加密、金鑰保管、異地備份、完整性驗證與復原演練
> 如何操作；排程、實體保管與金鑰交接等管理程序見 IC-04，程式不代為執行。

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
  以 `VACUUM INTO` 產出一致性快照到暫存檔（`*.plain.tmp`，加密完成後立即刪除），
  再加密寫出。金鑰庫不可用時備份直接失敗，**不產出明文備份**（fail-closed）。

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
- 備份檔頭記錄金鑰版本，未來輪替金鑰後舊備份仍可用舊版金鑰解密
  （keystore 保留舊版 `backup_key.<版本>`；本輪未實作輪替 UI，輪替為後續工作）。

## 3. 舊備份相容

- 無 `ENC1` 檔頭的檔案視為**未加密明文舊備份**，仍可還原。
- 還原舊備份時寫入審計 `RESTORE_LEGACY_PLAINTEXT`（並保留既有 `RESTORE` 紀錄），
  提醒管理者該備份未加密；建議還原後立即重新備份，產出加密備份取代舊檔。
- 舊備份無 `.sha256` sidecar 且無 `backup_records` 紀錄時，checksum 視為
  「無參照」放行（見 §5）；有參照者一律比對。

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
  4. 刪除暫存庫。**全程不動現行帳套。**
- 結果寫入 `restore_drill_records`：`drill_at`、`operator`、
  `backup_id`（關聯 `backup_records`，無紀錄者為空）、`result`
  （`PASS`／`FAIL`）、`notes`（加密狀態、checksum 狀態、integrity_check
  結果、schema 版本、client_id 或失敗原因）；另寫審計 `RESTORE_DRILL`。
- 演練只驗證「備份檔可解密、可開啟、結構完整」，**不驗證業務資料內容**
  （傳票金額、餘額正確性須另以報表核對）；演練排程與結果追蹤見 IC-04。

## 8. 權限

備份、還原、復原演練、異地目錄設定皆僅 **CHECKER** 可執行
（`SessionContext.requireOperatorRole` 白名單；ADMIN、MAKER、AUDITOR
一律拒絕）。還原拒絕訊息維持舊版措辭「僅會計師（Bob）有權操作備份還原」。

## 9. 已知限制

- 金鑰庫（keystore＋KEK＋鹽值）遺失或毀損時，所有加密備份皆無法解密，
  無後門可救回；須落實 IC-04 的金鑰異地保管。
- 異地備份為本機第二目錄複製，非雲端上傳、非即時同步；第二目錄的實體
  隔離（不同建築／離線媒體）由企業程序保證，程式只驗證複製完整性。
- 備份過程會短暫產出明文暫存檔（`*.plain.tmp`，位於主備份目錄），
  加密完成後立即刪除；主備份目錄本身的存取管制由企業負責。
- 還原前的安全快照（`safety_pre_restore_<時間戳>.db`）為明文，
  留存於備份檔所在目錄，依 IC-04 程序定期清理。
- 復原演練不驗證業務資料內容；金鑰輪替 UI 尚未提供（檔頭已保留版本欄位）。
- 跨客戶還原防護維持既有規則（`system_meta.client_id` 內容比對優先，
  其次檔名比對）；UI 以檔案路徑選取帳套的路徑仍不在本輪範圍內。
