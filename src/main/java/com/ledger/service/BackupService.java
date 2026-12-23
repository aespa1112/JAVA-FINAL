package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.dao.AuditDao;
import com.ledger.exception.BusinessException;
import com.ledger.config.SessionContext;
import com.ledger.config.TenantSecurityService;
import com.ledger.model.OperatorRole;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.logging.Logger;
import javax.crypto.Cipher;
import javax.crypto.CipherInputStream;
import javax.crypto.CipherOutputStream;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 帳套備份／還原服務（P0-04 備份安全，schema v9）。
 *
 * <p>安全要點（操作說明見 {@code docs/backup-security-note.md}）：</p>
 * <ul>
 *   <li><b>備份加密</b>：新備份一律以 AES-256-GCM 加密後寫出，檔頭 magic {@code ENC1}
 *       ＋金鑰版本＋12 位元組 IV＋密文（含 128 位元 GCM 驗證標籤），副檔名 {@code .db.enc}。
 *       資料加密金鑰（DEK，32 位元組隨機）存於外部 keystore（預設
 *       {@code ~/.ledger_security/backup_keys.properties}，可由
 *       {@code ledger.backup.keystore.path} 指定，禁止與 {@code data/}、
 *       {@code backup/}、{@code attachments/} 共置），DEK 本身再以 KEK 經
 *       AES-256-GCM 加密（KEK 經 Windows DPAPI 或 PBKDF2 降級模式保護）——
 *       與 {@link AttachmentService} 的 HMAC keystore 相同模式、各自獨立的金鑰域。</li>
 *   <li><b>舊備份相容</b>：無 {@code ENC1} 檔頭者視為未加密明文舊備份，仍可還原，
 *       還原時寫入 {@code RESTORE_LEGACY_PLAINTEXT} 審計紀錄。</li>
 *   <li><b>檔案級完整性</b>：備份時計算 SHA-256，寫入備份檔旁的 {@code .sha256}
 *       sidecar 檔並記入 {@code backup_records.sha256_hex}；還原／演練前比對，
 *       不符拒絕並寫入 {@code RESTORE_CHECKSUM_MISMATCH} 審計紀錄。
 *       無 sidecar 且無紀錄可比對的舊備份視為無參照（legacy），放行但留痕。</li>
 *   <li><b>異地備份</b>：第二備份目錄存於 {@code system_meta.backup_offsite_dir}
 *      （CHECKER 可改），備份時同步複製一份加密備份（含 sidecar）並比對 SHA-256，
 *       結果寫入 {@code backup_records.offsite_path／offsite_verified}。
 *       本系統不提供雲端上傳，異地指本機另一路徑。</li>
 *   <li><b>紀錄表</b>：每次備份／還原寫入 {@code backup_records}；復原演練
 *       （還原到暫存庫、執行 integrity_check、不動現行庫）結果寫入
 *       {@code restore_drill_records}。</li>
 *   <li><b>權限</b>：備份／還原／演練／異地目錄設定皆僅 CHECKER 可執行。</li>
 *   <li><b>還原前安全快照保留清理（M3）</b>：明文快照
 *       {@code safety_pre_restore_<時間戳>.db} 於還原成功後自動清理，
 *       保留最近 {@link #SAFETY_PRE_RESTORE_RETENTION_COUNT} 份，逾此
 *       覆寫（fsync）刪除並寫審計；清理失敗不中斷還原、僅記錄警告。
 *       只清理符合命名模式的一般檔案，符號連結不跟隨、不刪除目標。</li>
 *   <li><b>銷毀前備份保存政策（O 批＋P 批 P1／P2，不升 schema）</b>：
 *       銷毀執行前備份於 {@code system_meta} 標記與銷毀批次的關聯
 *       （批次、備份路徑與 SHA-256、備份時間、執行時間、清理依據、
 *       刪除狀態），排程份數修剪跳過標記者且不計入保留份數；O 批前
 *       既有批次／證明所指備份亦視為標記者（legacy 推導）。已執行者
 *       自銷毀執行起算、未實際執行者（備份後閘門重驗失敗中止、批次
 *       取消）自備份時間起算（其後若該批次實際銷毀，起算點延後至
 *       實際銷毀時間），滿 {@link #PRE_DESTRUCTION_BACKUP_RETENTION_DAYS}
 *       天且起算點後已有一份<b>經唯讀解密抽驗通過</b>的成功加密備份
 *       時，於排程備份成功後或銷毀執行後自動覆寫（fsync）刪除（含
 *       sidecar 與異地副本）並寫審計；驗不過不算滿足條件（fail-safe，
 *       記錄警告）。到期前 CHECKER 可填理由提前刪除。備份只含資料庫
 *       （VACUUM INTO 快照），不含附件／簽名圖檔本身；刪除事實記於
 *       標記紀錄與審計，不改不可變銷毀證明。AP 批起備份內容改為
 *       ZIP bundle（database.db＋manifest.json＋attachments/＋
 *       signatures/）置於同一加密容器內，銷毀前備份亦含圖檔；
 *       舊純 DB 加密／明文備份相容還原。見
 *       {@code docs/backup-security-note.md} 與
 *       {@code docs/retention-gate-note.md}。</li>
 * </ul>
 */
public class BackupService {

    private static final Logger LOG = Logger.getLogger(BackupService.class.getName());

    private final AuditDao auditDao;

    // ---------- 加密備份檔格式 ----------

    /** 加密備份檔頭 magic（4 位元組 ASCII）。 */
    public static final String BACKUP_FILE_MAGIC = "ENC1";
    private static final byte[] FILE_MAGIC_BYTES = BACKUP_FILE_MAGIC.getBytes(StandardCharsets.US_ASCII);
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;

    /**
     * 還原前明文安全快照保留份數（M3）：還原成功後，備份檔所在目錄內
     * {@code safety_pre_restore_<時間戳>.db} 只保留最近此份數，逾此
     * 覆寫（fsync）刪除。排序以檔名時間戳（毫秒）為準、新到舊，
     * 同時間戳時以修改時間、檔名為次序。
     */
    public static final int SAFETY_PRE_RESTORE_RETENTION_COUNT = 3;

    /** 安全快照檔名模式（M3 清理範圍）：safety_pre_restore_<毫秒時間戳>.db。 */
    private static final Pattern SAFETY_PRE_RESTORE_PATTERN =
            Pattern.compile("^safety_pre_restore_(\\d+)\\.db$");

    /** 異地備份目錄設定鍵（system_meta）。 */
    public static final String OFFSITE_DIR_META_KEY = "backup_offsite_dir";

    // ---------- 外部 keystore（沿用 AttachmentService 模式，獨立金鑰域） ----------

    private static final String KEYSTORE_SYS_PROP = "ledger.backup.keystore.path";
    private static final String FORCE_FALLBACK_PROP = "ledger.backup.forceFallback";
    private static final String ENC_PREFIX = "ENCv1:";
    private static final Object KEYSTORE_LOCK = new Object();
    private static final Map<Path, byte[]> KEK_CACHE = new ConcurrentHashMap<>();
    private static volatile boolean forcePermissionFailureForTest = false;
    /** KEK 保護模式（DPAPI 或 PBKDF2 降級），供 keystore history 記錄用。 */
    private static volatile String lastProtectionMode;

    public BackupService() {
        this(new AuditDao());
    }

    public BackupService(AuditDao auditDao) {
        this.auditDao = auditDao;
    }

    public boolean checkIntegrity() {
        try (Connection conn = DbManager.get();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA integrity_check;")) {
            if (rs.next()) {
                return "ok".equalsIgnoreCase(rs.getString(1));
            }
        } catch (SQLException e) {
            return false;
        }
        return false;
    }

    /** 檔案完整性檢查三態結果（I4）：通過／損壞／無法檢查。 */
    public enum FileIntegrityStatus {
        /** integrity_check 回傳 ok。 */
        PASSED,
        /** 檔案本身損壞或非 SQLite 資料庫（檢查有結論、結論為壞）。 */
        CORRUPT,
        /**
         * 無法完成檢查（租賃上限已滿、路徑拒絕、檔案不存在等），
         * 對檔案好壞<b>沒有結論</b>；fail-safe：絕不誤報通過，
         * 依賴此檢查放行的路徑在此狀態維持拒絕。
         */
        UNABLE_TO_CHECK
    }

    /** 完整性檢查結果的結構化原因碼（I4）；分類不比對訊息措辭。 */
    public enum FileIntegrityReason {
        /** 通過，無異常。 */
        NONE,
        /** integrity_check 回傳非 ok 的損壞描述列。 */
        INTEGRITY_CHECK_FAILED,
        /** 非 SQLite 資料庫檔（SQLITE_NOTADB，如加密檔、亂數檔）或影像損壞（SQLITE_CORRUPT）。 */
        NOT_A_DATABASE,
        /** 檔案不存在（不建立新檔）。 */
        FILE_NOT_FOUND,
        /** 連線租賃已達上限（系統忙），釋放連線後可再試。 */
        LEASE_CAPACITY_EXCEEDED,
        /** 路徑不符 BACKUP 輔助租賃白名單／邊界而被拒絕。 */
        PATH_REJECTED,
        /** 其他租賃拒絕（呼叫端／請求不合法等）。 */
        LEASE_REJECTED,
        /** 其他檢查錯誤（無法歸類為損壞者一律歸此，不誤報損壞亦不誤報通過）。 */
        CHECK_ERROR
    }

    /**
     * 檔案完整性檢查結果（I4）。{@code detail} 為人類可讀細節
     * （integrity_check 首列描述或底層錯誤訊息），供訊息呈現；
     * 程式判別應看 {@code status}／{@code reason}，不比對 detail。
     */
    public record FileIntegrityResult(FileIntegrityStatus status,
                                      FileIntegrityReason reason, String detail) {
        /** 僅 PASSED 為 true；CORRUPT 與 UNABLE_TO_CHECK 皆 false（fail-safe）。 */
        public boolean passed() {
            return status == FileIntegrityStatus.PASSED;
        }
    }

    // SQLite 主要結果碼（extended code 以 & 0xFF 取主要碼）。
    private static final int SQLITE_CORRUPT = 11;
    private static final int SQLITE_NOTADB = 26;

    /**
     * 檢查備份檔（明文 SQLite）的完整性，回傳三態結果（I4）：
     * 通過／損壞／無法檢查附原因。舊 boolean 簽名把「租賃上限已滿／
     * 路徑拒絕（系統忙）」與「檔案損壞」都回 false，呼叫端分不出；
     * 三態使還原訊息可區分，且無法檢查絕不誤報通過。
     */
    public FileIntegrityResult checkFileIntegrity(Path file) {
        if (file == null || !Files.exists(file)) {
            return new FileIntegrityResult(FileIntegrityStatus.UNABLE_TO_CHECK,
                    FileIntegrityReason.FILE_NOT_FOUND, "檔案不存在: " + file);
        }
        if (!Files.isRegularFile(file)) {
            return new FileIntegrityResult(FileIntegrityStatus.UNABLE_TO_CHECK,
                    FileIntegrityReason.PATH_REJECTED, "不是一般檔案: " + file);
        }
        // 輔助租賃記帳（H2，kind=BACKUP，豁免逾時回收）：不遷移、不改動
        // 備份檔；不存在檔案已於上方守衛回傳，入口亦拒絕建檔。
        try (Connection conn = DbManager.openAuxiliaryLease(
                     file.toAbsolutePath().toString(), DbManager.LeaseKind.BACKUP);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA integrity_check;")) {
            if (!rs.next()) {
                return new FileIntegrityResult(FileIntegrityStatus.UNABLE_TO_CHECK,
                        FileIntegrityReason.CHECK_ERROR, "integrity_check 未回傳結果");
            }
            String first = rs.getString(1);
            if ("ok".equalsIgnoreCase(first)) {
                return new FileIntegrityResult(FileIntegrityStatus.PASSED,
                        FileIntegrityReason.NONE, "ok");
            }
            return new FileIntegrityResult(FileIntegrityStatus.CORRUPT,
                    FileIntegrityReason.INTEGRITY_CHECK_FAILED, first);
        } catch (DbManager.LeaseRejectedException e) {
            // 租賃拒絕（上限已滿／路徑邊界／呼叫端）：檔案好壞無結論，
            // 依結構化原因碼分類，不比對訊息措辭。
            FileIntegrityReason reason = switch (e.reason()) {
                case CAPACITY_EXCEEDED -> FileIntegrityReason.LEASE_CAPACITY_EXCEEDED;
                case PATH_REJECTED -> FileIntegrityReason.PATH_REJECTED;
                case CALLER_REJECTED, INVALID_REQUEST -> FileIntegrityReason.LEASE_REJECTED;
            };
            return new FileIntegrityResult(FileIntegrityStatus.UNABLE_TO_CHECK,
                    reason, e.getMessage());
        } catch (SQLException e) {
            int primaryCode = e.getErrorCode() & 0xFF;
            if (primaryCode == SQLITE_NOTADB || primaryCode == SQLITE_CORRUPT) {
                return new FileIntegrityResult(FileIntegrityStatus.CORRUPT,
                        FileIntegrityReason.NOT_A_DATABASE, e.getMessage());
            }
            // 無法歸類為損壞的 SQL 錯誤（如 I/O、鎖定）：無法檢查，
            // 不誤報損壞、更不誤報通過（fail-safe）。
            return new FileIntegrityResult(FileIntegrityStatus.UNABLE_TO_CHECK,
                    FileIntegrityReason.CHECK_ERROR, e.getMessage());
        }
    }

    /**
     * 還原放行閘門（I4）：完整性通過才放行；損壞與無法檢查皆拒絕
     * （fail-safe），但訊息區分「檔案損壞」與「目前無法檢查（系統忙／
     * 路徑拒絕等），排除原因後再試」，不再一律誤報檔案壞。
     */
    private void requireFileIntegrityOrThrow(Path plainSource) throws IOException {
        FileIntegrityResult result = checkFileIntegrity(plainSource);
        switch (result.status()) {
            case PASSED -> {
                // 放行
            }
            case CORRUPT -> throw new IOException(
                    "待還原備份檔案完整性校驗未通過（檔案損壞：" + result.detail() + "），中止還原！");
            case UNABLE_TO_CHECK -> throw new IOException(
                    "待還原備份檔案目前無法進行完整性檢查（" + unableReasonDescription(result.reason())
                            + "：" + result.detail()
                            + "），為安全起見中止還原，請排除原因後再試！");
        }
    }

    private static String unableReasonDescription(FileIntegrityReason reason) {
        return switch (reason) {
            case LEASE_CAPACITY_EXCEEDED -> "連線租賃已達上限，系統忙碌";
            case PATH_REJECTED -> "檔案路徑不符備份檢查的允許範圍";
            case FILE_NOT_FOUND -> "檔案不存在";
            case LEASE_REJECTED -> "連線租賃被拒絕";
            default -> "檢查過程發生錯誤";
        };
    }

    // ---------- 備份 ----------

    public Path backup(Path dbFile, Path backupDir, String operator) throws IOException {
        if (!Files.exists(dbFile)) {
            throw new IOException("資料庫檔案不存在: " + dbFile);
        }

        String normOp = SessionContext.resolveOperator(operator);
        // 職責分離白名單：備份僅 CHECKER 可執行；ADMIN、MAKER、AUDITOR 一律拒絕
        //（舊版僅擋 AUDITOR，ADMIN/MAKER 可備份，現收緊為白名單）。
        SessionContext.requireOperatorRole(normOp, OperatorRole.CHECKER);

        // 租戶授權閘門（B1）：備份來源若為已註冊租戶庫，操作者（CHECKER）
        // 亦須持有該租戶的 tenant_acl＋user_tenants 兩層授權，不得以備份
        // 方式取得未授權租戶資料。預設教學庫 data/client_A.db 豁免同
        // DbManager 規則；非租戶本地庫不受影響。
        requireTenantAuthorizationForOperator(dbFile, dbFile.toString(), normOp, "備份");

        // 異地目錄為帳套級設定（system_meta），先讀出；讀不到視為未設定，不影響主備份。
        String offsiteDirStr = getOffsiteDir();

        if (!Files.exists(backupDir)) {
            Files.createDirectories(backupDir);
        }

        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        String baseName = dbFile.getFileName().toString().replace(".db", "");
        String backupName = baseName + "_" + timestamp + ".db";
        Path target = backupDir.resolve(backupName + ".enc");
        // F5：明文快照暫存於備份目錄內的擁有者專屬暫存目錄（POSIX 0700／
        // Windows 擁有者 ACL，盡力強化），加密後覆寫刪除；不再以可預測檔名
        // 直接落在備份目錄。VACUUM INTO 須為不存在的檔案路徑，故以目錄
        // 權限保護其內的快照檔（無法串流避免落盤，見文件殘餘面說明）。
        Path plainTempDir = Files.createTempDirectory(backupDir, ".plain-");
        hardenBestEffort(plainTempDir, true);
        Path plainTemp = plainTempDir.resolve("snapshot.db");

        try (Connection conn = DbManager.get();
             Statement st = conn.createStatement()) {
            DbManager.getOrInitClientId(conn, dbFile.toString());
            st.execute("PRAGMA wal_checkpoint(TRUNCATE);");
            try (ResultSet rs = st.executeQuery("PRAGMA integrity_check;")) {
                if (!rs.next() || !"ok".equalsIgnoreCase(rs.getString(1))) {
                    throw new IOException("資料庫完整性校驗失敗，中止備份");
                }
            }
            auditDao.log(conn, "BACKUP", "database", null, normOp, null,
                    "File: " + target.getFileName() + " (AES-256-GCM)");
            st.execute("PRAGMA wal_checkpoint(TRUNCATE);");

            // 跳脫單引號防護；先以 VACUUM INTO 產出一致性快照（明文暫存檔），再加密寫出。
            String vacuumPath = plainTemp.toAbsolutePath().toString().replace("'", "''");
            Files.deleteIfExists(plainTemp);
            st.execute("VACUUM INTO '" + vacuumPath + "';");
            hardenBestEffort(plainTemp, false);
        } catch (SQLException e) {
            secureDeleteQuietly(plainTemp);
            deleteDirQuietly(plainTempDir);
            throw new IOException("資料庫備份失敗: " + e.getMessage(), e);
        }

        // AP 批：快照 DB＋附件檔＋簽名圖檔打包為 ZIP bundle
        // （manifest 逐檔相對路徑／SHA-256），再置入既有加密容器。
        // 排程備份與銷毀前備份同走本路徑，自動涵蓋圖檔。引用圖檔
        // 遺失／雜湊或 HMAC 不符時中止備份（fail-closed）。
        Path bundleTemp = plainTempDir.resolve("bundle.zip");
        try {
            List<BundleEntry> bundleEntries = buildBundle(plainTemp, bundleTemp);
            LOG.info("備份 bundle 打包完成: " + bundleEntries.size() + " 個圖檔");
            // 加密寫出（金鑰庫不可用時 fail-closed：不產出明文備份）。
            Files.deleteIfExists(target);
            encryptFile(bundleTemp, target, getActiveBackupKey());
        } catch (IOException e) {
            Files.deleteIfExists(target);
            throw new IOException("備份打包／加密失敗，中止備份（未產出明文備份）: "
                    + e.getMessage(), e);
        } finally {
            // F5：明文暫存（快照＋bundle）覆寫後刪除（非僅 unlink）。
            secureDeleteQuietly(bundleTemp);
            secureDeleteQuietly(plainTemp);
            deleteDirQuietly(plainTempDir);
        }

        // 檔案級完整性：SHA-256（對寫出的加密檔計算）＋ sidecar。
        String sha256Hex = computeSha256Hex(target);
        writeChecksumSidecar(target, sha256Hex);

        // 異地複製＋驗證（失敗不拖垮主備份，但留紀錄與審計）。
        String offsitePath = null;
        boolean offsiteVerified = false;
        if (offsiteDirStr != null && !offsiteDirStr.isBlank()) {
            OffsiteResult off = copyOffsite(target, checksumSidecarPath(target), offsiteDirStr, backupDir, normOp);
            offsitePath = off.path();
            offsiteVerified = off.verified();
        }

        // 備份紀錄表（寫入現行庫；失敗僅警告，不推翻已完成的備份檔）。
        try (Connection conn = DbManager.get()) {
            insertBackupRecord(conn, normOp, target, sha256Hex, true, offsitePath, offsiteVerified);
        } catch (SQLException e) {
            LOG.warning("寫入 backup_records 失敗（備份檔本身已完成）: " + e.getMessage());
        }

        return target;
    }

    // ---------- 還原 ----------

    /**
     * 還原（F4）：舊明文備份須 CHECKER 明確確認才可還原，本 overload
     * 視為未確認——明文備份將被拒絕；加密備份不受影響。
     */
    public void restore(Path backupFile, Path targetDbFile, String operator) throws IOException {
        restore(backupFile, targetDbFile, operator, false);
    }

    /**
     * 還原。{@code confirmPlaintext} 為 true 表示 CHECKER 已明確確認
     * 還原未加密的舊明文備份（UI 確認對話框）；未確認時明文備份拒絕
     * 還原並寫入稽核警告。確認後還原仍寫入 RESTORE_LEGACY_PLAINTEXT
     * 稽核警告紀錄。
     */
    public void restore(Path backupFile, Path targetDbFile, String operator,
                        boolean confirmPlaintext) throws IOException {
        String normOp = SessionContext.resolveOperator(operator);
        // 職責分離白名單：還原僅 CHECKER 可執行（原已是白名單寫法，改用中央 helper 以求一致）。
        // 拒絕訊息維持舊版措辭「僅會計師（Bob）有權操作」，既有測試與 UI 依賴此措辭。
        SessionContext.requireOperatorRole(normOp, "僅會計師（Bob）有權操作備份還原", OperatorRole.CHECKER);

        if (!Files.exists(backupFile)) {
            throw new IOException("備份檔案不存在: " + backupFile);
        }

        boolean encrypted = isEncryptedBackup(backupFile);
        // F4：舊明文備份維持可還原，但須 CHECKER 明確確認；未確認拒絕＋稽核警告。
        if (!encrypted && !confirmPlaintext) {
            auditBestEffort("RESTORE_PLAINTEXT_DENIED", "database", null, normOp,
                    "Source: " + backupFile.getFileName(),
                    "UNENCRYPTED_LEGACY_DENIED: 未加密明文舊備份未經 CHECKER 明確確認，拒絕還原");
            throw new IOException("此備份為未加密的舊明文備份，須經會計師（CHECKER）明確確認後才可還原");
        }
        // 還原前先查出現有紀錄中的異地資訊（還原後要寫入新庫的 backup_records 列時沿用）。
        OffsiteInfo priorOffsite = lookupBackupRecordMeta(backupFile);

        // 還原來源一律為明文：未加密即原檔；加密則先解密到暫存檔。
        Path plainSource = backupFile;
        Path decryptedTemp = null;
        // AP 批：解密後展開 bundle（舊純 DB 格式 bundled=false 相容）。
        UnpackedBackup unpacked = null;
        List<StashedFile> stashedFiles = List.of();
        Path bundleStashDir = null;
        try {
            if (encrypted) {
                // 1a. 先比對已存檔案的 checksum（sidecar 或 backup_records），不符拒絕。
                verifyStoredChecksumOrThrow(backupFile, normOp);
                // 1b. 解密到暫存檔（GCM 驗證標籤不符即拒絕）。
                decryptedTemp = decryptBackupToTemp(backupFile);
                // 1b-2. AP 批：ZIP bundle 展開並驗證 manifest 雜湊與
                // 附件／簽名 HMAC（與展開 DB 紀錄逐筆對照）；不一致
                // 拒絕還原（目標庫與圖檔皆未動）並寫審計。舊純 DB
                // 加密格式直接相容。
                try {
                    unpacked = unpackBackup(decryptedTemp);
                } catch (IOException e) {
                    auditBestEffort("RESTORE_BUNDLE_MISMATCH", "database", null, normOp,
                            "Source: " + backupFile.getFileName(),
                            "bundle 驗證不符拒絕還原: " + e.getMessage());
                    throw e;
                }
                plainSource = unpacked.dbFile();
                // 1c. 客戶身分比對（以解密後明文內容為準；檔名比對沿用原始備份檔名）。
                assertClientIdCompatible(plainSource, backupFile, targetDbFile);
                // 1d. 完整性驗證（解密後明文；三態結果，無法檢查亦拒絕）。
                requireFileIntegrityOrThrow(plainSource);
            } else {
                // 既有順序：先客戶身分比對（保留既有測試對 dummy／偽造檔名的
                // BusinessException 行為），再 checksum、再完整性。
                assertClientIdCompatible(backupFile, backupFile, targetDbFile);
                verifyStoredChecksumOrThrow(backupFile, normOp);
                requireFileIntegrityOrThrow(backupFile);
            }

            // 1e. 租戶授權閘門（B1）：還原來源內容／備份檔名／既有目標庫
            // 任一對應已註冊租戶時，操作者（CHECKER）須持有該租戶的
            // tenant_acl＋user_tenants 兩層授權，否則在覆蓋目標庫之前拒絕，
            // 還原不得成為繞過租戶授權的途徑（例如把租戶備份還原到未註冊
            // 路徑再開啟，或覆蓋未授權租戶的現行庫）。預設教學庫
            // data/client_A.db 的 client_a 豁免同 DbManager 規則；非租戶
            // 本地庫還原維持原行為。還原後 switchDatabase 另以目前登入
            // 使用者驗證（正式環境登入者即操作者，兩者一致）。
            requireRestoreTenantAuthorization(plainSource, backupFile, targetDbFile, normOp);

            // 2. 還原前先合併目標庫 WAL，並建立安全快照
            // M3：安全快照位於備份檔所在目錄（無父目錄時為 backup/）；
            // 還原成功後於同一目錄執行保留清理。
            Path safetyDir = backupFile.getParent() != null
                    ? backupFile.getParent() : Paths.get("backup");
            Path safetyBackup = null;
            if (Files.exists(targetDbFile)) {
                try (Connection conn = DbManager.get();
                     Statement st = conn.createStatement()) {
                    st.execute("PRAGMA wal_checkpoint(TRUNCATE);");
                } catch (SQLException ignored) {
                }

                if (!Files.exists(safetyDir)) {
                    Files.createDirectories(safetyDir);
                }
                safetyBackup = safetyDir.resolve("safety_pre_restore_" + System.currentTimeMillis() + ".db");
                try {
                    Files.copy(targetDbFile, safetyBackup, StandardCopyOption.REPLACE_EXISTING);
                    // F5：安全快照為還原失敗救回用，保留明文但限制為擁有者讀寫。
                    hardenBestEffort(safetyBackup, false);
                } catch (IOException e) {
                    throw new IOException("建立還原前安全快照失敗，中止還原操作以保護原資料！", e);
                }
            }

            // 3. 關閉目前連線
            DbManager.closeCurrent();

            // 4. 清理目標庫關聯的舊 -wal 與 -shm
            Path walFile = Paths.get(targetDbFile.toString() + "-wal");
            Path shmFile = Paths.get(targetDbFile.toString() + "-shm");
            Files.deleteIfExists(walFile);
            Files.deleteIfExists(shmFile);

            try {
                // 5. 覆蓋還原（以明文來源覆蓋；加密備份還原的是解密後暫存檔）
                Files.copy(plainSource, targetDbFile, StandardCopyOption.REPLACE_EXISTING);

                // 6. 重新開啟連線並驗證
                DbManager.switchDatabase(targetDbFile.toString());
                if (!checkIntegrity()) {
                    throw new IOException("還原後資料庫完整性驗證失敗！");
                }

                // 6b. AP 批：安裝 bundle 附件／簽名圖檔至 storedPath
                // 落點（既有同名檔先暫存，失敗時連同 DB 一併回復；
                // bundle 外既有檔案不刪除）。
                if (unpacked != null && unpacked.bundled()) {
                    bundleStashDir = Files.createTempDirectory("ledger_restore_stash_");
                    stashedFiles = installBundleFiles(unpacked, bundleStashDir);
                }

                try (Connection conn = DbManager.get()) {
                    auditDao.log(conn, "RESTORE", "database", null, normOp,
                            "Source: " + backupFile.getFileName(),
                            "Success" + (unpacked != null && unpacked.bundled()
                                    ? "; bundle=" + BUNDLE_FORMAT + "; files="
                                            + unpacked.entries().size()
                                            + "; integrityIssues=" + unpacked.entries()
                                                    .stream().filter(e -> !e.integrityOk()).count()
                                    : "; bundle=legacy-db-only"));
                    if (!encrypted) {
                        auditDao.log(conn, "RESTORE_LEGACY_PLAINTEXT", "database", null, normOp,
                                "Source: " + backupFile.getFileName(),
                                "UNENCRYPTED_LEGACY_CONFIRMED: 未加密明文舊備份經 CHECKER 明確確認後還原，建議重新備份為加密格式");
                    }
                }
                // 還原紀錄寫入 backup_records（寫入已還原的新庫；失敗僅警告，不推翻還原）。
                try (Connection conn = DbManager.get()) {
                    String sha = null;
                    try {
                        sha = computeSha256Hex(backupFile);
                    } catch (IOException ignored) {
                    }
                    insertBackupRecord(conn, normOp, backupFile, sha, encrypted,
                            priorOffsite == null ? null : priorOffsite.path(),
                            priorOffsite != null && priorOffsite.verified());
                } catch (Exception e) {
                    LOG.warning("還原後寫入 backup_records 失敗（還原本身已完成）: " + e.getMessage());
                }
                // M3：還原成功後清理逾保留份數的明文安全快照（保留最近
                // SAFETY_PRE_RESTORE_RETENTION_COUNT 份）。清理在還原成功
                // 之後觸發且自帶例外隔離：失敗不中斷還原、不觸發下方
                // 安全快照救回，僅記錄警告（LOG＋審計）。
                pruneSafetySnapshotsAfterRestore(safetyDir, normOp);
            } catch (Exception e) {
                // AP 批：圖檔先回復（被覆寫者還原暫存副本、原不存在
                // 者刪除還原寫入檔），再由安全快照救回 DB。
                rollbackBundleFiles(stashedFiles);
                // 失敗時由安全快照救回
                if (safetyBackup != null && Files.exists(safetyBackup)) {
                    try {
                        DbManager.closeCurrent();
                        Files.copy(safetyBackup, targetDbFile, StandardCopyOption.REPLACE_EXISTING);
                        DbManager.switchDatabase(targetDbFile.toString());
                    } catch (Exception ignored) {
                    }
                }
                throw new IOException("還原過程發生錯誤: " + e.getMessage(), e);
            }
        } finally {
            if (unpacked != null) {
                unpacked.cleanup();
            }
            if (bundleStashDir != null) {
                deleteTreeQuietly(bundleStashDir);
            }
            if (decryptedTemp != null) {
                secureDeleteQuietly(decryptedTemp);
            }
        }
    }

    // ---------- 還原前安全快照保留清理（M3） ----------

    /**
     * 還原成功後的快照保留清理（M3）：保留最近
     * {@link #SAFETY_PRE_RESTORE_RETENTION_COUNT} 份，逾此覆寫
     * （fsync）刪除並寫審計（{@code SAFETY_SNAPSHOT_PRUNED}）。
     * 本方法絕不拋例外：清理失敗僅記錄警告（LOG＋審計
     * {@code SAFETY_SNAPSHOT_PRUNE_FAILED}），不中斷已成功的還原。
     * 審計寫入還原後的新庫（與 RESTORE 審計同一庫）。
     */
    private void pruneSafetySnapshotsAfterRestore(Path safetyDir, String operator) {
        try {
            List<Path> pruned = pruneSafetyPreRestoreSnapshots(
                    safetyDir, SAFETY_PRE_RESTORE_RETENTION_COUNT);
            if (!pruned.isEmpty()) {
                auditBestEffort("SAFETY_SNAPSHOT_PRUNED", "database", null, operator,
                        "Dir: " + safetyDir,
                        "保留最近 " + SAFETY_PRE_RESTORE_RETENTION_COUNT
                                + " 份明文安全快照，覆寫刪除 " + pruned.size() + " 份: "
                                + pruned.stream().map(p -> p.getFileName().toString()).toList());
            }
        } catch (Exception e) {
            LOG.warning("還原前安全快照保留清理失敗（還原本身已成功，不中斷）: "
                    + safetyDir + " - " + e.getMessage());
            auditBestEffort("SAFETY_SNAPSHOT_PRUNE_FAILED", "database", null, operator,
                    "Dir: " + safetyDir,
                    "明文安全快照保留清理失敗，請依 IC-04 人工複核清理: " + e.getMessage());
        }
    }

    /**
     * 清理目錄內逾保留份數的還原前安全快照（M3），回傳已刪除檔案清單。
     *
     * <p>範圍嚴格限定：只處理檔名符合
     * {@code safety_pre_restore_<毫秒時間戳>.db} 的<b>一般檔案</b>；
     * 其他檔案、目錄一律不刪。符號連結（即使檔名符合模式）不跟隨、
     * 不刪除連結本身、更不刪除連結目標，且不計入保留份數。排序以
     * 檔名時間戳數值新到舊為準（同時間戳以修改時間新到舊、檔名為
     * 次序），保留最新 {@code keepCount} 份，其餘以覆寫（fsync）
     * 刪除（{@link #secureDelete}，非僅 unlink；覆寫失敗時該檔保留
     * 並拋出，由呼叫端記錄警告，不改以明文直接刪除）。</p>
     */
    static List<Path> pruneSafetyPreRestoreSnapshots(Path dir, int keepCount) throws IOException {
        if (dir == null || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        int keep = Math.max(0, keepCount);
        record Snapshot(Path path, long timestamp, long modifiedMillis) {
        }
        List<Snapshot> snapshots = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            for (Path entry : stream.toList()) {
                Matcher m = SAFETY_PRE_RESTORE_PATTERN.matcher(entry.getFileName().toString());
                if (!m.matches()) {
                    continue;
                }
                // 符號連結不跟隨：不計入保留份數、不刪除連結或其目標。
                if (Files.isSymbolicLink(entry)
                        || !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                long timestamp;
                try {
                    timestamp = Long.parseLong(m.group(1));
                } catch (NumberFormatException e) {
                    continue;
                }
                long modified = Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS).toMillis();
                snapshots.add(new Snapshot(entry, timestamp, modified));
            }
        }
        snapshots.sort(Comparator.comparingLong(Snapshot::timestamp).reversed()
                .thenComparing(Comparator.comparingLong(Snapshot::modifiedMillis).reversed())
                .thenComparing(snap -> snap.path().getFileName().toString(),
                        Comparator.reverseOrder()));
        List<Path> pruned = new ArrayList<>();
        for (int i = keep; i < snapshots.size(); i++) {
            Path target = snapshots.get(i).path();
            // 刪除前再確認非符號連結（防列舉後被換置）；是連結則跳過不刪。
            if (Files.isSymbolicLink(target)) {
                continue;
            }
            secureDelete(target);
            pruned.add(target);
        }
        return List.copyOf(pruned);
    }

    // ---------- 復原演練 ----------

    /** 復原演練結果。 */
    public record RestoreDrillResult(boolean passed, Long backupId, String notes) {}

    /**
     * 復原演練：將備份還原到暫存資料庫、執行 {@code PRAGMA integrity_check}、
     * 記錄結果到 {@code restore_drill_records}，刪除暫存庫。絕不動現行庫。
     * 僅 CHECKER 可執行。驗證失敗（checksum 不符、解密失敗、完整性未通過、
     * N3 業務內容檢查不符）時回傳 {@code passed=false} 的結果並寫入
     * FAIL 紀錄，不拋例外；僅前置條件不成立（檔案不存在、權限不足）
     * 時拋例外。
     *
     * <p>業務內容檢查（N3，暫存庫連線上唯讀執行，不動現行帳套）：
     * 已過帳傳票逐張借貸平衡（借方合計＝貸方合計且分錄筆數大於 0）、
     * 審計雜湊鏈驗證（{@link AuditDao#verifyAuditChain(Connection)}
     * 連線版；舊庫缺雜湊欄位時該方法僅對暫存副本補欄）、傳票／已過帳
     * 傳票／分錄筆數記入演練 notes。任一不符演練記 FAIL 並在 notes
     * 指出原因（不平衡傳票編號、雜湊鏈損壞列），不拋例外給呼叫端。</p>
     */
    public RestoreDrillResult runRestoreDrill(Path backupFile, String operator) throws IOException {
        String normOp = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOp, OperatorRole.CHECKER);

        if (!Files.exists(backupFile)) {
            throw new IOException("備份檔案不存在: " + backupFile);
        }

        boolean encrypted = isEncryptedBackup(backupFile);
        Long backupId = lookupBackupId(backupFile);
        boolean passed = false;
        String notes;
        Path tempPlain = null;
        Path drillDb = null;
        UnpackedBackup unpacked = null;
        try {
            ChecksumStatus cs = verifyStoredChecksumOrThrow(backupFile, normOp);
            if (encrypted) {
                tempPlain = decryptBackupToTemp(backupFile);
                // AP 批：演練涵蓋圖檔——展開 bundle 並驗證 manifest
                // 雜湊與附件／簽名 HMAC（不安裝圖檔、不動現行檔案）。
                unpacked = unpackBackup(tempPlain);
                drillDb = unpacked.dbFile();
            } else {
                drillDb = Files.createTempFile("ledger_restore_drill_", ".db");
                hardenBestEffort(drillDb, false);
                Files.copy(backupFile, drillDb, StandardCopyOption.REPLACE_EXISTING);
            }
            String detail;
            // 輔助租賃記帳（H2，kind=BACKUP，豁免逾時回收）；連線於
            // try-with-resources 關閉後，finally 才 secureDelete 暫存庫，
            // 順序不變。巢狀 readClientIdFromDbFile 另開一條 BACKUP 租賃。
            try (Connection conn = DbManager.openAuxiliaryLease(
                         drillDb.toAbsolutePath().toString(), DbManager.LeaseKind.BACKUP);
                 Statement st = conn.createStatement()) {
                st.execute("PRAGMA busy_timeout = 5000;");
                boolean ok;
                try (ResultSet rs = st.executeQuery("PRAGMA integrity_check;")) {
                    ok = rs.next() && "ok".equalsIgnoreCase(rs.getString(1));
                }
                if (!ok) {
                    throw new IOException("integrity_check 未通過");
                }
                String schemaVer = readMetaValue(conn, "schema_version");
                String clientId = readClientIdFromDbFile(drillDb);
                // N3：業務內容唯讀檢查（暫存庫連線，不動現行帳套）：
                // 已過帳傳票借貸平衡、審計雜湊鏈、傳票／分錄筆數。
                // 任一不符拋 IOException 帶完整 detail，外層記 FAIL
                // 並於 notes 指出原因（維持現行回傳慣例，不另拋例外）。
                String businessDetail = drillBusinessCheck(conn);
                detail = "integrity_check=ok; schema_version=" + (schemaVer == null ? "?" : schemaVer)
                        + "; client_id=" + (clientId == null ? "?" : clientId)
                        + "; bundle=" + (unpacked != null && unpacked.bundled()
                                ? BUNDLE_FORMAT + "; bundle_files=" + unpacked.entries().size()
                                        + "; bundle_manifest_hmac=ok"
                                        + "; bundle_integrity_issues=" + unpacked.entries()
                                                .stream().filter(e -> !e.integrityOk()).count()
                                : "legacy-db-only")
                        + "; " + businessDetail;
            }
            passed = true;
            notes = (encrypted ? "encrypted=AES-256-GCM" : "encrypted=false(legacy plaintext)")
                    + "; checksum=" + (cs == ChecksumStatus.NO_REFERENCE ? "no-reference" : "verified")
                    + "; " + detail;
        } catch (Exception e) {
            passed = false;
            notes = "FAIL: " + e.getMessage();
        } finally {
            if (unpacked != null) {
                unpacked.cleanup();
            }
            if (tempPlain != null) {
                secureDeleteQuietly(tempPlain);
            } else if (drillDb != null) {
                secureDeleteQuietly(drillDb);
            }
        }

        recordDrill(normOp, backupId, passed, notes);
        auditBestEffort("RESTORE_DRILL", "database", backupId, normOp,
                "File: " + backupFile.getFileName(),
                (passed ? "PASS" : "FAIL") + "; " + notes);
        return new RestoreDrillResult(passed, backupId, notes);
    }

    /**
     * 演練業務內容檢查（N3）：於暫存庫連線上唯讀查詢（不寫入暫存庫、
     * 不動現行帳套；{@link AuditDao#verifyAuditChain(Connection)} 對
     * 缺雜湊欄位的舊庫僅在暫存副本補欄）。回傳記入 notes 的 detail；
     * 任一不符拋 {@link IOException}，訊息含完整 detail 與原因，
     * 由 {@link #runRestoreDrill} 外層記 FAIL（維持現行回傳慣例）。
     */
    private String drillBusinessCheck(Connection conn) throws SQLException, IOException {
        long voucherCount = queryCount(conn, "SELECT COUNT(*) FROM vouchers");
        long postedCount = queryCount(conn,
                "SELECT COUNT(*) FROM vouchers WHERE status = 'POSTED'");
        long entryCount = queryCount(conn, "SELECT COUNT(*) FROM voucher_entries");

        // 已過帳傳票逐張借貸平衡（分錄筆數須大於 0，借貸合計須相等）
        List<String> unbalanced = new ArrayList<>();
        String balanceSql = "SELECT v.voucher_no, COUNT(e.id) AS entry_cnt, "
                + "COALESCE(SUM(e.debit_minor), 0) AS debit_sum, "
                + "COALESCE(SUM(e.credit_minor), 0) AS credit_sum "
                + "FROM vouchers v LEFT JOIN voucher_entries e ON e.voucher_id = v.id "
                + "WHERE v.status = 'POSTED' GROUP BY v.id, v.voucher_no ORDER BY v.id";
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(balanceSql)) {
            while (rs.next()) {
                long cnt = rs.getLong("entry_cnt");
                long debit = rs.getLong("debit_sum");
                long credit = rs.getLong("credit_sum");
                if (cnt == 0 || debit != credit) {
                    unbalanced.add(rs.getString("voucher_no")
                            + "(entries=" + cnt + ",debit=" + debit + ",credit=" + credit + ")");
                }
            }
        }

        AuditDao.ChainVerification chain = auditDao.verifyAuditChain(conn);

        List<String> problems = new ArrayList<>();
        if (!unbalanced.isEmpty()) {
            problems.add("posted_balance=FAIL unbalanced_posted_vouchers="
                    + unbalanced.size() + " " + truncateList(unbalanced, 10));
        }
        if (!chain.valid()) {
            problems.add("audit_chain=FAIL broken_ids=" + truncateList(
                    chain.brokenIds().stream().map(String::valueOf).toList(), 10)
                    + " " + truncateList(chain.problems(), 5));
        }
        String detail = "vouchers=" + voucherCount
                + "; posted_vouchers=" + postedCount
                + "; entries=" + entryCount
                + "; posted_balance=" + (unbalanced.isEmpty() ? "ok" : "FAIL")
                + "; audit_chain=" + (chain.valid() ? "ok" : "FAIL");
        if (!problems.isEmpty()) {
            throw new IOException(detail + "; business_check=FAIL: "
                    + String.join("; ", problems));
        }
        return detail + "; business_check=ok";
    }

    private static long queryCount(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    /** notes 清單截斷（避免損壞列過多時 notes 無界膨脹；總數另行記載）。 */
    private static String truncateList(List<String> items, int max) {
        if (items.size() <= max) {
            return items.toString();
        }
        return items.subList(0, max) + "…(共 " + items.size() + " 項)";
    }

    private void recordDrill(String operator, Long backupId, boolean passed, String notes) {
        try (Connection conn = DbManager.get()) {
            ensureBackupTables(conn);
            String sql = "INSERT INTO restore_drill_records (drill_at, operator, backup_id, result, notes) "
                    + "VALUES (?, ?, ?, ?, ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
                ps.setString(2, operator);
                if (backupId != null) {
                    ps.setLong(3, backupId);
                } else {
                    ps.setNull(3, Types.BIGINT);
                }
                ps.setString(4, passed ? "PASS" : "FAIL");
                ps.setString(5, notes);
                ps.executeUpdate();
            }
        } catch (SQLException e) {
            LOG.warning("寫入 restore_drill_records 失敗: " + e.getMessage());
        }
    }

    private static String readMetaValue(Connection conn, String key) {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT meta_value FROM system_meta WHERE meta_key = ?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException ignored) {
            return null;
        }
    }

    // ---------- 自動備份排程（F1／F2，程式內排程） ----------

    /**
     * 排程設定（存 system_meta，併入既有設定機制，不需 schema 變更）。
     * mode 為 INTERVAL（每 intervalHours 小時）或 DAILY（每日 dailyTime）；
     * retentionCount 為保留份數（預設 14）。程式須開啟且 CHECKER 已登入
     * 才會執行（見 {@link #runScheduledBackupIfDue}），不做外部 CLI 排程。
     */
    public record BackupScheduleSettings(boolean enabled, String mode, int intervalHours,
                                         String dailyTime, int retentionCount,
                                         String lastRunAt, String lastResult, String lastFailure) {}

    public enum ScheduledBackupStatus { DISABLED, NOT_DUE, SKIPPED_NOT_CHECKER, SUCCESS, FAILED }

    public record ScheduledBackupResult(ScheduledBackupStatus status, Path backupFile, String message) {}

    public static final int DEFAULT_BACKUP_RETENTION_COUNT = 14;
    private static final DateTimeFormatter SCHEDULE_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 讀取排程設定。AG 批起全新帳套初始化即寫入啟用、每 24 小時、
     * 保留 14 份；既有帳套未設定時維持舊預設回傳（停用、每 24 小時、
     * 保留 14 份），須由 CHECKER 以 {@link #updateScheduleSettings}
     * 自行啟用，不自動改變既有帳套。排程仍僅程式開啟且 CHECKER
     * 登入時執行，不開 session 後門。
     */
    public BackupScheduleSettings getScheduleSettings() {
        try (Connection conn = DbManager.get()) {
            boolean enabled = "true".equalsIgnoreCase(readMetaValue(conn, "backup_schedule_enabled"));
            String mode = readMetaValue(conn, "backup_schedule_mode");
            if (!"DAILY".equals(mode)) {
                mode = "INTERVAL";
            }
            int interval = parseIntOr(readMetaValue(conn, "backup_schedule_interval_hours"), 24);
            String dailyTime = readMetaValue(conn, "backup_schedule_daily_time");
            if (dailyTime == null || dailyTime.isBlank()) {
                dailyTime = "02:00";
            }
            int retention = parseIntOr(readMetaValue(conn, "backup_retention_count"),
                    DEFAULT_BACKUP_RETENTION_COUNT);
            return new BackupScheduleSettings(enabled, mode, interval, dailyTime, retention,
                    readMetaValue(conn, "backup_schedule_last_run"),
                    readMetaValue(conn, "backup_schedule_last_result"),
                    readMetaValue(conn, "backup_schedule_last_failure"));
        } catch (SQLException e) {
            return new BackupScheduleSettings(false, "INTERVAL", 24, "02:00",
                    DEFAULT_BACKUP_RETENTION_COUNT, null, null, null);
        }
    }

    /** 更新排程設定（CHECKER-only＋稽核；備份目錄沿用既有備份設定）。 */
    public void updateScheduleSettings(boolean enabled, String mode, int intervalHours,
                                       String dailyTime, int retentionCount, String operator)
            throws IOException {
        String normOp = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOp, OperatorRole.CHECKER);
        String normMode = mode == null ? "" : mode.trim().toUpperCase(Locale.ROOT);
        if (!normMode.equals("INTERVAL") && !normMode.equals("DAILY")) {
            throw new BusinessException("排程模式須為 INTERVAL 或 DAILY: " + mode);
        }
        if (intervalHours < 1 || intervalHours > 720) {
            throw new BusinessException("排程間隔須為 1–720 小時: " + intervalHours);
        }
        try {
            java.time.LocalTime.parse(dailyTime == null ? "" : dailyTime.trim());
        } catch (RuntimeException e) {
            throw new BusinessException("每日排程時間格式錯誤（須為 HH:mm）: " + dailyTime);
        }
        if (retentionCount < 1 || retentionCount > 365) {
            throw new BusinessException("備份保留份數須為 1–365: " + retentionCount);
        }
        try (Connection conn = DbManager.get()) {
            writeMeta(conn, "backup_schedule_enabled", Boolean.toString(enabled));
            writeMeta(conn, "backup_schedule_mode", normMode);
            writeMeta(conn, "backup_schedule_interval_hours", Integer.toString(intervalHours));
            writeMeta(conn, "backup_schedule_daily_time", dailyTime.trim());
            writeMeta(conn, "backup_retention_count", Integer.toString(retentionCount));
            auditDao.log(conn, "BACKUP_SCHEDULE_SET", "system_meta", null, normOp, null,
                    "enabled=" + enabled + "; mode=" + normMode + "; intervalHours=" + intervalHours
                            + "; dailyTime=" + dailyTime.trim() + "; retentionCount=" + retentionCount);
        } catch (SQLException e) {
            throw new IOException("寫入備份排程設定失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 排程檢查（啟動時與運行中定時呼叫）：到期且操作者為 CHECKER 時
     * 走既有加密備份路徑（含異地副本與紀錄），成功後修剪舊備份。
     *
     * <p>Session／稽核設計：排程不開後門——僅在已登入且身分為 CHECKER
     * 時執行（production 由 SessionContext.resolveOperator 強制登入
     * 身分一致）；未登入或非 CHECKER 直接跳過、不備份。備份稽核沿用
     * BACKUP（操作者為該 CHECKER），另寫 BACKUP_SCHEDULED 標示排程
     * 觸發；失敗寫 BACKUP_SCHEDULED_FAILED 並保存失敗訊息供下次登入
     * UI 提示（不做 email 等外部通知）。</p>
     */
    public ScheduledBackupResult runScheduledBackupIfDue(Path dbFile, Path backupDir,
                                                         String operator, LocalDateTime now) {
        String normOp;
        try {
            normOp = SessionContext.resolveOperator(operator);
        } catch (RuntimeException e) {
            return new ScheduledBackupResult(ScheduledBackupStatus.SKIPPED_NOT_CHECKER, null,
                    "無有效登入 session，排程備份跳過");
        }
        if (OperatorRole.resolve(normOp) != OperatorRole.CHECKER) {
            return new ScheduledBackupResult(ScheduledBackupStatus.SKIPPED_NOT_CHECKER, null,
                    "排程備份僅在 CHECKER 登入時執行，目前身分跳過");
        }
        BackupScheduleSettings settings = getScheduleSettings();
        if (!settings.enabled()) {
            return new ScheduledBackupResult(ScheduledBackupStatus.DISABLED, null, "排程未啟用");
        }
        if (!isScheduleDue(settings, now)) {
            return new ScheduledBackupResult(ScheduledBackupStatus.NOT_DUE, null, "尚未到期");
        }
        try {
            Path target = backup(dbFile, backupDir, normOp);
            int pruned = pruneOldBackups(backupDir, settings.retentionCount(), normOp);
            // O 批到期清理觸發時機之一：排程備份成功後（本次備份即可能
            // 滿足「銷毀後已有一份成功備份」條件）。不新增背景執行緒、
            // 沿用 CHECKER 登入 session；清理失敗不中斷排程備份結果。
            int expiredCleaned = 0;
            try {
                expiredCleaned = cleanupExpiredPreDestructionBackups(normOp, now);
            } catch (Exception e) {
                LOG.warning("銷毀前備份到期清理失敗（排程備份本身已成功，不中斷）: "
                        + e.getMessage());
                auditBestEffort("PRE_DESTRUCTION_BACKUP_CLEANUP_FAILED",
                        "destruction_batches", null, normOp, null,
                        "排程備份後到期清理失敗: " + e.getMessage());
            }
            recordScheduleOutcome(now, true, null);
            auditBestEffort("BACKUP_SCHEDULED", "database", null, normOp, null,
                    "File: " + target.getFileName() + "; pruned=" + pruned
                            + "; preDestructionExpiredCleaned=" + expiredCleaned);
            return new ScheduledBackupResult(ScheduledBackupStatus.SUCCESS, target,
                    "排程備份完成，修剪舊備份 " + pruned + " 份"
                            + (expiredCleaned > 0
                                    ? "，到期銷毀前備份清理 " + expiredCleaned + " 份" : ""));
        } catch (Exception e) {
            recordScheduleOutcome(now, false, e.getMessage());
            auditBestEffort("BACKUP_SCHEDULED_FAILED", "database", null, normOp, null,
                    "排程備份失敗: " + e.getMessage());
            return new ScheduledBackupResult(ScheduledBackupStatus.FAILED, null,
                    "排程備份失敗: " + e.getMessage());
        }
    }

    static boolean isScheduleDue(BackupScheduleSettings settings, LocalDateTime now) {
        LocalDateTime lastRun = parseScheduleTs(settings.lastRunAt());
        if ("DAILY".equals(settings.mode())) {
            java.time.LocalTime daily = java.time.LocalTime.parse(settings.dailyTime());
            LocalDateTime scheduledToday = now.toLocalDate().atTime(daily);
            return !now.isBefore(scheduledToday)
                    && (lastRun == null || lastRun.isBefore(scheduledToday));
        }
        return lastRun == null || !now.isBefore(lastRun.plusHours(settings.intervalHours()));
    }

    /** 待提示的排程失敗訊息（下次登入 UI 提示用）；無失敗回傳 null。 */
    public String pendingScheduleFailure() {
        String failure = getScheduleSettings().lastFailure();
        return failure == null || failure.isBlank() ? null : failure;
    }

    /** CHECKER 確認已知悉排程失敗後清除提示（稽核記錄）。 */
    public void acknowledgeScheduleFailure(String operator) throws IOException {
        String normOp = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOp, OperatorRole.CHECKER);
        try (Connection conn = DbManager.get()) {
            writeMeta(conn, "backup_schedule_last_failure", "");
            auditDao.log(conn, "BACKUP_SCHEDULE_FAILURE_ACK", "system_meta", null, normOp, null,
                    "已確認排程備份失敗提示");
        } catch (SQLException e) {
            throw new IOException("清除排程失敗提示失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 修剪舊備份（F2）：僅刪除系統自己建立且有 backup_records 紀錄的
     * 加密備份檔（含 sidecar 與紀錄中的異地副本），保留最新
     * retentionCount 份，永遠保留最後一份成功備份（retentionCount ≥ 1
     * 且最新紀錄永不刪）；未知檔案不刪。備份為副本、修剪不牴觸
     * 5／10 年保存（正本在帳套），見 docs/backup-security-note.md。
     *
     * <p>O 批：銷毀前備份（system_meta 標記者，及 O 批前批次／證明
     * 所指者）豁免修剪——份數超限也不刪，且不計入保留份數（保留
     * 份數只計一般備份）；其保存改依 90 天到期清理／CHECKER 提前
     * 刪除政策。標記清單讀取失敗時 fail-safe 不修剪任何備份，避免
     * 豁免失效下悄悄刪除。</p>
     *
     * @return 刪除的備份份數
     */
    public int pruneOldBackups(Path backupDir, int retentionCount, String operator) {
        String normOp = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOp, OperatorRole.CHECKER);
        int keep = Math.max(1, retentionCount);
        Path absDir = backupDir.toAbsolutePath().normalize();
        java.util.LinkedHashMap<Path, String> recorded = new java.util.LinkedHashMap<>();
        java.util.Map<Path, String> recordedSha = new java.util.HashMap<>();
        Set<Path> exemptPaths = new LinkedHashSet<>();
        Set<String> exemptShas = new LinkedHashSet<>();
        try (Connection conn = DbManager.get()) {
            ensureBackupTables(conn);
            for (PreDestructionMarker marker : loadPreDestructionMarkers(conn)) {
                if (PRE_DESTRUCTION_ACTIVE.equals(marker.status())) {
                    exemptPaths.add(normalizePath(marker.backupPath()));
                    if (marker.sha256Hex() != null) {
                        exemptShas.add(marker.sha256Hex().toLowerCase(Locale.ROOT));
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT file_path, offsite_path, sha256_hex FROM backup_records "
                            + "WHERE encrypted = 1 ORDER BY id DESC");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Path file = Paths.get(rs.getString(1)).toAbsolutePath().normalize();
                    if (file.startsWith(absDir) && file.getFileName().toString().endsWith(".db.enc")) {
                        recorded.putIfAbsent(file, rs.getString(2));
                        recordedSha.putIfAbsent(file, rs.getString(3));
                    }
                }
            }
        } catch (SQLException e) {
            LOG.warning("讀取 backup_records 修剪清單失敗: " + e.getMessage());
            return 0;
        }
        int pruned = 0;
        int ordinaryIndex = 0;
        for (var entry : recorded.entrySet()) {
            Path candidate = entry.getKey();
            String sha = recordedSha.get(candidate);
            if (exemptPaths.contains(candidate)
                    || (sha != null && exemptShas.contains(sha.toLowerCase(Locale.ROOT)))) {
                continue;
            }
            ordinaryIndex++;
            if (ordinaryIndex <= keep) {
                continue;
            }
            Path file = entry.getKey();
            try {
                boolean deleted = Files.deleteIfExists(file);
                Files.deleteIfExists(checksumSidecarPath(file));
                String offsite = entry.getValue();
                if (offsite != null && !offsite.isBlank()) {
                    Path offsiteFile = Paths.get(offsite);
                    Files.deleteIfExists(offsiteFile);
                    Files.deleteIfExists(checksumSidecarPath(offsiteFile));
                }
                if (deleted) {
                    pruned++;
                    auditBestEffort("BACKUP_PRUNED", "database", null, normOp, null,
                            "修剪舊備份: " + file.getFileName() + "（保留最新 " + keep + " 份）");
                }
            } catch (IOException e) {
                LOG.warning("修剪舊備份失敗: " + file + " - " + e.getMessage());
            }
        }
        return pruned;
    }

    // ---------- 銷毀前備份保存政策（O 批＋P 批 P1／P2，不升 schema） ----------

    /**
     * 銷毀前備份到期保留天數（O 批，P1 擴及未執行批次）：已執行者
     * 自銷毀執行時間、未實際執行者自備份時間（其後實際銷毀者延後
     * 至銷毀時間）起算滿此天數，且起算點後已有一份經解密抽驗通過
     * 的成功加密備份時，自動清理該銷毀前備份。常數明示於文件，
     * 可依內部政策調整後重新部署；不提供執行期設定，避免未經
     * 審計的保存政策變更。
     */
    public static final int PRE_DESTRUCTION_BACKUP_RETENTION_DAYS = 90;

    /** 銷毀前備份標記狀態：保存中（修剪豁免）。 */
    public static final String PRE_DESTRUCTION_ACTIVE = "ACTIVE";
    /** 銷毀前備份標記狀態：到期自動清理刪除。 */
    public static final String PRE_DESTRUCTION_DELETED_AUTO = "DELETED_AUTO";
    /** 銷毀前備份標記狀態：CHECKER 填理由提前刪除。 */
    public static final String PRE_DESTRUCTION_DELETED_EARLY = "DELETED_EARLY";

    /** 清理依據（P1）：該備份對應的銷毀已實際執行，90 天自執行時間起算。 */
    public static final String PRE_DESTRUCTION_BASIS_EXECUTED = "EXECUTED";
    /**
     * 清理依據（P1）：批次已取消且該備份未對應任何實際銷毀，
     * 90 天自備份時間起算（取消時標記）。
     */
    public static final String PRE_DESTRUCTION_BASIS_BATCH_CANCELLED = "BATCH_CANCELLED";
    /**
     * 清理依據（P1）：備份後閘門／清單重驗失敗、該次執行中止，
     * 該備份未對應實際銷毀，90 天自備份時間起算（日後重跑會重新
     * 備份，本份不再被執行流程需要；若該批次其後實際銷毀，起算點
     * 延後至實際銷毀時間，見清理判定）。
     */
    public static final String PRE_DESTRUCTION_BASIS_EXECUTION_ABORTED = "EXECUTION_ABORTED";

    private static final String PRE_DESTRUCTION_META_PREFIX = "destruction_pre_backup:";

    /**
     * 銷毀前備份一列（O 批，P1 增備份時間與清理依據）：關聯銷毀
     * 批次、備份路徑與 SHA-256、備份時間（legacy 無備份紀錄可查時
     * 為 null）、銷毀執行時間（未實際執行時為 null）、清理依據
     * （{@code EXECUTED}／{@code BATCH_CANCELLED}／
     * {@code EXECUTION_ABORTED}；尚未判定時為 null）、保存狀態與
     * 刪除事實（刪除時間／刪除者／理由；未刪除時為 null）。刪除
     * 事實記於此標記紀錄與審計，不改不可變銷毀證明，批次列的
     * backup_path／backup_sha256 亦保留為歷史參照不清除。
     */
    public record PreDestructionBackupInfo(String batchId, Path backupPath, String sha256Hex,
                                           String backupAt, String executedAt,
                                           String cleanupBasis, String status,
                                           String deletedAt, String deletedBy,
                                           String deletionReason) {}

    private record PreDestructionMarker(String batchId, Path backupPath, String sha256Hex,
                                        String executedAt, String status, String deletedAt,
                                        String deletedBy, String deletionReason,
                                        Long backupRecordId, boolean legacy,
                                        String backupAt, String cleanupBasis, String basisAt) {
        PreDestructionBackupInfo info() {
            return new PreDestructionBackupInfo(batchId, backupPath, sha256Hex, backupAt,
                    executedAt, cleanupBasis, status, deletedAt, deletedBy, deletionReason);
        }

        PreDestructionMarker withStatus(String newStatus, String at, String by, String reason) {
            return new PreDestructionMarker(batchId, backupPath, sha256Hex, executedAt,
                    newStatus, at, by, reason, backupRecordId, legacy,
                    backupAt, cleanupBasis, basisAt);
        }

        PreDestructionMarker withBasis(String basis, String at) {
            return new PreDestructionMarker(batchId, backupPath, sha256Hex, executedAt,
                    status, deletedAt, deletedBy, deletionReason, backupRecordId, legacy,
                    backupAt, basis, at);
        }
    }

    private static Path normalizePath(Path path) {
        return path == null ? null : path.toAbsolutePath().normalize();
    }

    private static Path normalizePath(String path) {
        return path == null || path.isBlank() ? null
                : Paths.get(path.trim()).toAbsolutePath().normalize();
    }

    private static String encodeField(String value) {
        return value == null ? "" : Base64.getUrlEncoder().withoutPadding()
                .encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String decodeField(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        return new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
    }

    private static String preDestructionMetaKey(PreDestructionMarker marker) {
        if (marker.sha256Hex() != null && !marker.sha256Hex().isBlank()) {
            return PRE_DESTRUCTION_META_PREFIX
                    + marker.sha256Hex().trim().toLowerCase(Locale.ROOT);
        }
        // legacy 批次／證明缺雜湊時的退路：以路徑雜湊為鍵（標記值內
        // 仍保存實際欄位，sha256Hex 維持 null 不假裝有雜湊）。
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                    normalizePath(marker.backupPath()).toString()
                            .getBytes(StandardCharsets.UTF_8));
            return PRE_DESTRUCTION_META_PREFIX + "path-" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 演算法不可用", e);
        }
    }

    /**
     * 標記編碼 v2（P1）：v1 十欄後加備份時間、清理依據、依據判定
     * 時間。舊 v1 標記仍可解碼（新欄位為 null，清理判定以批次／
     * 備份紀錄推導補齊）；寫入一律 v2。不升 schema。
     */
    private static String encodeMarker(PreDestructionMarker marker) {
        return String.join("|", "v2",
                encodeField(marker.batchId()),
                encodeField(normalizePath(marker.backupPath()).toString()),
                encodeField(marker.sha256Hex()),
                encodeField(marker.executedAt()),
                marker.status(),
                encodeField(marker.deletedAt()),
                encodeField(marker.deletedBy()),
                encodeField(marker.deletionReason()),
                marker.backupRecordId() == null ? "" : marker.backupRecordId().toString(),
                encodeField(marker.backupAt()),
                encodeField(marker.cleanupBasis()),
                encodeField(marker.basisAt()));
    }

    private static PreDestructionMarker decodeMarker(String value) {
        String[] parts = value == null ? new String[0] : value.split("\\|", -1);
        boolean v1 = parts.length == 10 && "v1".equals(parts[0]);
        boolean v2 = parts.length == 13 && "v2".equals(parts[0]);
        if (!v1 && !v2) {
            throw new IllegalArgumentException("銷毀前備份標記格式不符");
        }
        String recordId = parts[9];
        return new PreDestructionMarker(decodeField(parts[1]),
                Paths.get(decodeField(parts[2])), decodeField(parts[3]),
                decodeField(parts[4]), parts[5], decodeField(parts[6]),
                decodeField(parts[7]), decodeField(parts[8]),
                recordId == null || recordId.isBlank() ? null : Long.valueOf(recordId),
                false,
                v2 ? decodeField(parts[10]) : null,
                v2 ? decodeField(parts[11]) : null,
                v2 ? decodeField(parts[12]) : null);
    }

    private static boolean tableExists(Connection conn, String table) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * 載入全部銷毀前備份標記：system_meta 明確標記者優先；O 批前
     * 既有銷毀證明／批次所指備份（無標記者）以 legacy 推導納入，
     * 使其同受修剪豁免、到期清理與提前刪除政策，不因政策上線
     * 時間而被悄悄修剪或無限期保留。已刪除標記所指路徑不再以
     * legacy 形式復活。
     */
    private List<PreDestructionMarker> loadPreDestructionMarkers(Connection conn)
            throws SQLException {
        List<PreDestructionMarker> markers = new ArrayList<>();
        Set<Path> markedPaths = new LinkedHashSet<>();
        if (tableExists(conn, "system_meta")) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT meta_value FROM system_meta WHERE meta_key LIKE ?")) {
                ps.setString(1, PRE_DESTRUCTION_META_PREFIX + "%");
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        try {
                            PreDestructionMarker marker = decodeMarker(rs.getString(1));
                            markers.add(marker);
                            markedPaths.add(normalizePath(marker.backupPath()));
                        } catch (RuntimeException e) {
                            // 單筆標記損壞不使整批政策失效；該備份仍可由
                            // 下方批次／證明 legacy 推導保護（路徑參照）。
                            LOG.warning("銷毀前備份標記解析失敗，改以批次／證明參照保護: "
                                    + e.getMessage());
                        }
                    }
                }
            }
        }
        Set<String> legacySeen = new LinkedHashSet<>();
        if (tableExists(conn, "destruction_certificates")) {
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT batch_id, backup_path, backup_sha256, executed_at "
                                 + "FROM destruction_certificates "
                                 + "WHERE backup_path IS NOT NULL ORDER BY id")) {
                while (rs.next()) {
                    addLegacyMarker(conn, markers, markedPaths, legacySeen, rs.getString(1),
                            rs.getString(2), rs.getString(3), rs.getString(4),
                            PRE_DESTRUCTION_BASIS_EXECUTED);
                }
            }
        }
        if (tableExists(conn, "destruction_batches")) {
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT id, backup_path, backup_sha256, executed_at, status "
                                 + "FROM destruction_batches "
                                 + "WHERE backup_path IS NOT NULL ORDER BY requested_at, id")) {
                while (rs.next()) {
                    String executedAt = rs.getString(4);
                    String batchStatus = rs.getString(5);
                    // P1：legacy 未執行批次（取消／閘門重驗失敗後未執行）
                    // 亦納入到期清理推導：已取消者依據為 BATCH_CANCELLED，
                    // 其餘未執行者依據未定、清理判定以備份時間起算。
                    String basis = executedAt != null ? PRE_DESTRUCTION_BASIS_EXECUTED
                            : "CANCELLED".equals(batchStatus)
                                    ? PRE_DESTRUCTION_BASIS_BATCH_CANCELLED : null;
                    addLegacyMarker(conn, markers, markedPaths, legacySeen, rs.getString(1),
                            rs.getString(2), rs.getString(3), executedAt, basis);
                }
            }
        }
        return markers;
    }

    private static void addLegacyMarker(Connection conn, List<PreDestructionMarker> markers,
                                        Set<Path> markedPaths, Set<String> legacySeen,
                                        String batchId, String backupPath,
                                        String sha256Hex, String executedAt, String basis)
            throws SQLException {
        Path path = normalizePath(backupPath);
        if (path == null || markedPaths.contains(path)) {
            return;
        }
        String dedupeKey = path + "|"
                + (sha256Hex == null ? "" : sha256Hex.toLowerCase(Locale.ROOT));
        if (!legacySeen.add(dedupeKey)) {
            return;
        }
        BackupRecordMeta meta = lookupBackupRecordMeta(conn, path, sha256Hex);
        markers.add(new PreDestructionMarker(batchId, path, sha256Hex, executedAt,
                PRE_DESTRUCTION_ACTIVE, null, null, null,
                meta == null ? null : meta.id(), true,
                meta == null ? null : meta.createdAt(), basis, executedAt));
    }

    /** backup_records 一列的識別與建立時間（標記備份時間／序號推導用）。 */
    private record BackupRecordMeta(long id, String createdAt) {}

    private static BackupRecordMeta lookupBackupRecordMeta(Connection conn, Path backupPath,
                                                           String sha256Hex)
            throws SQLException {
        if (!tableExists(conn, "backup_records")) {
            return null;
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, created_at FROM backup_records WHERE file_path = ? "
                        + "AND (? IS NULL OR sha256_hex = ?) ORDER BY id DESC LIMIT 1")) {
            ps.setString(1, normalizePath(backupPath).toString());
            ps.setString(2, sha256Hex);
            ps.setString(3, sha256Hex);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new BackupRecordMeta(rs.getLong(1), rs.getString(2)) : null;
            }
        }
    }

    /**
     * 標記銷毀前備份與批次的關聯（O 批）：由銷毀執行流程於記錄
     * 批次 backup_path 的同一交易內呼叫（本方法不 commit，隨呼叫端
     * 交易原子寫入）；標記失敗即隨交易回滾、銷毀中止，不在無
     * 修剪豁免保護下銷毀。執行時間於執行完成時另行回填
     * （{@link #recordPreDestructionBackupExecuted}）。
     */
    void markPreDestructionBackup(Connection conn, String batchId, Path backupPath,
                                  String sha256Hex) throws SQLException {
        BackupRecordMeta meta = lookupBackupRecordMeta(conn, backupPath, sha256Hex);
        // P1：備份時間取 backup_records 建立時間（查無紀錄時取標記
        // 當下時間，兩者相差僅執行流程的數秒），作為未實際執行時
        // 90 天到期的起算點。
        String backupAt = meta != null && meta.createdAt() != null
                ? meta.createdAt() : LocalDateTime.now().format(SCHEDULE_TS);
        PreDestructionMarker fresh = new PreDestructionMarker(batchId,
                normalizePath(backupPath), sha256Hex, null, PRE_DESTRUCTION_ACTIVE,
                null, null, null, meta == null ? null : meta.id(), false,
                backupAt, null, null);
        String key = preDestructionMetaKey(fresh);
        String existing = readMetaValue(conn, key);
        if (existing != null) {
            try {
                PreDestructionMarker old = decodeMarker(existing);
                if (!PRE_DESTRUCTION_ACTIVE.equals(old.status())) {
                    // 同雜湊備份曾被刪除：不覆寫刪除事實；本次備份仍由
                    // 批次／證明參照（legacy 推導）受修剪豁免保護。
                    return;
                }
                fresh = new PreDestructionMarker(batchId, fresh.backupPath(), sha256Hex,
                        old.executedAt(), PRE_DESTRUCTION_ACTIVE, null, null, null,
                        fresh.backupRecordId() != null
                                ? fresh.backupRecordId() : old.backupRecordId(), false,
                        old.backupAt() != null ? old.backupAt() : backupAt,
                        old.cleanupBasis(), old.basisAt());
            } catch (RuntimeException ignored) {
                // 損壞標記以新標記覆寫修復。
            }
        }
        writeMeta(conn, key, encodeMarker(fresh));
    }

    /**
     * 回填銷毀執行時間到標記（O 批）：由銷毀執行流程於寫入批次
     * executed_at 與銷毀證明的同一交易內呼叫（不 commit）。標記
     * 不存在時（例如標記寫入前流程中斷後重跑）於此補建；已刪除
     * 標記不覆寫刪除事實。
     */
    void recordPreDestructionBackupExecuted(Connection conn, String batchId, Path backupPath,
                                            String sha256Hex, String executedAt)
            throws SQLException {
        BackupRecordMeta meta = lookupBackupRecordMeta(conn, backupPath, sha256Hex);
        PreDestructionMarker fresh = new PreDestructionMarker(batchId,
                normalizePath(backupPath), sha256Hex, executedAt, PRE_DESTRUCTION_ACTIVE,
                null, null, null, meta == null ? null : meta.id(), false,
                meta == null ? null : meta.createdAt(),
                PRE_DESTRUCTION_BASIS_EXECUTED, executedAt);
        String key = preDestructionMetaKey(fresh);
        String existing = readMetaValue(conn, key);
        if (existing != null) {
            try {
                PreDestructionMarker old = decodeMarker(existing);
                if (!PRE_DESTRUCTION_ACTIVE.equals(old.status())) {
                    return;
                }
                fresh = new PreDestructionMarker(batchId, fresh.backupPath(), sha256Hex,
                        executedAt, PRE_DESTRUCTION_ACTIVE, null, null, null,
                        fresh.backupRecordId() != null
                                ? fresh.backupRecordId() : old.backupRecordId(), false,
                        old.backupAt() != null ? old.backupAt() : fresh.backupAt(),
                        PRE_DESTRUCTION_BASIS_EXECUTED, executedAt);
            } catch (RuntimeException ignored) {
                // 損壞標記以新標記覆寫修復。
            }
        }
        writeMeta(conn, key, encodeMarker(fresh));
    }

    /**
     * 批次取消時標記其未執行銷毀前備份為可清理（P1）：由銷毀取消
     * 流程於取消批次的同一交易內呼叫（不 commit）。僅標記保存中
     * 且<b>無執行時間</b>者（依據 {@code BATCH_CANCELLED}）；
     * 已實際執行（含 PARTIALLY_EXECUTED 後取消剩餘項目）的備份
     * 依據與起算點不變，仍自銷毀執行起算 90 天——部分銷毀的
     * 回復需求不因取消剩餘項目而消失。legacy 推導標記於此補建
     * system_meta 標記，使依據可查。到期判定仍須滿 90 天（自備份
     * 時間起算）且有解密抽驗通過的後續備份，不因取消立即刪除。
     *
     * @return 本次標記為可清理的份數
     */
    int markPreDestructionBackupsBatchCancelled(Connection conn, String batchId,
                                                String cancelledAt) throws SQLException {
        int marked = 0;
        for (PreDestructionMarker marker : loadPreDestructionMarkers(conn)) {
            if (!batchId.equals(marker.batchId())
                    || !PRE_DESTRUCTION_ACTIVE.equals(marker.status())
                    || marker.executedAt() != null) {
                continue;
            }
            writeMeta(conn, preDestructionMetaKey(marker),
                    encodeMarker(marker.withBasis(
                            PRE_DESTRUCTION_BASIS_BATCH_CANCELLED, cancelledAt)));
            marked++;
        }
        return marked;
    }

    /**
     * 備份後閘門／清單重驗失敗、該次執行中止時，標記該份備份未
     * 對應實際銷毀（P1，依據 {@code EXECUTION_ABORTED}）：批次
     * 維持 APPROVED／PARTIALLY_EXECUTED 可重跑，重跑會重新備份，
     * 本份不再被執行流程需要，90 天自備份時間起算納入到期清理
     * （其後該批次實際銷毀時起算點延後至銷毀時間）。僅標記保存
     * 中且無執行時間者；標記失敗僅記錄警告，不掩蓋中止原因。
     */
    void markPreDestructionBackupExecutionAborted(String batchId, Path backupPath,
                                                  String sha256Hex, String abortedAt,
                                                  String operator) {
        try (Connection conn = DbManager.get()) {
            PreDestructionMarker probe = new PreDestructionMarker(batchId,
                    normalizePath(backupPath), sha256Hex, null, PRE_DESTRUCTION_ACTIVE,
                    null, null, null, null, false, null, null, null);
            String existing = readMetaValue(conn, preDestructionMetaKey(probe));
            if (existing == null) {
                return;
            }
            PreDestructionMarker marker = decodeMarker(existing);
            if (!PRE_DESTRUCTION_ACTIVE.equals(marker.status())
                    || marker.executedAt() != null) {
                return;
            }
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                writeMeta(conn, preDestructionMetaKey(marker),
                        encodeMarker(marker.withBasis(
                                PRE_DESTRUCTION_BASIS_EXECUTION_ABORTED, abortedAt)));
                auditDao.log(conn, "PRE_DESTRUCTION_BACKUP_NOT_EXECUTED",
                        "destruction_batches", null, operator,
                        "batchId=" + batchId + "; backup=" + marker.backupPath(),
                        "cleanupBasis=" + PRE_DESTRUCTION_BASIS_EXECUTION_ABORTED
                                + "; backupAt=" + marker.backupAt()
                                + "; 備份後重驗失敗、該次執行中止，未銷毀任何項目；"
                                + "本份備份自備份時間起算 "
                                + PRE_DESTRUCTION_BACKUP_RETENTION_DAYS
                                + " 天後納入到期清理（仍須後續解密抽驗通過的備份）");
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        } catch (Exception e) {
            LOG.warning("標記未執行銷毀前備份清理依據失敗（不掩蓋執行中止原因）: batchId="
                    + batchId + " - " + e.getMessage());
        }
    }

    /** 列出銷毀前備份標記（含已刪除事實；僅 CHECKER）。 */
    public List<PreDestructionBackupInfo> listPreDestructionBackups(String operator) {
        String normOp = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOp, OperatorRole.CHECKER);
        try (Connection conn = DbManager.get()) {
            List<PreDestructionBackupInfo> list = loadPreDestructionMarkers(conn).stream()
                    .map(PreDestructionMarker::info)
                    .sorted(Comparator
                            .comparing(PreDestructionBackupInfo::executedAt,
                                    Comparator.nullsLast(Comparator.naturalOrder()))
                            .thenComparing(PreDestructionBackupInfo::batchId))
                    .toList();
            return list;
        } catch (SQLException e) {
            throw new BusinessException("查詢銷毀前備份標記失敗: " + e.getMessage(), e);
        }
    }

    /** 到期起算點判定結果（P1）：起算時間與依據說明（寫入刪除審計）。 */
    private record RetentionStart(LocalDateTime startAt, String basisDescription) {}

    /**
     * 到期起算點（P1）：已實際執行者自銷毀執行時間起算；未實際
     * 執行者（閘門重驗失敗中止／批次取消／批次仍待執行）自備份
     * 時間起算——該備份未對應任何銷毀、無回復窗口需求，重跑執行
     * 會重新備份，90 天為保守寬限。但若該批次其後已實際銷毀
     * （含部分執行、或證明／項目已銷毀），起算點延後至實際銷毀
     * 時間（批次 executed_at 與項目 destroyed_at 取晚者），避免
     * 未執行備份比實際銷毀的回復窗口更早被清理。備份時間無從
     * 查證（legacy 且無 backup_records 紀錄）或批次狀態查詢失敗
     * 時回傳 null、不清理（fail-safe，仍可 CHECKER 提前刪除）。
     */
    private RetentionStart retentionStart(PreDestructionMarker marker) {
        LocalDateTime executedAt = parseScheduleTs(marker.executedAt());
        if (executedAt != null) {
            return new RetentionStart(executedAt,
                    PRE_DESTRUCTION_BASIS_EXECUTED + "（銷毀執行時間起算）");
        }
        LocalDateTime backupAt = parseScheduleTs(marker.backupAt());
        if (backupAt == null) {
            // v1 舊標記無備份時間：以 backup_records 建立時間補齊。
            try (Connection conn = DbManager.get()) {
                BackupRecordMeta meta = lookupBackupRecordMeta(
                        conn, marker.backupPath(), marker.sha256Hex());
                backupAt = meta == null ? null : parseScheduleTs(meta.createdAt());
            } catch (SQLException e) {
                LOG.warning("查詢銷毀前備份時間失敗（視為起算點未定、不清理）: batchId="
                        + marker.batchId() + " - " + e.getMessage());
                return null;
            }
        }
        if (backupAt == null) {
            return null;
        }
        LocalDateTime start = backupAt;
        String basis = marker.cleanupBasis() != null
                ? marker.cleanupBasis() : "NOT_EXECUTED";
        try (Connection conn = DbManager.get()) {
            if (tableExists(conn, "destruction_batches")) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT executed_at FROM destruction_batches WHERE id = ?")) {
                    ps.setString(1, marker.batchId());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            LocalDateTime batchExecutedAt = parseScheduleTs(rs.getString(1));
                            if (batchExecutedAt != null && batchExecutedAt.isAfter(start)) {
                                start = batchExecutedAt;
                                basis += "（批次其後實際銷毀，起算延後至銷毀時間）";
                            }
                        }
                    }
                }
            }
            if (tableExists(conn, "destruction_batch_items")) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT MAX(destroyed_at) FROM destruction_batch_items "
                                + "WHERE batch_id = ? AND status = 'DESTROYED'")) {
                    ps.setString(1, marker.batchId());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            LocalDateTime lastDestroyedAt = parseScheduleTs(rs.getString(1));
                            if (lastDestroyedAt != null && lastDestroyedAt.isAfter(start)) {
                                start = lastDestroyedAt;
                                basis += "（批次已有項目實際銷毀，起算延後至銷毀時間）";
                            }
                        }
                    }
                }
            }
        } catch (SQLException e) {
            LOG.warning("查詢銷毀批次狀態失敗（視為起算點未定、不清理）: batchId="
                    + marker.batchId() + " - " + e.getMessage());
            return null;
        }
        return new RetentionStart(start, basis + "（備份時間起算）");
    }

    /** 解密抽驗嘗試上限（P2）：只驗最近數份候選，避免逐份解密大量舊備份。 */
    private static final int POST_BACKUP_VERIFY_MAX_ATTEMPTS = 3;

    /**
     * 起算點後成功備份是否存在且可解密（O 批條件二＋P2 解密抽驗）：
     * backup_records 有加密備份紀錄，其建立時間晚於起算點（嚴格
     * 大於，同秒備份不計、fail-safe 等下一份）、紀錄序晚於銷毀前
     * 備份本身，且檔案仍存在為一般檔案（非符號連結）；後續銷毀
     * 批次的執行前備份亦屬起算點後狀態備份，可滿足本條件。
     *
     * <p>P2：候選（最新至舊、至多 {@link #POST_BACKUP_VERIFY_MAX_ATTEMPTS}
     * 份）逐份唯讀解密抽驗（{@link #verifyBackupDecryptable}），
     * 任一份通過即滿足；全部驗不過（檔案竄改／損壞、金鑰遺失或
     * 版本不存在、非加密檔、解密後非完整帳套）視為條件未滿、
     * 不刪除銷毀前備份，並記錄警告與審計
     * {@code PRE_DESTRUCTION_BACKUP_DECRYPT_VERIFY_FAILED}。
     * 舊明文備份（encrypted=0）不計入候選：到期清理以加密備份
     * 為後續狀態憑據，明文備份不作為刪除銷毀前備份的依據
     * （fail-safe；請重新建立加密備份）。</p>
     */
    private boolean hasVerifiedPostDestructionBackup(PreDestructionMarker marker,
                                                     LocalDateTime referenceAt,
                                                     String operator) {
        List<Path> candidates = new ArrayList<>();
        try (Connection conn = DbManager.get()) {
            if (!tableExists(conn, "backup_records")) {
                return false;
            }
            String sql = "SELECT file_path FROM backup_records WHERE encrypted = 1 "
                    + "AND created_at > ?"
                    + (marker.backupRecordId() != null ? " AND id > ?" : "")
                    + " ORDER BY id DESC";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, referenceAt.format(SCHEDULE_TS));
                if (marker.backupRecordId() != null) {
                    ps.setLong(2, marker.backupRecordId());
                }
                try (ResultSet rs = ps.executeQuery()) {
                    Path own = normalizePath(marker.backupPath());
                    while (rs.next() && candidates.size() < POST_BACKUP_VERIFY_MAX_ATTEMPTS) {
                        Path candidate = normalizePath(rs.getString(1));
                        if (candidate == null || candidate.equals(own)) {
                            continue;
                        }
                        if (!Files.isSymbolicLink(candidate)
                                && Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
                            candidates.add(candidate);
                        }
                    }
                }
            }
        } catch (SQLException e) {
            LOG.warning("查詢銷毀後備份失敗（視為條件未滿、不清理）: " + e.getMessage());
            return false;
        }
        if (candidates.isEmpty()) {
            return false;
        }
        List<String> failures = new ArrayList<>();
        for (Path candidate : candidates) {
            String failure = verifyBackupDecryptable(candidate);
            if (failure == null) {
                return true;
            }
            failures.add(candidate.getFileName() + ": " + failure);
        }
        LOG.warning("銷毀後備份解密抽驗未通過，銷毀前備份保留不清理: batchId="
                + marker.batchId() + " failures=" + failures);
        auditBestEffort("PRE_DESTRUCTION_BACKUP_DECRYPT_VERIFY_FAILED",
                "destruction_batches", null, operator,
                "batchId=" + marker.batchId() + "; backup=" + marker.backupPath(),
                "起算點後加密備份解密抽驗未通過（嘗試 " + candidates.size()
                        + " 份），到期條件視為未滿、銷毀前備份保留: " + failures);
        return false;
    }

    /**
     * 唯讀解密抽驗一份加密備份（P2）：checksum 有參照時須相符、
     * 檔頭須為加密格式、解密（GCM 驗證標籤）須成功、解密後明文
     * 須通過 integrity_check 且含帳套基本表（system_meta／
     * vouchers）。比照復原演練暫存作法：解密至擁有者權限暫存檔
     * （F5 harden）、唯讀輔助租賃檢查、不動現行帳套，檢查後覆寫
     * （fsync）刪除暫存明文，不留殘留。通過回傳 null，否則回傳
     * 失敗原因（不拋例外；金鑰遺失／版本不存在、檔案竄改皆為
     * 驗不過，fail-safe）。
     */
    private String verifyBackupDecryptable(Path candidate) {
        Path tempPlain = null;
        UnpackedBackup unpacked = null;
        try {
            if (!isEncryptedBackup(candidate)) {
                return "非加密備份格式（缺少 ENC1 檔頭），不作為後續狀態憑據";
            }
            if (checkStoredChecksum(candidate) == ChecksumStatus.MISMATCH) {
                return "checksum 與 sidecar／紀錄不符（可能已竄改或損毀）";
            }
            tempPlain = decryptBackupToTemp(candidate);
            // AP 批：bundle 備份另驗 manifest 雜湊與圖檔 HMAC，
            // 驗不過不作為後續狀態憑據（fail-safe）。
            unpacked = unpackBackup(tempPlain);
            try (Connection conn = DbManager.openAuxiliaryLease(
                         unpacked.dbFile().toAbsolutePath().toString(), DbManager.LeaseKind.BACKUP);
                 Statement st = conn.createStatement()) {
                st.execute("PRAGMA busy_timeout = 5000;");
                try (ResultSet rs = st.executeQuery("PRAGMA integrity_check;")) {
                    if (!rs.next() || !"ok".equalsIgnoreCase(rs.getString(1))) {
                        return "解密後 integrity_check 未通過";
                    }
                }
                try (ResultSet rs = st.executeQuery(
                        "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' "
                                + "AND name IN ('system_meta', 'vouchers')")) {
                    if (!rs.next() || rs.getInt(1) != 2) {
                        return "解密後非完整帳套（缺 system_meta／vouchers 基本表）";
                    }
                }
            }
            return null;
        } catch (Exception e) {
            return "解密抽驗失敗: " + e.getMessage();
        } finally {
            if (unpacked != null) {
                unpacked.cleanup();
            }
            if (tempPlain != null) {
                secureDeleteQuietly(tempPlain);
            }
        }
    }

    /**
     * 到期自動清理銷毀前備份（O 批＋P1／P2）：兩條件皆滿才刪除——
     * 起算點（已執行自銷毀執行、未執行自備份時間，見
     * {@link #retentionStart}）滿
     * {@link #PRE_DESTRUCTION_BACKUP_RETENTION_DAYS} 天，且起算點後
     * 已有一份經唯讀解密抽驗通過的成功加密備份。刪除含 sidecar
     * 與異地副本，覆寫（fsync）後刪除並寫審計
     * （{@code PRE_DESTRUCTION_BACKUP_EXPIRED_DELETED}，含清理
     * 依據）；單份清理失敗記錄警告與審計
     * （{@code PRE_DESTRUCTION_BACKUP_CLEANUP_FAILED}）、不中斷其餘
     * 清理與呼叫端主流程。觸發時機為排程備份成功後與銷毀執行後
     * （既有時機，不新增背景執行緒、不破壞 session 規則：兩者皆
     * CHECKER 登入情境）；兩時機皆未發生時備份保留更久（fail-safe
     * 方向）。僅 CHECKER 可呼叫。
     *
     * <p>{@code now} 為判定基準時間（排程傳入其檢查時間）；正式
     * 環境傳入未來時間不生效（一律以實際現在判定，防止繞過提前
     * 刪除的理由要求），僅測試模式可傳入未來時間模擬到期，比照
     * {@code VoucherService.todayOverrideForTest} 慣例。</p>
     *
     * @return 本次自動清理刪除的份數
     */
    public int cleanupExpiredPreDestructionBackups(String operator, LocalDateTime now) {
        String normOp = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOp, OperatorRole.CHECKER);
        LocalDateTime effectiveNow = effectiveCleanupNow(now);
        List<PreDestructionMarker> markers;
        try (Connection conn = DbManager.get()) {
            markers = loadPreDestructionMarkers(conn);
        } catch (SQLException e) {
            LOG.warning("讀取銷毀前備份標記失敗（本次不清理）: " + e.getMessage());
            auditBestEffort("PRE_DESTRUCTION_BACKUP_CLEANUP_FAILED",
                    "destruction_batches", null, normOp, null,
                    "讀取銷毀前備份標記失敗: " + e.getMessage());
            return 0;
        }
        int cleaned = 0;
        for (PreDestructionMarker marker : markers) {
            if (!PRE_DESTRUCTION_ACTIVE.equals(marker.status())) {
                continue;
            }
            RetentionStart retention = retentionStart(marker);
            if (retention == null
                    || effectiveNow.isBefore(retention.startAt()
                            .plusDays(PRE_DESTRUCTION_BACKUP_RETENTION_DAYS))) {
                continue;
            }
            if (!hasVerifiedPostDestructionBackup(marker, retention.startAt(), normOp)) {
                continue;
            }
            try {
                deletePreDestructionBackup(marker, normOp, PRE_DESTRUCTION_DELETED_AUTO,
                        "到期自動清理：起算點滿 " + PRE_DESTRUCTION_BACKUP_RETENTION_DAYS
                                + " 天且起算點後已有解密抽驗通過的成功加密備份"
                                + "（清理依據 " + retention.basisDescription() + "）",
                        effectiveNow.format(SCHEDULE_TS));
                cleaned++;
            } catch (Exception e) {
                LOG.warning("銷毀前備份到期清理失敗（保留標記、下次再試）: batchId="
                        + marker.batchId() + " backup=" + marker.backupPath()
                        + " - " + e.getMessage());
                auditBestEffort("PRE_DESTRUCTION_BACKUP_CLEANUP_FAILED",
                        "destruction_batches", null, normOp, null,
                        "batchId=" + marker.batchId() + "; backup=" + marker.backupPath()
                                + "; 到期清理失敗: " + e.getMessage());
            }
        }
        return cleaned;
    }

    private static LocalDateTime effectiveCleanupNow(LocalDateTime now) {
        LocalDateTime realNow = LocalDateTime.now();
        if (now == null) {
            return realNow;
        }
        if (now.isAfter(realNow.plusMinutes(5)) && !SessionContext.isTestMode()) {
            LOG.warning("銷毀前備份到期清理收到未來時間（正式環境忽略，改以實際現在判定）: "
                    + now);
            return realNow;
        }
        return now;
    }

    /**
     * 到期前提前刪除某批次全部保存中的銷毀前備份（O 批）：僅
     * CHECKER、理由必填（服務層強制），覆寫（fsync）刪除含
     * sidecar 與異地副本，逐份寫審計
     * （{@code PRE_DESTRUCTION_BACKUP_EARLY_DELETED}）並更新標記
     * 刪除事實；銷毀證明不變。由 DestructionExecutionService 於
     * 銷毀鎖內呼叫（避免與執行中銷毀競態刪除其執行前備份），
     * 故為 package-private，不直接對外開放。
     *
     * @return 刪除的份數
     */
    int deletePreDestructionBackupsEarly(String batchId, String reason, String operator) {
        String normOp = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOp, OperatorRole.CHECKER);
        if (batchId == null || batchId.isBlank()) {
            throw new BusinessException("提前刪除銷毀前備份須指定銷毀批次編號");
        }
        if (reason == null || reason.isBlank()) {
            throw new BusinessException("提前刪除銷毀前備份必須填寫理由（將寫入審計）");
        }
        List<PreDestructionMarker> targets;
        try (Connection conn = DbManager.get()) {
            targets = loadPreDestructionMarkers(conn).stream()
                    .filter(m -> batchId.trim().equals(m.batchId())
                            && PRE_DESTRUCTION_ACTIVE.equals(m.status()))
                    .toList();
        } catch (SQLException e) {
            throw new BusinessException("查詢銷毀前備份標記失敗: " + e.getMessage(), e);
        }
        if (targets.isEmpty()) {
            throw new BusinessException("銷毀批次 [" + batchId.trim()
                    + "] 無保存中的銷毀前備份（不存在或已刪除）");
        }
        int deleted = 0;
        List<String> failures = new ArrayList<>();
        String deletedAt = LocalDateTime.now().format(SCHEDULE_TS);
        for (PreDestructionMarker marker : targets) {
            try {
                deletePreDestructionBackup(marker, normOp,
                        PRE_DESTRUCTION_DELETED_EARLY, reason.trim(), deletedAt);
                deleted++;
            } catch (Exception e) {
                failures.add(marker.backupPath() + ": " + e.getMessage());
            }
        }
        if (!failures.isEmpty()) {
            throw new BusinessException("提前刪除銷毀前備份部分失敗（成功 " + deleted
                    + " 份、失敗 " + failures.size() + " 份，失敗者標記保留）: " + failures);
        }
        return deleted;
    }

    /**
     * 刪除單份銷毀前備份並記錄刪除事實：主檔、sidecar、異地副本與
     * 其 sidecar 一併覆寫（fsync）刪除（比照既有修剪範圍、覆寫
     * 方式比照 M3）。任一目標為符號連結或非一般檔案時整份中止
     * 不刪（不跟隨連結覆寫目標）；主檔已不存在時仍清理 sidecar／
     * 異地副本並記錄刪除事實（審計註記 fileAlreadyMissing），使
     * 標記可結案。標記更新與審計同一交易；檔案已刪但紀錄寫入
     * 失敗時拋出，下次清理／提前刪除見檔案不存在即可補記。
     */
    private void deletePreDestructionBackup(PreDestructionMarker marker, String operator,
                                            String newStatus, String reason, String deletedAt)
            throws IOException, SQLException {
        Path main = normalizePath(marker.backupPath());
        List<Path> targets = new ArrayList<>();
        targets.add(main);
        targets.add(checksumSidecarPath(main));
        String offsite = lookupOffsitePath(main);
        if (offsite != null && !offsite.isBlank()) {
            Path offsiteFile = normalizePath(offsite);
            if (!offsiteFile.equals(main)) {
                targets.add(offsiteFile);
                targets.add(checksumSidecarPath(offsiteFile));
            }
        }
        for (Path target : targets) {
            if (Files.isSymbolicLink(target)
                    || (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                            && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))) {
                throw new IOException("銷毀前備份目標非一般檔案或為符號連結，拒絕刪除: "
                        + target);
            }
        }
        boolean fileAlreadyMissing = !Files.exists(main, LinkOption.NOFOLLOW_LINKS);
        for (Path target : targets) {
            secureDelete(target);
        }
        PreDestructionMarker deleted = marker.withStatus(newStatus, deletedAt, operator, reason);
        String action = PRE_DESTRUCTION_DELETED_EARLY.equals(newStatus)
                ? "PRE_DESTRUCTION_BACKUP_EARLY_DELETED"
                : "PRE_DESTRUCTION_BACKUP_EXPIRED_DELETED";
        try (Connection conn = DbManager.get()) {
            boolean originAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                writeMeta(conn, preDestructionMetaKey(deleted), encodeMarker(deleted));
                auditDao.log(conn, action, "destruction_batches", null, operator,
                        "batchId=" + marker.batchId() + "; backup=" + main
                                + "; sha256=" + marker.sha256Hex()
                                + "; backupAt=" + marker.backupAt()
                                + "; executedAt=" + marker.executedAt()
                                + "; cleanupBasis=" + marker.cleanupBasis(),
                        "status=" + newStatus + "; deletedAt=" + deletedAt
                                + "; reason=" + reason
                                + "; fileAlreadyMissing=" + fileAlreadyMissing
                                + "; certificateUnchanged=true");
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                if (e instanceof SQLException se) {
                    throw se;
                }
                throw new SQLException("記錄銷毀前備份刪除事實失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(originAutoCommit);
            }
        }
    }

    private String lookupOffsitePath(Path backupPath) {
        try (Connection conn = DbManager.get()) {
            if (!tableExists(conn, "backup_records")) {
                return null;
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT offsite_path FROM backup_records WHERE file_path = ? "
                            + "AND offsite_path IS NOT NULL ORDER BY id DESC LIMIT 1")) {
                ps.setString(1, normalizePath(backupPath).toString());
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            }
        } catch (SQLException e) {
            LOG.warning("查詢銷毀前備份異地副本失敗: " + e.getMessage());
            return null;
        }
    }

    private void recordScheduleOutcome(LocalDateTime now, boolean success, String failureMessage) {
        try (Connection conn = DbManager.get()) {
            writeMeta(conn, "backup_schedule_last_run", now.format(SCHEDULE_TS));
            writeMeta(conn, "backup_schedule_last_result", success ? "SUCCESS" : "FAILED");
            writeMeta(conn, "backup_schedule_last_failure",
                    success ? "" : now.format(SCHEDULE_TS) + " " + failureMessage);
        } catch (SQLException e) {
            LOG.warning("寫入排程結果失敗: " + e.getMessage());
        }
    }

    private static void writeMeta(Connection conn, String key, String value) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO system_meta (meta_key, meta_value) VALUES (?, ?) "
                        + "ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value")) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        }
    }

    private static int parseIntOr(String value, int fallback) {
        try {
            return value == null ? fallback : Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static LocalDateTime parseScheduleTs(String value) {
        try {
            return value == null || value.isBlank() ? null : LocalDateTime.parse(value.trim(), SCHEDULE_TS);
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ---------- 異地備份目錄 ----------

    /** 讀取異地備份目錄（system_meta.backup_offsite_dir）；未設定或讀取失敗回傳 null。 */
    public String getOffsiteDir() {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT meta_value FROM system_meta WHERE meta_key = ?")) {
            ps.setString(1, OFFSITE_DIR_META_KEY);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String v = rs.getString(1);
                    return (v == null || v.isBlank()) ? null : v.trim();
                }
            }
        } catch (SQLException ignored) {
        }
        return null;
    }

    /**
     * 設定異地備份目錄（僅 CHECKER）。目錄須為絕對路徑、不得與主備份目錄相同、
     * 不得位於 data／attachments 目錄內；目錄不存在時建立。傳入空白即清除設定。
     */
    public void setOffsiteDir(String dir, String operator) throws IOException {
        String normOp = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOp, OperatorRole.CHECKER);
        if (dir == null || dir.isBlank()) {
            try (Connection conn = DbManager.get();
                 PreparedStatement ps = conn.prepareStatement(
                         "DELETE FROM system_meta WHERE meta_key = ?")) {
                ps.setString(1, OFFSITE_DIR_META_KEY);
                ps.executeUpdate();
                auditDao.log(conn, "BACKUP_OFFSITE_DIR_SET", "system_meta", null, normOp, null, "cleared");
            } catch (SQLException e) {
                throw new IOException("清除異地備份目錄設定失敗: " + e.getMessage(), e);
            }
            return;
        }
        Path p = Paths.get(dir.trim()).toAbsolutePath().normalize();
        Path primary = Paths.get("backup").toAbsolutePath().normalize();
        if (p.equals(primary)) {
            throw new BusinessException("異地備份目錄不得與主備份目錄相同");
        }
        Path dataDir = Paths.get("data").toAbsolutePath().normalize();
        Path attachDir = Paths.get("attachments").toAbsolutePath().normalize();
        if (p.startsWith(dataDir) || p.startsWith(attachDir)) {
            throw new BusinessException("異地備份目錄不得位於資料庫（data/）或附件（attachments/）目錄內");
        }
        if (Files.exists(p) && !Files.isDirectory(p)) {
            throw new BusinessException("異地備份目錄路徑已存在且不是目錄: " + p);
        }
        Files.createDirectories(p);
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO system_meta (meta_key, meta_value) VALUES (?, ?) "
                             + "ON CONFLICT(meta_key) DO UPDATE SET meta_value = excluded.meta_value")) {
            ps.setString(1, OFFSITE_DIR_META_KEY);
            ps.setString(2, p.toString());
            ps.executeUpdate();
            auditDao.log(conn, "BACKUP_OFFSITE_DIR_SET", "system_meta", null, normOp, null,
                    "backup_offsite_dir=" + p);
        } catch (SQLException e) {
            throw new IOException("設定異地備份目錄失敗: " + e.getMessage(), e);
        }
    }

    // ---------- 檔案級完整性（SHA-256 sidecar） ----------

    /** 計算檔案 SHA-256（小寫 hex）。 */
    public static String computeSha256Hex(Path file) throws IOException {
        final MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 演算法不可用", e);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    /** 備份檔對應的 sidecar 路徑（檔名後加 {@code .sha256}）。 */
    public static Path checksumSidecarPath(Path backupFile) {
        return backupFile.resolveSibling(backupFile.getFileName().toString() + ".sha256");
    }

    /** 寫入 sidecar（格式與 sha256sum 相容：{@code <hex>␣␣<檔名>}）。 */
    public void writeChecksumSidecar(Path backupFile, String sha256Hex) throws IOException {
        String line = sha256Hex + "  " + backupFile.getFileName().toString() + System.lineSeparator();
        Files.writeString(checksumSidecarPath(backupFile), line, StandardCharsets.UTF_8);
    }

    /** 讀取 sidecar 期望雜湊；無 sidecar 或格式無效回傳 null。 */
    public String readChecksumSidecar(Path backupFile) {
        Path sidecar = checksumSidecarPath(backupFile);
        if (!Files.exists(sidecar)) {
            return null;
        }
        try {
            String content = Files.readString(sidecar, StandardCharsets.UTF_8).trim();
            if (content.isEmpty()) {
                return null;
            }
            String first = content.split("\\s+")[0];
            return first.length() == 64 ? first.toLowerCase(Locale.ROOT) : null;
        } catch (IOException e) {
            return null;
        }
    }

    private enum ChecksumStatus { OK, MISMATCH, NO_REFERENCE }

    private ChecksumStatus checkStoredChecksum(Path backupFile) throws IOException {
        String actual = computeSha256Hex(backupFile);
        String expected = readChecksumSidecar(backupFile);
        if (expected == null) {
            expected = lookupRecordedSha256(backupFile);
        }
        if (expected == null) {
            return ChecksumStatus.NO_REFERENCE;
        }
        return expected.equalsIgnoreCase(actual) ? ChecksumStatus.OK : ChecksumStatus.MISMATCH;
    }

    /**
     * 還原／演練前比對 checksum：sidecar 或 backup_records 有參照且不符時，
     * 寫入 {@code RESTORE_CHECKSUM_MISMATCH} 審計紀錄並拒絕；無參照（舊備份）
     * 時放行，回傳 {@link ChecksumStatus#NO_REFERENCE}。
     */
    private ChecksumStatus verifyStoredChecksumOrThrow(Path backupFile, String operator) throws IOException {
        ChecksumStatus cs = checkStoredChecksum(backupFile);
        if (cs == ChecksumStatus.MISMATCH) {
            auditBestEffort("RESTORE_CHECKSUM_MISMATCH", "database", null, operator,
                    "File: " + backupFile.getFileName(), "checksum mismatch：sidecar／紀錄雜湊與檔案不符，拒絕還原");
            throw new IOException("備份檔案校驗和不符（可能已竄改或損毀），拒絕還原: " + backupFile.getFileName());
        }
        return cs;
    }

    private String lookupRecordedSha256(Path backupFile) {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT sha256_hex FROM backup_records WHERE file_path = ? ORDER BY id DESC LIMIT 1")) {
            ps.setString(1, backupFile.toAbsolutePath().toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString(1);
                }
            }
        } catch (SQLException ignored) {
        }
        return null;
    }

    // ---------- 備份／還原紀錄表 ----------

    private void ensureBackupTables(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS backup_records ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "created_at TEXT NOT NULL, "
                    + "operator TEXT NOT NULL, "
                    + "file_path TEXT NOT NULL, "
                    + "file_size_bytes INTEGER, "
                    + "sha256_hex TEXT NOT NULL, "
                    + "encrypted INTEGER NOT NULL DEFAULT 1, "
                    + "offsite_path TEXT, "
                    + "offsite_verified INTEGER NOT NULL DEFAULT 0)");
            st.execute("CREATE TABLE IF NOT EXISTS restore_drill_records ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "drill_at TEXT NOT NULL, "
                    + "operator TEXT NOT NULL, "
                    + "backup_id INTEGER REFERENCES backup_records(id), "
                    + "result TEXT NOT NULL, "
                    + "notes TEXT)");
        }
    }

    private long insertBackupRecord(Connection conn, String operator, Path file, String sha256Hex,
                                    boolean encrypted, String offsitePath, boolean offsiteVerified)
            throws SQLException {
        ensureBackupTables(conn);
        long size = -1;
        try {
            size = Files.size(file);
        } catch (IOException ignored) {
        }
        String sql = "INSERT INTO backup_records "
                + "(created_at, operator, file_path, file_size_bytes, sha256_hex, encrypted, offsite_path, offsite_verified) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            ps.setString(2, operator);
            ps.setString(3, file.toAbsolutePath().toString());
            if (size >= 0) {
                ps.setLong(4, size);
            } else {
                ps.setNull(4, Types.BIGINT);
            }
            ps.setString(5, sha256Hex);
            ps.setInt(6, encrypted ? 1 : 0);
            if (offsitePath != null) {
                ps.setString(7, offsitePath);
            } else {
                ps.setNull(7, Types.VARCHAR);
            }
            ps.setInt(8, offsiteVerified ? 1 : 0);
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
            }
        }
        return -1;
    }

    private record OffsiteInfo(String path, boolean verified) {}

    private OffsiteInfo lookupBackupRecordMeta(Path backupFile) {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT offsite_path, offsite_verified FROM backup_records "
                             + "WHERE file_path = ? ORDER BY id DESC LIMIT 1")) {
            ps.setString(1, backupFile.toAbsolutePath().toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return new OffsiteInfo(rs.getString(1), rs.getInt(2) == 1);
                }
            }
        } catch (SQLException ignored) {
        }
        return null;
    }

    private Long lookupBackupId(Path backupFile) {
        try (Connection conn = DbManager.get();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT id FROM backup_records WHERE file_path = ? ORDER BY id DESC LIMIT 1")) {
            ps.setString(1, backupFile.toAbsolutePath().toString());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
            }
        } catch (SQLException ignored) {
        }
        return null;
    }

    // ---------- 異地複製 ----------

    private record OffsiteResult(String path, boolean verified) {}

    /**
     * 將加密備份（含 sidecar）複製到異地目錄並以 SHA-256 驗證複製結果。
     * 任何失敗皆不拋例外（主備份不受影響），回傳 {@code (null, false)} 並寫審計。
     */
    private OffsiteResult copyOffsite(Path sourceFile, Path sidecarFile, String offsiteDirStr,
                                      Path primaryBackupDir, String operator) {
        Path offDir = Paths.get(offsiteDirStr).toAbsolutePath().normalize();
        Path primary = primaryBackupDir.toAbsolutePath().normalize();
        if (offDir.equals(primary)) {
            auditBestEffort("BACKUP_OFFSITE_FAILED", "database", null, operator,
                    "File: " + sourceFile.getFileName(), "異地目錄與主備份目錄相同，跳過異地複製");
            return new OffsiteResult(null, false);
        }
        try {
            if (!Files.exists(offDir)) {
                Files.createDirectories(offDir);
            }
            if (!Files.isDirectory(offDir)) {
                throw new IOException("異地目錄不是目錄: " + offDir);
            }
            Path dest = offDir.resolve(sourceFile.getFileName().toString());
            Files.copy(sourceFile, dest, StandardCopyOption.REPLACE_EXISTING);
            if (sidecarFile != null && Files.exists(sidecarFile)) {
                Files.copy(sidecarFile, offDir.resolve(sidecarFile.getFileName().toString()),
                        StandardCopyOption.REPLACE_EXISTING);
            }
            String srcHash = computeSha256Hex(sourceFile);
            String dstHash = computeSha256Hex(dest);
            boolean verified = srcHash.equalsIgnoreCase(dstHash);
            if (!verified) {
                auditBestEffort("BACKUP_OFFSITE_FAILED", "database", null, operator,
                        "File: " + sourceFile.getFileName(),
                        "異地複製後 SHA-256 不符（來源 " + srcHash + "／異地 " + dstHash + "）");
            }
            return new OffsiteResult(dest.toAbsolutePath().toString(), verified);
        } catch (IOException e) {
            auditBestEffort("BACKUP_OFFSITE_FAILED", "database", null, operator,
                    "File: " + sourceFile.getFileName(), "異地複製失敗: " + e.getMessage());
            LOG.warning("異地備份複製失敗（主備份不受影響）: " + e.getMessage());
            return new OffsiteResult(null, false);
        }
    }

    // ---------- 租戶授權閘門（B1） ----------

    /**
     * 備份／還原的租戶授權檢查：內容檔內部 client_id 與檔名推導身分任一
     * 對應已註冊租戶時，操作者須通過兩層授權（fail-closed，拒絕訊息明確）。
     */
    private void requireTenantAuthorizationForOperator(Path contentFile, String namePath,
                                                       String operator, String action) {
        for (String tenantId : DbManager.registeredTenantsRequiringAuthorization(contentFile, namePath)) {
            try {
                TenantSecurityService.requireAuthorizedForUser(operator, tenantId);
            } catch (SecurityException e) {
                throw new BusinessException(action + "拒絕：資料庫為已註冊租戶 [" + tenantId
                        + "] 所有，操作者 [" + operator + "] 須同時通過租戶授權（tenant_acl）"
                        + "與個人授權（user_tenants）方可" + action + "：" + e.getMessage());
            }
        }
    }

    /**
     * 還原專用：來源內容（解密後明文）、備份檔名（去 .enc 後綴）、既有
     * 目標庫內容與目標路徑四者辨識出的已註冊租戶皆須授權。目標為預設
     * 教學庫路徑時 client_a 豁免（由 DbManager 規則處理）；來源為
     * client_a 備份但目標非預設路徑時，client_a 仍受管制。
     */
    private void requireRestoreTenantAuthorization(Path plainSource, Path backupFile,
                                                   Path targetDbFile, String operator) {
        Set<String> tenants = new LinkedHashSet<>();
        tenants.addAll(DbManager.registeredTenantsRequiringAuthorization(
                plainSource, stripEncryptedSuffix(backupFile).toString()));
        tenants.addAll(DbManager.registeredTenantsRequiringAuthorization(
                targetDbFile, targetDbFile.toString()));
        // 來源內容屬 client_a、目標為預設教學庫時，來源辨識（以備份檔名
        // 推導，非預設路徑）會列入 client_a；此為預設庫自身備份還原，
        // 依預設教學庫豁免不予管制。
        String targetNorm = targetDbFile.toString().replace('\\', '/');
        while (targetNorm.startsWith("./")) {
            targetNorm = targetNorm.substring(2);
        }
        if (DbManager.DEFAULT_DB_PATH.equals(targetNorm)) {
            tenants.remove(DbManager.DEFAULT_CLIENT_ID);
        }
        for (String tenantId : tenants) {
            try {
                TenantSecurityService.requireAuthorizedForUser(operator, tenantId);
            } catch (SecurityException e) {
                throw new BusinessException("還原拒絕：還原來源／目標為已註冊租戶 [" + tenantId
                        + "] 的資料庫，操作者 [" + operator + "] 須同時通過租戶授權（tenant_acl）"
                        + "與個人授權（user_tenants）方可還原：" + e.getMessage());
            }
        }
    }

    // ---------- 客戶身分比對 ----------

    /**
     * 帳套身分比對（與舊版 restore 相同規則與措辭）：先比對資料庫內載
     * {@code system_meta.client_id}（杜絕改檔名繞過），再比對檔名。
     *
     * @param contentFile 內容來源（明文庫檔；加密備份為解密後暫存檔）
     * @param nameFile    檔名來源（原始備份檔；加密備份檔名須先去 {@code .enc} 後綴再比對，
     *                    否則 {@code client_A_...db.enc} 會被誤判為不同帳套）
     */
    private void assertClientIdCompatible(Path contentFile, Path nameFile, Path targetDbFile) {
        String backupClientId = readClientIdFromDbFile(contentFile);
        String targetClientId = readClientIdFromDbFile(targetDbFile);

        if (backupClientId != null && targetClientId != null && !backupClientId.equalsIgnoreCase(targetClientId)) {
            throw new BusinessException(String.format("帳套身分不符：無法將客戶 [%s] 的備份還原至目標帳套 [%s]，防止跨客戶資料污染！", backupClientId, targetClientId));
        }

        String targetBase = DbManager.extractClientIdFromPath(targetDbFile.toString());
        String backupBase = DbManager.extractClientIdFromPath(stripEncryptedSuffix(nameFile).toString());
        if (targetBase != null && backupBase != null && targetBase.startsWith("client_") && backupBase.startsWith("client_")) {
            if (!targetBase.equalsIgnoreCase(backupBase)) {
                throw new BusinessException(String.format("帳套身分不符：無法將 [%s] 的備份還原至目標帳套 [%s]，防止跨客戶資料污染！", backupBase, targetBase));
            }
        }
    }

    /** 加密備份檔名去 {@code .enc} 後綴（僅供檔名 client_id 比對用，不更動原檔）。 */
    private static Path stripEncryptedSuffix(Path file) {
        String name = file.getFileName().toString();
        if (name.endsWith(".db.enc")) {
            return file.resolveSibling(name.substring(0, name.length() - ".enc".length()));
        }
        return file;
    }

    // ---------- AP 批：附件／簽名圖檔納入備份（ZIP bundle） ----------

    /** AP 批備份 bundle 格式識別（manifest.json 的 format 欄位）。 */
    public static final String BUNDLE_FORMAT = "ZIP_BUNDLE_V1";
    private static final String BUNDLE_DB_ENTRY = "database.db";
    private static final String BUNDLE_MANIFEST_ENTRY = "manifest.json";
    private static final long BUNDLE_MAX_TOTAL_BYTES = 2L * 1024 * 1024 * 1024;
    private static final int BUNDLE_MAX_ENTRIES = 100_000;

    /** DB 中一筆引用外部圖檔的紀錄（附件或簽名圖檔，未銷毀者）。 */
    private record BundleFileRef(String kind, long recordId, String storedPath,
                                 String dbSha256, String hmac, String keyVersion,
                                 long voucherId, String docNo, String docDate,
                                 String uploadedBy, String username, int version,
                                 String contentType) {}

    /**
     * manifest.json 中一筆圖檔項目（相對路徑＋SHA-256＋大小）。
     * integrity 為打包當下完整性宣告：OK／MISSING（檔案遺失，
     * 無 ZIP 項目）／SHA_MISMATCH（檔案雜湊與 DB 紀錄不符）／
     * HMAC_MISMATCH／KEY_MISSING。備份如實保存現況並明示異常
     * （銷毀前備份不得因待銷毀項目已遺失／竄改而中止），還原時
     * 驗證宣告與 DB／HMAC 現況一致，未宣告之不一致拒絕還原。
     */
    private record BundleEntry(String kind, long recordId, String zipPath,
                               String storedPath, String sha256, long size,
                               boolean hmacVerified, String integrity,
                               String dbSha256) {
        boolean present() {
            return !"MISSING".equals(integrity);
        }
        boolean integrityOk() {
            return "OK".equals(integrity);
        }
    }

    /**
     * 解密後備份的展開結果：bundled=true 為 AP 批 ZIP bundle
     * （dbFile 為展開目錄內的 database.db，entries 為圖檔清單）；
     * bundled=false 為舊格式純 DB（dbFile 即解密暫存檔本身）。
     */
    private record UnpackedBackup(Path dbFile, Path extractDir, boolean bundled,
                                  List<BundleEntry> entries) {
        static UnpackedBackup legacy(Path dbFile) {
            return new UnpackedBackup(dbFile, null, false, List.of());
        }
        void cleanup() {
            if (extractDir != null) {
                deleteTreeQuietly(extractDir);
            }
        }
    }

    /** 還原安裝圖檔前被覆寫檔案的暫存副本（stashCopy 為 null 表示原不存在）。 */
    private record StashedFile(Path target, Path stashCopy) {}

    private static java.util.Set<String> tableColumns(Connection conn, String table)
            throws SQLException {
        java.util.Set<String> cols = new java.util.HashSet<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                cols.add(rs.getString("name").toLowerCase(Locale.ROOT));
            }
        }
        return cols;
    }

    /**
     * 讀取 DB 引用之未銷毀附件／簽名圖檔清單（AP 批）。附件含
     * ACTIVE／VOID（檔案保留者），DESTROYED 排除；簽名圖檔排除
     * destroyed_at 已標記者。舊庫缺表／缺欄時以空值相容（HMAC
     * 欄位缺失視為 legacy 無簽章）。
     */
    private List<BundleFileRef> loadBundleRefs(Connection conn) throws SQLException {
        List<BundleFileRef> refs = new ArrayList<>();
        if (tableExists(conn, "voucher_attachments")) {
            java.util.Set<String> cols = tableColumns(conn, "voucher_attachments");
            String sql = "SELECT id, voucher_id, stored_path"
                    + (cols.contains("sha256_hex") ? ", sha256_hex" : ", NULL AS sha256_hex")
                    + (cols.contains("digital_signature")
                            ? ", digital_signature" : ", NULL AS digital_signature")
                    + (cols.contains("key_version")
                            ? ", COALESCE(key_version,'v1') AS key_version" : ", 'v1' AS key_version")
                    + (cols.contains("doc_no") ? ", doc_no" : ", NULL AS doc_no")
                    + (cols.contains("doc_date") ? ", doc_date" : ", NULL AS doc_date")
                    + (cols.contains("uploaded_by") ? ", uploaded_by" : ", NULL AS uploaded_by")
                    + " FROM voucher_attachments"
                    + (cols.contains("status") ? " WHERE COALESCE(status,'ACTIVE') <> 'DESTROYED'" : "")
                    + " ORDER BY id";
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    refs.add(new BundleFileRef("ATTACHMENT", rs.getLong("id"),
                            rs.getString("stored_path"), rs.getString("sha256_hex"),
                            rs.getString("digital_signature"), rs.getString("key_version"),
                            rs.getLong("voucher_id"), rs.getString("doc_no"),
                            rs.getString("doc_date"), rs.getString("uploaded_by"),
                            null, 0, null));
                }
            }
        }
        if (tableExists(conn, "user_signatures")) {
            java.util.Set<String> cols = tableColumns(conn, "user_signatures");
            String sql = "SELECT id, username, version, stored_path, sha256_hex,"
                    + " hmac_signature, COALESCE(key_version,'v1') AS key_version, content_type"
                    + " FROM user_signatures"
                    + (cols.contains("destroyed_at") ? " WHERE destroyed_at IS NULL" : "")
                    + " ORDER BY id";
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    refs.add(new BundleFileRef("SIGNATURE", rs.getLong("id"),
                            rs.getString("stored_path"), rs.getString("sha256_hex"),
                            rs.getString("hmac_signature"), rs.getString("key_version"),
                            0, null, null, null, rs.getString("username"),
                            rs.getInt("version"), rs.getString("content_type")));
                }
            }
        }
        return refs;
    }

    /** 正規化並驗證 stored_path：須為 attachments/ 下的相對路徑，拒絕穿越。 */
    private static String validateStoredPath(String storedPath) throws IOException {
        if (storedPath == null || storedPath.isBlank()) {
            throw new IOException("備份 bundle 圖檔 stored_path 為空，拒絕處理");
        }
        String norm = storedPath.trim().replace('\\', '/');
        if (norm.startsWith("/") || norm.contains(":") || norm.indexOf('\0') >= 0) {
            throw new IOException("備份 bundle 圖檔 stored_path 不合法: " + storedPath);
        }
        String[] segments = norm.split("/");
        if (segments.length < 2 || !"attachments".equals(segments[0])) {
            throw new IOException("備份 bundle 圖檔 stored_path 不在 attachments/ 下: " + storedPath);
        }
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                throw new IOException("備份 bundle 圖檔 stored_path 含非法片段: " + storedPath);
            }
        }
        return norm;
    }

    /**
     * ZIP 內路徑：附件沿用 stored_path（attachments/...）；簽名圖檔
     * 由 attachments/<帳套>/signatures/<使用者>/<檔> 對映為
     * signatures/<帳套>/<使用者>/<檔>（AP 批格式：attachments/ 與
     * signatures/ 分列）。還原落點一律以 manifest 的 storedPath 為準。
     */
    private static String bundleZipPath(String kind, String storedPath) {
        if ("SIGNATURE".equals(kind)) {
            String rest = storedPath.substring("attachments/".length());
            int idx = rest.indexOf("/signatures/");
            if (idx >= 0) {
                return "signatures/" + rest.substring(0, idx) + "/"
                        + rest.substring(idx + "/signatures/".length());
            }
            return "signatures/" + rest;
        }
        return storedPath;
    }

    /** stored_path 對應的本機落點（attachments 根目錄內，符號連結檢查）。 */
    private static Path resolveStoredTarget(String storedPath) throws IOException {
        Path root = AttachmentService.getAttachmentsRoot();
        Path target = Paths.get(storedPath).toAbsolutePath().normalize();
        if (!target.startsWith(root) || target.equals(root)) {
            throw new IOException("備份 bundle 圖檔落點超出 attachments/ 範圍: " + storedPath);
        }
        try {
            com.ledger.config.TenantPathResolver.assertNoSymlinkOrJunction(target, root);
        } catch (RuntimeException e) {
            throw new IOException("備份 bundle 圖檔路徑不安全: " + storedPath
                    + "（" + e.getMessage() + "）", e);
        }
        return target;
    }

    /**
     * 驗證一筆圖檔的 HMAC（既有驗證路徑：附件 signPayload、簽名
     * hmacFor，共用外部 keystore 與金鑰版本）。無簽章（legacy）
     * 回傳 false 表示未驗證但不拒絕；有簽章但金鑰遺失或不符即
     * 拋 IOException 拒絕（fail-closed）。
     */
    private static boolean verifyRefHmac(BundleFileRef ref, String actualSha256)
            throws IOException {
        if (ref.hmac() == null || ref.hmac().isBlank()) {
            return false;
        }
        String hexKey = AttachmentService.getHmacKeyForVersion(ref.keyVersion());
        if (hexKey == null) {
            throw new IOException("備份 bundle 圖檔 HMAC 金鑰版本 " + ref.keyVersion()
                    + " 不存在於外部 keystore，無法驗證（" + ref.kind()
                    + " id=" + ref.recordId() + "），拒絕處理");
        }
        String actual;
        try {
            if ("SIGNATURE".equals(ref.kind())) {
                actual = SignatureImageService.hmacFor(hexKey, ref.keyVersion(),
                        ref.username(), ref.version(), actualSha256, ref.contentType());
            } else {
                actual = AttachmentService.signPayload(hexKey, ref.keyVersion(),
                        ref.voucherId(), ref.docNo(), ref.docDate(), actualSha256,
                        ref.uploadedBy());
            }
        } catch (Exception e) {
            throw new IOException("備份 bundle 圖檔 HMAC 計算失敗（" + ref.kind()
                    + " id=" + ref.recordId() + "）: " + e.getMessage(), e);
        }
        if (!MessageDigest.isEqual(ref.hmac().getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8))) {
            throw new IOException("備份 bundle 圖檔 HMAC 不符（" + ref.kind()
                    + " id=" + ref.recordId() + "，檔案或紀錄可能遭竄改），拒絕處理");
        }
        return true;
    }

    /**
     * 打包 ZIP bundle（AP 批）：database.db（VACUUM 快照）＋
     * manifest.json（每檔相對路徑／SHA-256／大小／integrity 宣告）
     * ＋attachments/＋signatures/。打包逐檔驗證存在、SHA-256 與
     * DB 紀錄、HMAC，異常（遺失／雜湊不符／HMAC 不符／金鑰遺失）
     * 如實寫入 manifest integrity 宣告而不中止備份——銷毀前備份
     * 正是為遺失／竄改項目銷毀前留存，不得被其阻擋；還原／演練
     * 驗證宣告一致性並明示異常筆數，異常狀態還原後仍由附件／
     * 簽名驗證功能呈現 MISMATCH／FILE_MISSING，不假裝完好。
     */
    private List<BundleEntry> buildBundle(Path snapshotDb, Path bundleZip) throws IOException {
        List<BundleFileRef> refs;
        try (Connection conn = DbManager.openAuxiliaryLease(
                snapshotDb.toAbsolutePath().toString(), DbManager.LeaseKind.BACKUP)) {
            refs = loadBundleRefs(conn);
        } catch (SQLException e) {
            throw new IOException("讀取備份快照附件／簽名清單失敗，中止備份: "
                    + e.getMessage(), e);
        }
        List<BundleEntry> entries = new ArrayList<>();
        java.util.Set<String> seenStored = new java.util.HashSet<>();
        java.util.Set<String> seenZip = new java.util.HashSet<>();
        for (BundleFileRef ref : refs) {
            String stored = validateStoredPath(ref.storedPath());
            if (!seenStored.add(stored)) {
                throw new IOException("備份 bundle 圖檔 stored_path 重複，中止備份: " + stored);
            }
            String zipPath = bundleZipPath(ref.kind(), stored);
            if (!seenZip.add(zipPath)) {
                throw new IOException("備份 bundle 圖檔 ZIP 路徑重複，中止備份: " + zipPath);
            }
            Path source = resolveStoredTarget(stored);
            String dbSha = ref.dbSha256() == null ? "" : ref.dbSha256().toLowerCase(Locale.ROOT);
            if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
                entries.add(new BundleEntry(ref.kind(), ref.recordId(), zipPath, stored,
                        dbSha, 0L, false, "MISSING", dbSha));
                continue;
            }
            String sha = computeSha256Hex(source);
            String integrity = "OK";
            boolean hmacVerified = false;
            if (!dbSha.isBlank() && !dbSha.equalsIgnoreCase(sha)) {
                integrity = "SHA_MISMATCH";
            } else {
                try {
                    hmacVerified = verifyRefHmac(ref, sha);
                } catch (IOException e) {
                    integrity = e.getMessage() != null
                            && e.getMessage().contains("不存在於外部 keystore")
                            ? "KEY_MISSING" : "HMAC_MISMATCH";
                }
            }
            entries.add(new BundleEntry(ref.kind(), ref.recordId(), zipPath, stored,
                    sha, Files.size(source), hmacVerified, integrity, dbSha));
        }
        String dbSha = computeSha256Hex(snapshotDb);
        long dbSize = Files.size(snapshotDb);
        String manifest = buildManifestJson(dbSha, dbSize, entries);
        try (OutputStream raw = Files.newOutputStream(bundleZip);
             java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(raw)) {
            zip.putNextEntry(new java.util.zip.ZipEntry(BUNDLE_DB_ENTRY));
            Files.copy(snapshotDb, zip);
            zip.closeEntry();
            for (BundleEntry entry : entries) {
                if (!entry.present()) {
                    continue;
                }
                zip.putNextEntry(new java.util.zip.ZipEntry(entry.zipPath()));
                Files.copy(resolveStoredTarget(entry.storedPath()), zip);
                zip.closeEntry();
            }
            zip.putNextEntry(new java.util.zip.ZipEntry(BUNDLE_MANIFEST_ENTRY));
            zip.write(manifest.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        hardenBestEffort(bundleZip, false);
        return entries;
    }

    private static String jsonEscape(String value) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    private static String buildManifestJson(String dbSha, long dbSize,
                                            List<BundleEntry> entries) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"format\": \"").append(BUNDLE_FORMAT).append("\",\n");
        sb.append("  \"createdAt\": \"")
                .append(LocalDateTime.now().format(
                        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
                .append("\",\n");
        sb.append("  \"database\": {\"zipPath\": \"").append(BUNDLE_DB_ENTRY)
                .append("\", \"sha256\": \"").append(dbSha)
                .append("\", \"size\": ").append(dbSize).append("},\n");
        sb.append("  \"files\": [");
        for (int i = 0; i < entries.size(); i++) {
            BundleEntry e = entries.get(i);
            if (i > 0) {
                sb.append(",");
            }
            sb.append("\n    {\"kind\": \"").append(e.kind())
                    .append("\", \"recordId\": ").append(e.recordId())
                    .append(", \"zipPath\": \"").append(jsonEscape(e.zipPath()))
                    .append("\", \"storedPath\": \"").append(jsonEscape(e.storedPath()))
                    .append("\", \"sha256\": \"").append(e.sha256())
                    .append("\", \"size\": ").append(e.size())
                    .append(", \"hmacVerified\": ").append(e.hmacVerified())
                    .append(", \"integrity\": \"").append(e.integrity())
                    .append("\", \"dbSha256\": \"").append(e.dbSha256())
                    .append("\"}");
        }
        sb.append(entries.isEmpty() ? "]\n}\n" : "\n  ]\n}\n");
        return sb.toString();
    }

    /** 解密後內容是否為 ZIP bundle（PK\\x03\\x04）；否則為舊格式純 DB。 */
    private static boolean isZipBundle(Path plainFile) {
        try (InputStream in = Files.newInputStream(plainFile)) {
            byte[] magic = in.readNBytes(4);
            return magic.length == 4 && magic[0] == 'P' && magic[1] == 'K'
                    && magic[2] == 3 && magic[3] == 4;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 展開並驗證備份內容（AP 批）：舊格式純 DB 直接回傳；ZIP
     * bundle 展開至擁有者權限暫存目錄，驗證 manifest 雜湊／大小、
     * ZIP 項目與 manifest 完全對應（無多餘／缺漏／重複）、
     * storedPath 合法且 zipPath 對映一致，並與展開 DB 的附件／
     * 簽名紀錄逐筆對照（集合一致、DB SHA-256 相符、HMAC 相符）。
     * 任一不一致拋 IOException 拒絕還原／演練記 FAIL。
     */
    private UnpackedBackup unpackBackup(Path plainFile) throws IOException {
        if (!isZipBundle(plainFile)) {
            return UnpackedBackup.legacy(plainFile);
        }
        Path extractDir = Files.createTempDirectory("ledger_backup_bundle_");
        hardenBestEffort(extractDir, true);
        try {
            Map<String, String> extractedSha = new java.util.LinkedHashMap<>();
            Map<String, Long> extractedSize = new java.util.LinkedHashMap<>();
            long totalBytes = 0;
            int entryCount = 0;
            try (InputStream raw = Files.newInputStream(plainFile);
                 java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(raw)) {
                java.util.zip.ZipEntry entry;
                byte[] buffer = new byte[8192];
                while ((entry = zip.getNextEntry()) != null) {
                    entryCount++;
                    if (entryCount > BUNDLE_MAX_ENTRIES) {
                        throw new IOException("備份 bundle 項目數超過上限，拒絕處理");
                    }
                    String name = entry.getName().replace('\\', '/');
                    if (entry.isDirectory()) {
                        continue;
                    }
                    if (name.startsWith("/") || name.contains(":")
                            || name.indexOf('\0') >= 0
                            || !(name.equals(BUNDLE_DB_ENTRY)
                                    || name.equals(BUNDLE_MANIFEST_ENTRY)
                                    || name.startsWith("attachments/")
                                    || name.startsWith("signatures/"))) {
                        throw new IOException("備份 bundle 含非法項目路徑: " + name);
                    }
                    for (String seg : name.split("/")) {
                        if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                            throw new IOException("備份 bundle 項目路徑含非法片段: " + name);
                        }
                    }
                    if (extractedSha.containsKey(name)) {
                        throw new IOException("備份 bundle 項目重複: " + name);
                    }
                    Path dest = extractDir.resolve(name).normalize();
                    if (!dest.startsWith(extractDir)) {
                        throw new IOException("備份 bundle 項目路徑穿越: " + name);
                    }
                    Files.createDirectories(dest.getParent());
                    MessageDigest md;
                    try {
                        md = MessageDigest.getInstance("SHA-256");
                    } catch (NoSuchAlgorithmException e) {
                        throw new IOException("SHA-256 不可用: " + e.getMessage(), e);
                    }
                    long size = 0;
                    try (OutputStream out = Files.newOutputStream(dest)) {
                        int read;
                        while ((read = zip.read(buffer)) >= 0) {
                            size += read;
                            totalBytes += read;
                            if (totalBytes > BUNDLE_MAX_TOTAL_BYTES) {
                                throw new IOException("備份 bundle 展開總量超過上限，拒絕處理");
                            }
                            md.update(buffer, 0, read);
                            out.write(buffer, 0, read);
                        }
                    }
                    hardenBestEffort(dest, false);
                    extractedSha.put(name, HexFormat.of().formatHex(md.digest()));
                    extractedSize.put(name, size);
                }
            }
            Path manifestFile = extractDir.resolve(BUNDLE_MANIFEST_ENTRY);
            if (!Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("備份 bundle 缺少 manifest.json，拒絕處理");
            }
            Object parsed = new MiniJsonParser(
                    Files.readString(manifestFile, StandardCharsets.UTF_8)).parse();
            if (!(parsed instanceof Map<?, ?> manifest)) {
                throw new IOException("備份 bundle manifest 格式無效，拒絕處理");
            }
            if (!BUNDLE_FORMAT.equals(manifest.get("format"))) {
                throw new IOException("備份 bundle manifest format 不符: "
                        + manifest.get("format") + "，拒絕處理");
            }
            if (!(manifest.get("database") instanceof Map<?, ?> dbMeta)
                    || !BUNDLE_DB_ENTRY.equals(dbMeta.get("zipPath"))
                    || !(dbMeta.get("sha256") instanceof String dbSha)
                    || !(dbMeta.get("size") instanceof Number dbSize)) {
                throw new IOException("備份 bundle manifest database 欄位無效，拒絕處理");
            }
            if (!dbSha.equalsIgnoreCase(extractedSha.getOrDefault(BUNDLE_DB_ENTRY, ""))
                    || dbSize.longValue() != extractedSize.getOrDefault(BUNDLE_DB_ENTRY, -1L)) {
                throw new IOException("備份 bundle database.db 雜湊／大小與 manifest 不符，拒絕處理");
            }
            if (!(manifest.get("files") instanceof List<?> fileList)) {
                throw new IOException("備份 bundle manifest files 欄位無效，拒絕處理");
            }
            List<BundleEntry> entries = new ArrayList<>();
            java.util.Set<String> manifestZipPaths = new java.util.HashSet<>();
            java.util.Set<String> manifestStored = new java.util.HashSet<>();
            for (Object item : fileList) {
                if (!(item instanceof Map<?, ?> f)
                        || !(f.get("kind") instanceof String kind)
                        || !(f.get("recordId") instanceof Number recordId)
                        || !(f.get("zipPath") instanceof String zipPath)
                        || !(f.get("storedPath") instanceof String storedPath)
                        || !(f.get("sha256") instanceof String sha)
                        || !(f.get("size") instanceof Number size)) {
                    throw new IOException("備份 bundle manifest 檔案項目欄位無效，拒絕處理");
                }
                if (!"ATTACHMENT".equals(kind) && !"SIGNATURE".equals(kind)) {
                    throw new IOException("備份 bundle manifest 檔案 kind 無效: " + kind);
                }
                String stored = validateStoredPath(storedPath);
                if (!bundleZipPath(kind, stored).equals(zipPath)) {
                    throw new IOException("備份 bundle manifest zipPath 與 storedPath 對映不符: "
                            + zipPath + " / " + stored);
                }
                if (!manifestZipPaths.add(zipPath) || !manifestStored.add(stored)) {
                    throw new IOException("備份 bundle manifest 檔案項目重複: " + stored);
                }
                String integrity = f.get("integrity") instanceof String ig ? ig : "OK";
                if (!java.util.Set.of("OK", "MISSING", "SHA_MISMATCH",
                        "HMAC_MISMATCH", "KEY_MISSING").contains(integrity)) {
                    throw new IOException("備份 bundle manifest integrity 值無效: " + integrity);
                }
                String entryDbSha = f.get("dbSha256") instanceof String ds
                        ? ds.toLowerCase(Locale.ROOT) : "";
                if ("MISSING".equals(integrity)) {
                    if (extractedSha.containsKey(zipPath) || size.longValue() != 0L) {
                        throw new IOException("備份 bundle manifest 宣告遺失但 ZIP 含該項目（"
                                + kind + " id=" + recordId.longValue() + "），拒絕處理");
                    }
                } else if (!sha.equalsIgnoreCase(extractedSha.getOrDefault(zipPath, ""))
                        || size.longValue() != extractedSize.getOrDefault(zipPath, -1L)) {
                    throw new IOException("備份 bundle 圖檔雜湊／大小與 manifest 不符（"
                            + kind + " id=" + recordId.longValue() + "）: " + stored
                            + "，拒絕處理");
                }
                boolean hmacVerified = Boolean.TRUE.equals(f.get("hmacVerified"));
                entries.add(new BundleEntry(kind, recordId.longValue(), zipPath, stored,
                        sha.toLowerCase(Locale.ROOT), size.longValue(), hmacVerified,
                        integrity, entryDbSha));
            }
            java.util.Set<String> expectedZip = new java.util.HashSet<>();
            for (BundleEntry e : entries) {
                if (e.present()) {
                    expectedZip.add(e.zipPath());
                }
            }
            expectedZip.add(BUNDLE_DB_ENTRY);
            expectedZip.add(BUNDLE_MANIFEST_ENTRY);
            if (!expectedZip.equals(extractedSha.keySet())) {
                throw new IOException("備份 bundle ZIP 項目與 manifest 不完全對應"
                        + "（多餘或缺漏項目），拒絕處理");
            }
            // 與展開 DB 的附件／簽名紀錄逐筆對照＋HMAC 驗證。
            Path dbFile = extractDir.resolve(BUNDLE_DB_ENTRY);
            List<BundleFileRef> refs;
            try (Connection conn = DbManager.openAuxiliaryLease(
                    dbFile.toAbsolutePath().toString(), DbManager.LeaseKind.BACKUP)) {
                refs = loadBundleRefs(conn);
            } catch (SQLException e) {
                throw new IOException("讀取備份 bundle 資料庫附件／簽名清單失敗，拒絕處理: "
                        + e.getMessage(), e);
            }
            Map<String, BundleEntry> byKey = new java.util.HashMap<>();
            for (BundleEntry e : entries) {
                byKey.put(e.kind() + ":" + e.recordId(), e);
            }
            if (refs.size() != entries.size()) {
                throw new IOException("備份 bundle 圖檔清單與資料庫紀錄筆數不符（manifest "
                        + entries.size() + " 筆、DB " + refs.size() + " 筆），拒絕處理");
            }
            for (BundleFileRef ref : refs) {
                BundleEntry e = byKey.get(ref.kind() + ":" + ref.recordId());
                String stored = validateStoredPath(ref.storedPath());
                if (e == null || !e.storedPath().equals(stored)) {
                    throw new IOException("備份 bundle 圖檔與資料庫紀錄不對應（"
                            + ref.kind() + " id=" + ref.recordId() + "），拒絕處理");
                }
                String refDbSha = ref.dbSha256() == null
                        ? "" : ref.dbSha256().toLowerCase(Locale.ROOT);
                if (!e.dbSha256().isEmpty() && !e.dbSha256().equals(refDbSha)) {
                    throw new IOException("備份 bundle manifest dbSha256 與資料庫紀錄不符（"
                            + ref.kind() + " id=" + ref.recordId() + "），拒絕處理");
                }
                switch (e.integrity()) {
                    case "OK" -> {
                        if (!refDbSha.isEmpty() && !refDbSha.equalsIgnoreCase(e.sha256())) {
                            throw new IOException("備份 bundle 圖檔 SHA-256 與資料庫紀錄不符（"
                                    + ref.kind() + " id=" + ref.recordId() + "），拒絕處理");
                        }
                        verifyRefHmac(ref, e.sha256());
                    }
                    case "MISSING" -> {
                        // 打包當下檔案遺失之宣告：無檔案可驗，DB 紀錄
                        // 雜湊已於上方對照 manifest dbSha256。
                    }
                    case "SHA_MISMATCH" -> {
                        if (refDbSha.isEmpty() || refDbSha.equalsIgnoreCase(e.sha256())) {
                            throw new IOException("備份 bundle manifest SHA_MISMATCH 宣告與"
                                    + "資料庫紀錄不一致（" + ref.kind() + " id="
                                    + ref.recordId() + "），拒絕處理");
                        }
                    }
                    case "HMAC_MISMATCH", "KEY_MISSING" -> {
                        if (!refDbSha.isEmpty() && !refDbSha.equalsIgnoreCase(e.sha256())) {
                            throw new IOException("備份 bundle 圖檔 SHA-256 與資料庫紀錄不符（"
                                    + ref.kind() + " id=" + ref.recordId() + "），拒絕處理");
                        }
                        boolean verified;
                        try {
                            verified = verifyRefHmac(ref, e.sha256());
                        } catch (IOException expected) {
                            verified = false;
                            // 宣告與現況一致（HMAC 確實不符／金鑰遺失），放行如實還原。
                            break;
                        }
                        if (verified || ref.hmac() == null || ref.hmac().isBlank()) {
                            throw new IOException("備份 bundle manifest " + e.integrity()
                                    + " 宣告與 HMAC 現況不一致（" + ref.kind() + " id="
                                    + ref.recordId() + "），拒絕處理");
                        }
                    }
                    default -> throw new IOException(
                            "備份 bundle manifest integrity 值無效: " + e.integrity());
                }
            }
            return new UnpackedBackup(dbFile, extractDir, true, List.copyOf(entries));
        } catch (IOException | RuntimeException e) {
            deleteTreeQuietly(extractDir);
            throw e;
        }
    }

    /**
     * 還原安裝 bundle 圖檔至 storedPath 落點（AP 批）：安裝前把
     * 既有同名檔暫存至 stashDir，供還原失敗時回復；逐檔以暫存
     * 檔寫入後原子搬移並驗證雜湊。bundle 外的既有檔案不刪除
     * （還原不清除未知檔案，見文件）。
     */
    private List<StashedFile> installBundleFiles(UnpackedBackup unpacked, Path stashDir)
            throws IOException {
        List<StashedFile> stashed = new ArrayList<>();
        if (!unpacked.bundled()) {
            return stashed;
        }
        Files.createDirectories(stashDir);
        hardenBestEffort(stashDir, true);
        int index = 0;
        for (BundleEntry entry : unpacked.entries()) {
            if (!entry.present()) {
                // 打包當下已遺失：不安裝、不刪除落點既有檔案（還原
                // 不清除未知檔案），異常已於 manifest／審計明示。
                continue;
            }
            Path target = resolveStoredTarget(entry.storedPath());
            Path stashCopy = null;
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                        || Files.isSymbolicLink(target)) {
                    throw new IOException("還原圖檔落點已存在且非一般檔案，拒絕覆寫: "
                            + entry.storedPath());
                }
                stashCopy = stashDir.resolve("stash_" + (index++));
                Files.copy(target, stashCopy, StandardCopyOption.REPLACE_EXISTING);
                hardenBestEffort(stashCopy, false);
            }
            stashed.add(new StashedFile(target, stashCopy));
            Files.createDirectories(target.getParent());
            // 目錄建立後再驗一次符號連結（防建立期間被換置）。
            resolveStoredTarget(entry.storedPath());
            Path extracted = unpacked.extractDir().resolve(entry.zipPath()).normalize();
            Path tmpSibling = target.resolveSibling(
                    target.getFileName() + ".restore-tmp-" + System.nanoTime());
            Files.copy(extracted, tmpSibling, StandardCopyOption.REPLACE_EXISTING);
            hardenBestEffort(tmpSibling, false);
            if (!entry.sha256().equalsIgnoreCase(computeSha256Hex(tmpSibling))) {
                secureDeleteQuietly(tmpSibling);
                throw new IOException("還原圖檔寫入後雜湊不符: " + entry.storedPath());
            }
            Files.move(tmpSibling, target, StandardCopyOption.REPLACE_EXISTING);
            if (!entry.sha256().equalsIgnoreCase(computeSha256Hex(target))) {
                throw new IOException("還原圖檔落地後雜湊不符: " + entry.storedPath());
            }
        }
        return stashed;
    }

    /** 還原失敗時回復被覆寫的圖檔（原不存在者刪除還原寫入檔）。 */
    private void rollbackBundleFiles(List<StashedFile> stashed) {
        for (int i = stashed.size() - 1; i >= 0; i--) {
            StashedFile s = stashed.get(i);
            try {
                if (s.stashCopy() == null) {
                    secureDeleteQuietly(s.target());
                } else if (Files.exists(s.stashCopy(), LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectories(s.target().getParent());
                    Files.copy(s.stashCopy(), s.target(),
                            StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception e) {
                LOG.warning("還原失敗回復圖檔失敗: " + s.target() + " - " + e.getMessage());
            }
        }
    }

    /** 遞迴覆寫刪除暫存目錄（bundle 展開／stash 明文不留殘留）。 */
    private static void deleteTreeQuietly(Path dir) {
        if (dir == null || !Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    deleteDirQuietly(p);
                } else {
                    secureDeleteQuietly(p);
                }
            });
        } catch (IOException e) {
            LOG.warning("暫存目錄清理失敗: " + dir + " - " + e.getMessage());
        }
    }

    /** 最小 JSON 解析器（僅供 manifest.json；物件／陣列／字串／數字／布林／null）。 */
    private static final class MiniJsonParser {
        private final String text;
        private int pos;

        MiniJsonParser(String text) {
            this.text = text == null ? "" : text;
        }

        Object parse() throws IOException {
            Object value = parseValue();
            skipWs();
            if (pos != text.length()) {
                throw new IOException("manifest JSON 尾端有多餘內容");
            }
            return value;
        }

        private void skipWs() {
            while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) {
                pos++;
            }
        }

        private Object parseValue() throws IOException {
            skipWs();
            if (pos >= text.length()) {
                throw new IOException("manifest JSON 不完整");
            }
            char c = text.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> parseLiteral("true", Boolean.TRUE);
                case 'f' -> parseLiteral("false", Boolean.FALSE);
                case 'n' -> parseLiteral("null", null);
                default -> parseNumber();
            };
        }

        private Object parseLiteral(String literal, Object value) throws IOException {
            if (!text.startsWith(literal, pos)) {
                throw new IOException("manifest JSON 字面值無效");
            }
            pos += literal.length();
            return value;
        }

        private Map<String, Object> parseObject() throws IOException {
            Map<String, Object> map = new java.util.LinkedHashMap<>();
            pos++;
            skipWs();
            if (pos < text.length() && text.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                String key = parseString();
                skipWs();
                if (pos >= text.length() || text.charAt(pos) != ':') {
                    throw new IOException("manifest JSON 物件缺少冒號");
                }
                pos++;
                map.put(key, parseValue());
                skipWs();
                if (pos < text.length() && text.charAt(pos) == ',') {
                    pos++;
                    continue;
                }
                if (pos < text.length() && text.charAt(pos) == '}') {
                    pos++;
                    return map;
                }
                throw new IOException("manifest JSON 物件格式無效");
            }
        }

        private List<Object> parseArray() throws IOException {
            List<Object> list = new ArrayList<>();
            pos++;
            skipWs();
            if (pos < text.length() && text.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWs();
                if (pos < text.length() && text.charAt(pos) == ',') {
                    pos++;
                    continue;
                }
                if (pos < text.length() && text.charAt(pos) == ']') {
                    pos++;
                    return list;
                }
                throw new IOException("manifest JSON 陣列格式無效");
            }
        }

        private String parseString() throws IOException {
            if (pos >= text.length() || text.charAt(pos) != '"') {
                throw new IOException("manifest JSON 字串格式無效");
            }
            pos++;
            StringBuilder sb = new StringBuilder();
            while (pos < text.length()) {
                char c = text.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= text.length()) {
                        break;
                    }
                    char esc = text.charAt(pos++);
                    switch (esc) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > text.length()) {
                                throw new IOException("manifest JSON unicode 跳脫不完整");
                            }
                            sb.append((char) Integer.parseInt(
                                    text.substring(pos, pos + 4), 16));
                            pos += 4;
                        }
                        default -> throw new IOException("manifest JSON 跳脫字元無效: " + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IOException("manifest JSON 字串未結束");
        }

        private Number parseNumber() throws IOException {
            int start = pos;
            while (pos < text.length()
                    && "-+0123456789.eE".indexOf(text.charAt(pos)) >= 0) {
                pos++;
            }
            if (start == pos) {
                throw new IOException("manifest JSON 數字格式無效");
            }
            String raw = text.substring(start, pos);
            try {
                return Long.parseLong(raw);
            } catch (NumberFormatException e) {
                try {
                    return Double.parseDouble(raw);
                } catch (NumberFormatException e2) {
                    throw new IOException("manifest JSON 數字格式無效: " + raw);
                }
            }
        }
    }

    // ---------- 加密／解密 ----------

    /** 是否為加密備份（檔頭 magic {@code ENC1}）；無 magic 者視為未加密明文舊備份。 */
    public static boolean isEncryptedBackup(Path file) {
        if (file == null || !Files.exists(file)) {
            return false;
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] magic = in.readNBytes(FILE_MAGIC_BYTES.length);
            return magic.length == FILE_MAGIC_BYTES.length && Arrays.equals(magic, FILE_MAGIC_BYTES);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 加密檔格式：{@code ENC1}（4B）｜金鑰版本長度（1B）｜金鑰版本 UTF-8｜
     * IV（12B）｜AES-256-GCM 密文（含 128 位元驗證標籤）。
     */
    private void encryptFile(Path plainFile, Path target, VersionedKey vk) throws IOException {
        byte[] iv = new byte[GCM_IV_BYTES];
        new SecureRandom().nextBytes(iv);
        final Cipher cipher;
        try {
            cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(vk.keyBytes(), "AES"),
                    new GCMParameterSpec(GCM_TAG_BITS, iv));
        } catch (Exception e) {
            throw new IOException("初始化備份加密失敗: " + e.getMessage(), e);
        }
        byte[] verBytes = vk.version().getBytes(StandardCharsets.UTF_8);
        if (verBytes.length > 255) {
            throw new IOException("備份金鑰版本過長");
        }
        try (InputStream in = Files.newInputStream(plainFile);
             OutputStream rawOut = Files.newOutputStream(target)) {
            rawOut.write(FILE_MAGIC_BYTES);
            rawOut.write(verBytes.length);
            rawOut.write(verBytes);
            rawOut.write(iv);
            try (CipherOutputStream cos = new CipherOutputStream(rawOut, cipher)) {
                in.transferTo(cos);
            }
        }
    }

    /** 解密備份到暫存檔（GCM 驗證標籤不符即失敗；呼叫端負責刪除暫存檔）。 */
    private Path decryptBackupToTemp(Path backupFile) throws IOException {
        Path temp = Files.createTempFile("ledger_backup_decrypt_", ".db");
        hardenBestEffort(temp, false);
        try (InputStream in = Files.newInputStream(backupFile)) {
            byte[] magic = in.readNBytes(FILE_MAGIC_BYTES.length);
            if (magic.length != FILE_MAGIC_BYTES.length || !Arrays.equals(magic, FILE_MAGIC_BYTES)) {
                throw new IOException("備份檔不是加密格式（缺少 ENC1 檔頭）");
            }
            int verLen = in.read();
            if (verLen <= 0) {
                throw new IOException("加密備份檔頭毀損（金鑰版本長度無效）");
            }
            byte[] verBytes = in.readNBytes(verLen);
            if (verBytes.length != verLen) {
                throw new IOException("加密備份檔頭毀損（金鑰版本不完整）");
            }
            String version = new String(verBytes, StandardCharsets.UTF_8);
            byte[] iv = in.readNBytes(GCM_IV_BYTES);
            if (iv.length != GCM_IV_BYTES) {
                throw new IOException("加密備份檔頭毀損（IV 不完整）");
            }
            byte[] key;
            try {
                key = getBackupKeyForVersion(version);
            } catch (SecurityException se) {
                throw se;
            } catch (RuntimeException e) {
                throw new IOException("讀取備份金鑰失敗: " + e.getMessage(), e);
            }
            if (key == null) {
                throw new IOException("找不到備份金鑰版本 " + version + "，無法解密（金鑰庫可能已更換或遺失）");
            }
            final Cipher cipher;
            try {
                cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                        new GCMParameterSpec(GCM_TAG_BITS, iv));
            } catch (Exception e) {
                throw new IOException("初始化備份解密失敗: " + e.getMessage(), e);
            }
            try (CipherInputStream cis = new CipherInputStream(in, cipher);
                 OutputStream out = Files.newOutputStream(temp)) {
                cis.transferTo(out);
            } catch (IOException e) {
                throw new IOException("備份解密失敗（金鑰不符或檔案已竄改）: " + e.getMessage(), e);
            }
        } catch (IOException e) {
            secureDeleteQuietly(temp);
            throw e;
        }
        return temp;
    }

    // ---------- 外部 keystore（模式同 AttachmentService，獨立金鑰域） ----------

    private record VersionedKey(String version, byte[] keyBytes) {}

    /** 目前啟用中的備份金鑰版本（供稽核與文件確認）。 */
    public static String getCurrentBackupKeyVersion() {
        synchronized (KEYSTORE_LOCK) {
            Properties props = loadOrInitKeystore(getKeystorePath());
            return props.getProperty("active_version", "v1");
        }
    }

    /**
     * 備份金鑰輪替（F3，CHECKER-only＋稽核）：產生新版資料加密金鑰
     * （DEK）並設為啟用版本，之後的新備份以新版 DEK 加密（檔頭記錄
     * 版本）；舊版 DEK 保留於外部 keystore，舊備份仍可還原。
     *
     * <p>架構說明：本系統備份檔實際加密金鑰為版本化 DEK（以 KEK 包裝
     * 存於外部 keystore，KEK 由 DPAPI／PBKDF2 保護）。輪替 DEK 直接
     * 更換新備份的實際加密金鑰材料；僅重新包裝（換 KEK）不會改變
     * 備份檔金鑰，且 keystore 與 KEK 儲存為兩個檔案、無法原子替換，
     * 中途崩潰可能使全部備份無法解密，故採 DEK 版本輪替（設計披露
     * 見 docs/backup-security-note.md）。</p>
     *
     * @return 新啟用金鑰版本
     */
    public String rotateBackupKey(String operator) {
        String normOp = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOp, OperatorRole.CHECKER);
        String oldVersion;
        String newVersion;
        synchronized (KEYSTORE_LOCK) {
            Path ksPath = getKeystorePath();
            Properties props = loadOrInitKeystore(ksPath);
            oldVersion = props.getProperty("active_version", "v1");
            int next = 1;
            for (String name : props.stringPropertyNames()) {
                if (name.startsWith("backup_key.v")) {
                    try {
                        next = Math.max(next,
                                Integer.parseInt(name.substring("backup_key.v".length())) + 1);
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            newVersion = "v" + next;
            props.setProperty("backup_key." + newVersion,
                    encryptDekHex(ksPath, generateRandomDek()));
            props.setProperty("history." + newVersion, LocalDateTime.now()
                    + "|rotate|from=" + oldVersion + "|operator=" + normOp
                    + "|mode=" + getLastProtectionModeName());
            props.setProperty("active_version", newVersion);
            saveKeystore(ksPath, props);
        }
        auditBestEffort("BACKUP_KEY_ROTATED", "database", null, normOp,
                "active_version=" + oldVersion, "active_version=" + newVersion
                        + "（舊版金鑰保留，舊備份仍可還原）");
        return newVersion;
    }

    /** 目前外部備份金鑰儲存檔路徑（可供稽核確認未與資料庫或備份目錄共置）。 */
    public static Path getExternalBackupKeystorePath() {
        return getKeystorePath();
    }

    public static void clearInMemoryKeyCacheForTest() {
        KEK_CACHE.clear();
    }

    public static void setForcePermissionFailureForTest(boolean force) {
        forcePermissionFailureForTest = force;
    }

    private static VersionedKey getActiveBackupKey() {
        synchronized (KEYSTORE_LOCK) {
            Path ksPath = getKeystorePath();
            Properties props = loadOrInitKeystore(ksPath);
            String ver = props.getProperty("active_version", "v1");
            String storedVal = props.getProperty("backup_key." + ver);
            if (storedVal == null || storedVal.isBlank()) {
                byte[] dek = generateRandomDek();
                props.setProperty("backup_key." + ver, encryptDekHex(ksPath, dek));
                saveKeystore(ksPath, props);
                return new VersionedKey(ver, dek);
            }
            return new VersionedKey(ver, decryptDekHex(ksPath, storedVal));
        }
    }

    private static byte[] getBackupKeyForVersion(String version) {
        String ver = (version == null || version.isBlank()) ? "v1" : version.trim();
        synchronized (KEYSTORE_LOCK) {
            Path ksPath = getKeystorePath();
            if (!Files.exists(ksPath, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            Properties props = loadKeystoreOnly(ksPath);
            String val = props.getProperty("backup_key." + ver);
            if (val == null || val.isBlank()) {
                return null;
            }
            return decryptDekHex(ksPath, val.trim());
        }
    }

    private static Path getKeystorePath() {
        String configured = System.getProperty(KEYSTORE_SYS_PROP);
        Path candidate;
        if (configured != null && !configured.isBlank()) {
            candidate = Paths.get(configured.trim()).toAbsolutePath().normalize();
        } else {
            String home = System.getProperty("user.home", ".");
            candidate = Paths.get(home, ".ledger_security", "backup_keys.properties")
                    .toAbsolutePath().normalize();
        }
        Path dataDir = Paths.get("data").toAbsolutePath().normalize();
        Path backupDir = Paths.get("backup").toAbsolutePath().normalize();
        Path attachDir = Paths.get("attachments").toAbsolutePath().normalize();
        if (candidate.startsWith(dataDir) || candidate.startsWith(backupDir) || candidate.startsWith(attachDir)) {
            throw new SecurityException("備份金鑰儲存位置禁止與資料庫（data/）、備份目錄（backup/）或附件目錄（attachments/）共置: " + candidate);
        }
        AttachmentService.verifyKeystorePathSafety(candidate);
        return candidate;
    }

    private static byte[] generateRandomDek() {
        byte[] dek = new byte[32];
        new SecureRandom().nextBytes(dek);
        return dek;
    }

    private static Properties loadOrInitKeystore(Path ksPath) {
        AttachmentService.verifyKeystorePathSafety(ksPath);
        Properties props = Files.exists(ksPath, LinkOption.NOFOLLOW_LINKS)
                ? loadKeystoreOnly(ksPath)
                : new Properties();
        boolean dirty = false;
        if (!props.containsKey("active_version") || !props.containsKey("backup_key." + props.getProperty("active_version"))) {
            String ver = props.getProperty("active_version", "v1");
            props.setProperty("active_version", ver);
            props.setProperty("backup_key." + ver, encryptDekHex(ksPath, generateRandomDek()));
            props.setProperty("history." + ver, LocalDateTime.now() + "|init|mode=" + getLastProtectionModeName());
            dirty = true;
        }
        // 舊版明文 hex 金鑰升級為 ENCv1 密文（與 AttachmentService 相同升級規則）。
        for (String name : props.stringPropertyNames()) {
            if (name.startsWith("backup_key.")) {
                String v = props.getProperty(name);
                if (v != null && !v.startsWith(ENC_PREFIX)) {
                    props.setProperty(name, encryptDekHex(ksPath, HexFormat.of().parseHex(v.trim())));
                    dirty = true;
                }
            }
        }
        if (dirty) {
            saveKeystore(ksPath, props);
        }
        return props;
    }

    private static String getLastProtectionModeName() {
        return lastProtectionMode == null ? "UNKNOWN" : lastProtectionMode;
    }

    private static Properties loadKeystoreOnly(Path ksPath) {
        AttachmentService.verifyKeystorePathSafety(ksPath);
        Properties props = new Properties();
        try {
            Path expectedReal = ksPath.toRealPath(LinkOption.NOFOLLOW_LINKS);
            try (InputStream in = Files.newInputStream(ksPath, LinkOption.NOFOLLOW_LINKS)) {
                props.load(in);
            }
            Path afterReal = ksPath.toRealPath(LinkOption.NOFOLLOW_LINKS);
            if (!expectedReal.equals(afterReal)) {
                throw new SecurityException("偵測到備份金鑰檔於讀取期間遭到替換（TOCTOU）: " + ksPath);
            }
        } catch (SecurityException se) {
            throw se;
        } catch (IOException e) {
            throw new BusinessException("讀取外部備份金鑰儲存失敗: " + e.getMessage(), e);
        }
        return props;
    }

    private static void saveKeystore(Path ksPath, Properties props) {
        AttachmentService.verifyKeystorePathSafety(ksPath);
        try {
            Path parent = ksPath.getParent();
            if (parent != null && !Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(parent);
                hardenFilePermissions(parent, true);
            }
            AttachmentService.verifyKeystorePathSafety(ksPath);
            Path tmp = ksPath.resolveSibling(ksPath.getFileName().toString() + ".tmp");
            if (Files.isSymbolicLink(tmp)) {
                throw new SecurityException("安全異常：備份金鑰暫存檔不得為符號連結");
            }
            try {
                try (OutputStream out = Files.newOutputStream(tmp)) {
                    props.store(out, "JAVA-FINAL External Encrypted Backup Keystore (DO NOT STORE IN SQLITE)");
                }
                hardenFilePermissions(tmp, false);
                AttachmentService.verifyKeystorePathSafety(ksPath);
                Files.move(tmp, ksPath, StandardCopyOption.REPLACE_EXISTING);
                hardenFilePermissions(ksPath, false);
                AttachmentService.verifyKeystorePathSafety(ksPath);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (SecurityException se) {
            throw se;
        } catch (IOException e) {
            throw new BusinessException("寫入外部備份金鑰儲存失敗: " + e.getMessage(), e);
        }
    }

    private static byte[] getOrCreateKek(Path ksPath) {
        try {
            Path parent = ksPath.getParent();
            if (parent == null) {
                throw new SecurityException("無效的備份金鑰父目錄");
            }
            if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(parent);
                hardenFilePermissions(parent, true);
            }
            AttachmentService.verifyKeystorePathSafety(ksPath);
            Path realParent = parent.toRealPath(LinkOption.NOFOLLOW_LINKS);
            byte[] cached = KEK_CACHE.get(realParent);
            if (cached != null) {
                return cached;
            }
            Path kekFile = realParent.resolve(".backup_kek_store.bin");
            verifyNoSymlink(kekFile);

            boolean forceFallback = Boolean.getBoolean(FORCE_FALLBACK_PROP);
            boolean isWindows = System.getProperty("os.name", "").toLowerCase().contains("win");

            if (Files.exists(kekFile, LinkOption.NOFOLLOW_LINKS)) {
                String content = Files.readString(kekFile, StandardCharsets.UTF_8).trim();
                byte[] kek;
                if (content.startsWith("DPAPI:")) {
                    kek = unprotectWithWindowsDpapi(content.substring("DPAPI:".length()));
                    lastProtectionMode = "WINDOWS_DPAPI_AES256_GCM";
                } else if (content.startsWith("PBKDF2")) {
                    kek = deriveFallbackKek(realParent, false);
                    lastProtectionMode = "FALLBACK_PBKDF2_AES256_GCM_OS_ACL";
                } else {
                    throw new SecurityException("無法識別的備份主金鑰儲存格式");
                }
                KEK_CACHE.put(realParent, kek);
                return kek;
            }

            if (isWindows && !forceFallback) {
                try {
                    byte[] rawKek = new byte[32];
                    new SecureRandom().nextBytes(rawKek);
                    String dpapiBlob = protectWithWindowsDpapi(rawKek);
                    Files.writeString(kekFile, "DPAPI:" + dpapiBlob, StandardCharsets.UTF_8);
                    hardenFilePermissions(kekFile, false);
                    lastProtectionMode = "WINDOWS_DPAPI_AES256_GCM";
                    KEK_CACHE.put(realParent, rawKek);
                    return rawKek;
                } catch (Exception dpapiErr) {
                    LOG.warning("Windows DPAPI 保護暫時無法使用，改採安全降級模式 PBKDF2+OS-ACL: " + dpapiErr.getMessage());
                }
            }

            byte[] fallbackKek = deriveFallbackKek(realParent, true);
            Files.writeString(kekFile, "PBKDF2", StandardCharsets.UTF_8);
            hardenFilePermissions(kekFile, false);
            lastProtectionMode = "FALLBACK_PBKDF2_AES256_GCM_OS_ACL";
            KEK_CACHE.put(realParent, fallbackKek);
            return fallbackKek;
        } catch (SecurityException se) {
            throw se;
        } catch (Exception e) {
            throw new SecurityException("備份主金鑰準備失敗: " + e.getMessage(), e);
        }
    }

    private static byte[] deriveFallbackKek(Path realParent, boolean createSaltIfMissing) throws Exception {
        Path saltFile = realParent.resolve(".backup_kek_salt.bin");
        verifyNoSymlink(saltFile);
        byte[] salt;
        if (Files.exists(saltFile, LinkOption.NOFOLLOW_LINKS)) {
            salt = Files.readAllBytes(saltFile);
        } else if (createSaltIfMissing) {
            salt = new byte[32];
            new SecureRandom().nextBytes(salt);
            Files.write(saltFile, salt);
            hardenFilePermissions(saltFile, false);
        } else {
            throw new SecurityException("缺少降級模式金鑰鹽值檔: " + saltFile);
        }
        String material = System.getProperty("user.name", "ledger") + "|" + realParent.toString();
        PBEKeySpec spec = new PBEKeySpec(material.toCharArray(), salt, 120_000, 256);
        SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        return skf.generateSecret(spec).getEncoded();
    }

    private static String protectWithWindowsDpapi(byte[] rawKek) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(
                "powershell", "-NoProfile", "-NonInteractive", "-Command",
                "Add-Type -AssemblyName System.Security; "
                + "$b=[Convert]::FromBase64String($env:LEDGER_KEK_PLAIN); "
                + "$p=[System.Security.Cryptography.ProtectedData]::Protect($b,$null,[System.Security.Cryptography.DataProtectionScope]::CurrentUser); "
                + "[Convert]::ToBase64String($p)");
        pb.environment().put("LEDGER_KEK_PLAIN", Base64.getEncoder().encodeToString(rawKek));
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        int code = p.waitFor();
        if (code != 0 || out.isEmpty()) {
            throw new IOException("PowerShell DPAPI Protect failed (exit=" + code + "): " + out);
        }
        String[] lines = out.split("\\R");
        return lines[lines.length - 1].trim();
    }

    private static byte[] unprotectWithWindowsDpapi(String dpapiBase64) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(
                "powershell", "-NoProfile", "-NonInteractive", "-Command",
                "Add-Type -AssemblyName System.Security; "
                + "$p=[Convert]::FromBase64String($env:LEDGER_KEK_BLOB); "
                + "$b=[System.Security.Cryptography.ProtectedData]::Unprotect($p,$null,[System.Security.Cryptography.DataProtectionScope]::CurrentUser); "
                + "[Convert]::ToBase64String($b)");
        pb.environment().put("LEDGER_KEK_BLOB", dpapiBase64.trim());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        int code = p.waitFor();
        if (code != 0 || out.isEmpty()) {
            throw new IOException("PowerShell DPAPI Unprotect failed (exit=" + code + "): " + out);
        }
        String[] lines = out.split("\\R");
        return Base64.getDecoder().decode(lines[lines.length - 1].trim());
    }

    private static String encryptDekHex(Path ksPath, byte[] dek) {
        try {
            byte[] kek = getOrCreateKek(ksPath);
            byte[] iv = new byte[12];
            new SecureRandom().nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(kek, "AES"), new GCMParameterSpec(128, iv));
            byte[] ct = cipher.doFinal(dek);
            return ENC_PREFIX + HexFormat.of().formatHex(iv) + ":" + HexFormat.of().formatHex(ct);
        } catch (Exception e) {
            throw new BusinessException("加密備份金鑰失敗: " + e.getMessage(), e);
        }
    }

    private static byte[] decryptDekHex(Path ksPath, String storedValue) {
        if (!storedValue.startsWith(ENC_PREFIX)) {
            return HexFormat.of().parseHex(storedValue); // 相容舊版明文 hex（升級時會改寫為密文）
        }
        try {
            String rest = storedValue.substring(ENC_PREFIX.length());
            int sep = rest.indexOf(':');
            if (sep <= 0) {
                throw new SecurityException("已毀損的加密備份金鑰格式");
            }
            byte[] iv = HexFormat.of().parseHex(rest.substring(0, sep));
            byte[] ct = HexFormat.of().parseHex(rest.substring(sep + 1));
            byte[] kek = getOrCreateKek(ksPath);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(kek, "AES"), new GCMParameterSpec(128, iv));
            return cipher.doFinal(ct);
        } catch (SecurityException se) {
            throw se;
        } catch (Exception e) {
            throw new SecurityException("解密外部備份金鑰失敗: " + e.getMessage(), e);
        }
    }

    private static void verifyNoSymlink(Path p) throws IOException {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(p)) {
            throw new SecurityException("安全異常：備份金鑰路徑不得為符號連結: " + p);
        }
        BasicFileAttributes attrs = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink() || attrs.isOther()) {
            throw new SecurityException("安全異常：備份金鑰路徑偵測到符號連結或 Windows Junction/Reparse Point: " + p);
        }
        Path rFollow = p.toRealPath();
        Path rNoFollow = p.toRealPath(LinkOption.NOFOLLOW_LINKS);
        if (!rFollow.equals(rNoFollow)) {
            throw new SecurityException("安全異常：備份金鑰實體路徑不一致: " + p);
        }
    }

    private static void hardenFilePermissions(Path path, boolean isDir) {
        if (forcePermissionFailureForTest) {
            throw new SecurityException("模擬作業系統檔案權限設定失敗，拒絕略過安全保護: " + path);
        }
        try {
            var posix = Files.getFileAttributeView(path, java.nio.file.attribute.PosixFileAttributeView.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (posix != null) {
                Set<PosixFilePermission> perms = isDir
                        ? EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)
                        : EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
                Files.setPosixFilePermissions(path, perms);
                if (!AttachmentService.verifyKeystoreOsPermissions(path)) {
                    throw new SecurityException("POSIX 權限驗證未通過: " + path);
                }
                return;
            }
            AclFileAttributeView aclView = Files.getFileAttributeView(path, AclFileAttributeView.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (aclView != null) {
                UserPrincipal owner = aclView.getOwner();
                AclEntry entry = AclEntry.newBuilder()
                        .setType(AclEntryType.ALLOW)
                        .setPrincipal(owner)
                        .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                        .build();
                aclView.setAcl(java.util.List.of(entry));
                if (!AttachmentService.verifyKeystoreOsPermissions(path)) {
                    throw new SecurityException("Windows ACL 權限驗證未通過: " + path);
                }
                return;
            }
            throw new SecurityException("系統不支援 POSIX 或 Windows ACL 權限控管，無法確保金鑰安全: " + path);
        } catch (SecurityException se) {
            throw se;
        } catch (Exception e) {
            throw new SecurityException("設定備份金鑰安全權限失敗，禁止靜默略過: " + e.getMessage(), e);
        }
    }

    // ---------- 明文暫存檔強化（F5） ----------

    /** 盡力限制為擁有者讀寫（POSIX 0600／0700 或 Windows 擁有者 ACL）；失敗僅記錄，不中斷備份。 */
    static void hardenBestEffort(Path path, boolean isDir) {
        try {
            hardenFilePermissions(path, isDir);
        } catch (RuntimeException e) {
            LOG.warning("明文暫存權限強化失敗（繼續執行）: " + path + " - " + e.getMessage());
        }
    }

    /**
     * 覆寫後刪除：以零覆寫全檔並強制寫回（fsync）後刪除。
     * 注意：SSD 磨損均衡與檔案系統日誌使覆寫不保證物理抹除，
     * 此為降低殘留可讀性的措施，非絕對保證（見文件）。
     */
    static void secureDelete(Path path) throws IOException {
        if (path == null || !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        long size = Files.size(path);
        if (size > 0) {
            byte[] zeros = new byte[8192];
            try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(
                    path, java.nio.file.StandardOpenOption.WRITE)) {
                long written = 0;
                while (written < size) {
                    int chunk = (int) Math.min(zeros.length, size - written);
                    ch.write(java.nio.ByteBuffer.wrap(zeros, 0, chunk), written);
                    written += chunk;
                }
                ch.force(true);
            }
        }
        Files.deleteIfExists(path);
    }

    static void secureDeleteQuietly(Path path) {
        try {
            secureDelete(path);
        } catch (IOException e) {
            LOG.warning("明文暫存覆寫刪除失敗: " + path + " - " + e.getMessage());
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
            }
        }
    }

    private static void deleteDirQuietly(Path dir) {
        try {
            Files.deleteIfExists(dir);
        } catch (IOException ignored) {
        }
    }

    // ---------- 既有工具 ----------

    private void auditBestEffort(String action, String target, Long recordId, String operator,
                                 String oldData, String newData) {
        try (Connection conn = DbManager.get()) {
            auditDao.log(conn, action, target, recordId, operator, oldData, newData);
        } catch (Exception ignored) {
        }
    }

    public String readClientIdFromDbFile(Path dbFile) {
        if (dbFile == null || !Files.exists(dbFile)) {
            return null;
        }
        // 輔助租賃記帳（H2，kind=BACKUP，豁免逾時回收）：不遷移、不改動
        // 目標檔；不存在檔案已於上方守衛回傳 null，入口亦拒絕建檔。
        // 上限已滿／路徑邊界（系統庫、租戶庫根目錄）拒絕時落入下方
        // catch，退回檔名推導（既有失敗語意不變）。
        try (Connection conn = DbManager.openAuxiliaryLease(
                     dbFile.toAbsolutePath().toString(), DbManager.LeaseKind.BACKUP);
             Statement st = conn.createStatement()) {
            st.execute("PRAGMA busy_timeout = 2000;");
            try (ResultSet rs = st.executeQuery("SELECT count(*) FROM sqlite_master WHERE type='table' AND name='system_meta'")) {
                if (!rs.next() || rs.getInt(1) == 0) {
                    return DbManager.extractClientIdFromPath(dbFile.toString());
                }
            }
            try (ResultSet rs = st.executeQuery("SELECT meta_value FROM system_meta WHERE meta_key = 'client_id'")) {
                if (rs.next()) {
                    String val = rs.getString(1);
                    if (val != null && !val.trim().isEmpty()) {
                        return val.trim();
                    }
                }
            }
        } catch (SQLException ignored) {
        }
        return DbManager.extractClientIdFromPath(dbFile.toString());
    }
}
