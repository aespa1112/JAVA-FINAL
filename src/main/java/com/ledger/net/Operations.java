package com.ledger.net;

import com.ledger.config.DbManager;
import com.ledger.config.TenantSecurityService;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.FinancialStatementItem;
import com.ledger.model.OperatorRole;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.AccountService;
import com.ledger.service.AttachmentService;
import com.ledger.service.AuthService;
import com.ledger.service.BackupService;
import com.ledger.service.CitOfficialExportService;
import com.ledger.service.ClosingService;
import com.ledger.service.DestructionExecutionService;
import com.ledger.service.FixedAssetService;
import com.ledger.service.ReportNoteService;
import com.ledger.service.ReportService;
import com.ledger.service.SignatureImageService;
import com.ledger.service.TaxExportAssemblyService;
import com.ledger.service.TaxExportService;
import com.ledger.service.Vat401TetUExportService;
import com.ledger.service.VoucherService;
import com.ledger.service.WithholdingOfficialExportService;
import com.ledger.service.YearEndClosingService;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 寫入類操作與檔案分塊傳輸接通（Batch AL，設計 §3.4／§3.5）。
 * 全部經既有 service 層執行，職責分離由 service 強制、操作者身分取自
 * session（不信任前端傳入名稱）；金額一律 long minor units。
 *
 * <p>檔案上傳：FILE_BEGIN（目標、檔名、總長、SHA-256）→ FILE_CHUNK×n
 * （序號＋資料，單塊 ≤256 KiB）→ FILE_END；伺服器驗總長與雜湊後才落地
 * 並交 AttachmentService／SignatureImageService（HMAC 只在伺服器計算）。
 * 下載：伺服器先驗證（readAttachment）再以 MSG_FILE_CHUNK 串流回傳，
 * 最終 MSG_RESPONSE 帶總長與 SHA-256 供工作站核對。</p>
 *
 * <p>過帳警告流程：必要附件 WARN／逾期期限觸發而無例外理由時，
 * 首次回警告（MSG_WARNING），工作站確認重送後以確認理由過帳並寫審計
 * （例外理由欄位有值時用該值）。</p>
 */
public final class Operations {

    // 操作欄位（200 起）
    public static final int F_VOUCHER_ID = 200;
    public static final int F_VOUCHER_NO = 201;
    public static final int F_DATE = 202;
    public static final int F_SUMMARY = 203;
    public static final int F_ENTRY = 204; // 重複字串 accountId|debitMinor|creditMinor|memo
    public static final int F_STATUS_FILTER = 205;
    public static final int F_REASON = 206;
    public static final int F_YEAR = 207;
    public static final int F_MONTH = 208;
    public static final int F_VOUCHER_LINE = 209; // 重複字串 id|no|date|summary|status|preparer
    public static final int F_FILE_NAME = 210;
    public static final int F_TOTAL_LEN = 211;
    public static final int F_SHA256 = 212;
    public static final int F_UPLOAD_ID = 213;
    public static final int F_CHUNK_SEQ = 214;
    public static final int F_CHUNK_DATA = 215;
    public static final int F_TARGET = 216; // "attachment:<voucherId>" 或 "signature"
    public static final int F_ATTACHMENT_ID = 217;
    public static final int F_ATTACHMENT_LINE = 218; // id|fileName|size
    public static final int F_RESULT_PATH = 219;
    // 長尾操作欄位（AO 批，220 起）
    public static final int F_KIND = 220;          // string：報表／稅務匯出種類
    public static final int F_START_DATE = 221;    // string yyyy-MM-dd
    public static final int F_END_DATE = 222;      // string yyyy-MM-dd（BS 為截止日）
    public static final int F_LINE = 223;          // 重複字串：通用結果列（| 分隔，依操作定義）
    public static final int F_ACCOUNT_ID = 224;    // long：GL 科目 id
    public static final int F_GUI = 225;           // string：統一編號
    public static final int F_COMPANY = 226;       // string：公司／扣繳單位名稱
    public static final int F_PERIOD = 227;        // long：401 雙月期別 1-6
    public static final int F_SUPPLEMENT = 228;    // string：人工補充輸入（個資不存 DB/log）
    public static final int F_ROWS_TEXT = 229;     // string：扣繳多行輸入（個資不存 DB/log）
    public static final int F_AMOUNT_MINOR = 230;  // long minor：通用金額（CIT 調整項以 F_LINE 帶三值亦可，見下）
    public static final int F_NOTE_TYPE = 231;     // string
    public static final int F_TITLE = 232;         // string
    public static final int F_CONTENT = 233;       // string
    public static final int F_ASSET_CODE = 234;    // string
    public static final int F_ASSET_NAME = 235;    // string
    public static final int F_ASSET_ACCOUNT = 236; // string 科目代號
    public static final int F_COST_MINOR = 237;    // long minor
    public static final int F_SALVAGE_MINOR = 238; // long minor
    public static final int F_LIFE_MONTHS = 239;   // long
    public static final int F_ACCUM_ACCOUNT = 240; // string 累計折舊科目代號
    public static final int F_EXPENSE_ACCOUNT = 241; // string 折舊費用科目代號
    public static final int F_PAYMENT_ACCOUNT = 242; // string 支付／價金科目代號
    public static final int F_METHOD = 243;        // string 折舊方法代號
    public static final int F_PROCEEDS_MINOR = 244; // long minor
    public static final int F_ENABLED = 245;       // bool
    public static final int F_BATCH_ID = 246;      // string 銷毀批次
    public static final int F_TENANT_LOCAL_ID = 247; // string 本地租戶識別
    public static final int F_NOTE = 248;          // string 備註
    public static final int F_FILE_COUNT = 249;    // long：串流檔案數（CIT_OFFICIAL 多檔）
    public static final int F_FILE_LINE = 250;     // 重複字串 fileName|totalLen|sha256
    // 客戶伺服器後台欄位（AZ 批，251 起；值皆為狀態呈現，不含密碼／token）
    public static final int F_BIND_ADDRESS = 251;  // string 綁定位址
    public static final int F_PORT = 252;          // long 綁定埠
    public static final int F_STARTED_AT = 253;    // string 啟動時間 ISO-8601
    public static final int F_FINGERPRINT = 254;   // string 伺服器憑證指紋
    public static final int F_SESSION_COUNT = 255; // long 目前連線 session 數
    public static final int F_DB_NAME = 256;       // string 帳套檔名（不回完整路徑）
    public static final int F_CONFIGURED = 257;    // bool 系統連結是否已設定
    public static final int F_LAST_AT = 258;       // string 最近心跳／備份時間
    public static final int F_LAST_ERROR = 259;    // string 最近錯誤摘要（無個資）
    // 離線寬限狀態（BA 批，260 起；GraceTracker 接入連線流程後台呈現）
    public static final int F_GRACE_STATE = 260;   // string ONLINE/DISABLED/GRACE/EXPIRED/NOT_CONFIGURED
    public static final int F_GRACE_LAST_SUCCESS_AT = 261; // string 上次 ACTIVE 心跳成功 ISO-8601
    public static final int F_GRACE_EXPIRES_AT = 262;      // string 寬限到期 ISO-8601

    private static final int CHUNK_BYTES = 256 * 1024;
    private static final long MAX_UPLOAD_BYTES = 10L * 1024 * 1024;

    private final CustomerServer server;
    private final VoucherService voucherService = new VoucherService();
    private final AccountService accountService = new AccountService();
    private final AttachmentService attachmentService = new AttachmentService();
    private final SignatureImageService signatureService = new SignatureImageService();
    private final ClosingService closingService = new ClosingService();
    private final YearEndClosingService yearEndService = new YearEndClosingService();
    private final BackupService backupService = new BackupService();
    private final VoucherDao voucherDao = new VoucherDao();
    // AO 批長尾操作 service（全部既有 service，職責分離由 service 強制）
    private final ReportService reportService = new ReportService();
    private final ReportNoteService noteService = new ReportNoteService();
    private final FixedAssetService assetService = new FixedAssetService();
    private final AuthService authService = new AuthService();
    private final DestructionExecutionService destructionService = new DestructionExecutionService();
    private final TaxExportAssemblyService taxAssembly = new TaxExportAssemblyService();
    private final TaxExportService taxExport = new TaxExportService();
    private final Vat401TetUExportService vatTetU = new Vat401TetUExportService();
    private final WithholdingOfficialExportService whOfficial = new WithholdingOfficialExportService();
    private final CitOfficialExportService citOfficial = new CitOfficialExportService();
    private final Map<String, Upload> uploads = new ConcurrentHashMap<>();

    /** 上傳暫存 TTL（Batch AS 健檢 P2）：預設 30 分鐘，逾時於寫入前／存取時清理。 */
    static Duration uploadTtl() {
        return Duration.ofMillis(Long.getLong("ledger.upload.ttlMillis", 30L * 60 * 1000));
    }

    private static final class Upload {
        final String owner;
        final String target;
        final String fileName; // 已淨化（見 sanitizeUploadFileName）
        final long totalLen;
        final String sha256;
        final Instant createdAt = Instant.now();
        // Batch AS（健檢 P1）：以序號 TreeMap 記錄，驗重複／連續，亂序到達可組裝
        final TreeMap<Long, byte[]> chunks = new TreeMap<>();
        long received;

        Upload(String owner, String target, String fileName, long totalLen, String sha256) {
            this.owner = owner;
            this.target = target;
            this.fileName = fileName;
            this.totalLen = totalLen;
            this.sha256 = sha256;
        }
    }

    public Operations(CustomerServer server) {
        this.server = server;
        register();
    }

    private void register() {
        server.registerHandler(Protocol.MSG_VOUCHER_CREATE_DRAFT, (s, req, confirmed, rid) -> {
            Voucher v = voucherService.createDraft(
                    req.getString(F_DATE), req.getString(F_SUMMARY), s.username(), parseEntries(req));
            return voucherPayload(v);
        });
        server.registerHandler(Protocol.MSG_VOUCHER_UPDATE_DRAFT, (s, req, confirmed, rid) -> {
            voucherService.updateDraft(req.getLongOr(F_VOUCHER_ID, -1),
                    req.getString(F_DATE), req.getString(F_SUMMARY), s.username(), parseEntries(req));
            return Payload.create();
        });
        server.registerHandler(Protocol.MSG_VOUCHER_VOID_DRAFT, (s, req, confirmed, rid) -> {
            voucherService.voidDraft(req.getLongOr(F_VOUCHER_ID, -1),
                    req.getString(F_REASON), s.username());
            return Payload.create();
        });
        server.registerHandler(Protocol.MSG_VOUCHER_DELETE_DRAFT, (s, req, confirmed, rid) -> {
            voucherService.deleteDraft(req.getLongOr(F_VOUCHER_ID, -1), s.username());
            return Payload.create();
        });
        server.registerHandler(Protocol.MSG_VOUCHER_POST, (s, req, confirmed, rid) -> {
            long id = req.getLongOr(F_VOUCHER_ID, -1);
            String reason = req.getString(F_REASON);
            try {
                voucherService.post(id, s.username(),
                        confirmed && (reason == null || reason.isBlank())
                                ? "工作站警告確認（遠端）" : reason);
            } catch (BusinessException e) {
                if (!confirmed && isWarningTrigger(e)) {
                    throw new CustomerServer.WarningRequired(Protocol.ERR_BUSINESS, e.getMessage());
                }
                throw e;
            }
            return Payload.create();
        });
        server.registerHandler(Protocol.MSG_VOUCHER_REVERSE, (s, req, confirmed, rid) -> {
            Voucher v = voucherService.reverse(req.getLongOr(F_VOUCHER_ID, -1),
                    req.getString(F_REASON), s.username());
            return voucherPayload(v);
        });
        server.registerHandler(Protocol.MSG_VOUCHER_LIST, (s, req, confirmed, rid) -> {
            Payload out = Payload.create();
            try (var conn = DbManager.get()) {
                for (Voucher v : voucherDao.findAll(conn, req.getString(F_STATUS_FILTER),
                        null, null, null)) {
                    out.putString(F_VOUCHER_LINE, v.id() + "|" + v.voucherNo() + "|"
                            + v.voucherDate() + "|" + v.summary() + "|" + v.status()
                            + "|" + v.preparer());
                }
            }
            return out;
        });
        server.registerHandler(Protocol.MSG_VOUCHER_GET, (s, req, confirmed, rid) -> {
            long id = req.getLongOr(F_VOUCHER_ID, -1);
            try (var conn = DbManager.get()) {
                Voucher v = voucherDao.findById(conn, id)
                        .orElseThrow(() -> new BusinessException("找不到傳票: " + id));
                Payload out = voucherPayload(v);
                for (VoucherEntry e : voucherDao.findEntriesByVoucherId(conn, id)) {
                    out.putString(F_ENTRY, e.accountId() + "|" + e.debitMinor()
                            + "|" + e.creditMinor() + "|" + (e.memo() == null ? "" : e.memo()));
                }
                return out;
            }
        });
        server.registerHandler(Protocol.MSG_PERIOD_CLOSE, (s, req, confirmed, rid) -> {
            closingService.closePeriod((int) req.getLongOr(F_YEAR, 0),
                    (int) req.getLongOr(F_MONTH, 0), s.username());
            return Payload.create();
        });
        server.registerHandler(Protocol.MSG_PERIOD_REOPEN, (s, req, confirmed, rid) -> {
            closingService.reopenPeriod((int) req.getLongOr(F_YEAR, 0),
                    (int) req.getLongOr(F_MONTH, 0), s.username(), req.getString(F_REASON));
            return Payload.create();
        });
        server.registerHandler(Protocol.MSG_YEAR_END_DRAFT, (s, req, confirmed, rid) -> {
            long id = yearEndService.createYearEndDraft((int) req.getLongOr(F_YEAR, 0), s.username());
            return Payload.create().putLong(F_VOUCHER_ID, id);
        });
        server.registerHandler(Protocol.MSG_BACKUP_TRIGGER, (s, req, confirmed, rid) -> {
            String dbPath = server.dbPath();
            if (dbPath == null) throw new BusinessException("伺服器未設定帳套路徑，無法備份");
            Path out = backupService.backup(Path.of(dbPath), Path.of("data", "backups"), s.username());
            return Payload.create().putString(F_RESULT_PATH, out.getFileName().toString());
        });
        server.registerHandler(Protocol.MSG_ACCOUNT_CREATE, (s, req, confirmed, rid) -> {
            var a = accountService.createAccount(
                    req.getString(CustomerServer.F_ACCOUNT_CODE),
                    req.getString(CustomerServer.F_ACCOUNT_NAME),
                    req.getString(CustomerServer.F_ACCOUNT_TYPE),
                    req.getString(CustomerServer.F_ACCOUNT_SIDE), null, s.username());
            return Payload.create().putString(CustomerServer.F_ACCOUNT_CODE, a.code());
        });
        server.registerHandler(Protocol.MSG_COMPANY_NAME, (s, req, confirmed, rid) -> {
            String name = req.getString(Protocol.F_DISPLAY_NAME);
            if (name != null) voucherService.setCompanyName(name, s.username());
            return Payload.create().putString(Protocol.F_DISPLAY_NAME, voucherService.getCompanyName());
        });
        registerFileTransfer();
        registerLongTail();
        registerCustomerAdmin();
    }

    /**
     * 客戶伺服器後台操作（Batch AZ，436-438）：ADMIN／CHECKER 唯讀，
     * 伺服器強制（MAKER／AUDITOR 拒絕）。僅回狀態呈現資訊，不回傳
     * 密碼、session token、節點 token 或完整檔案路徑；寫入類管理
     * （強制登出、使用者、租戶授權、觸發備份）沿用既有操作與其
     * 角色強制，後台不直連 DB 繞過職責分離。
     */
    private void registerCustomerAdmin() {
        server.registerHandler(Protocol.MSG_SERVER_INFO, (s, req, confirmed, rid) -> {
            requireAdminOrCheckerSession(s);
            Payload out = Payload.create()
                    .putLong(F_PORT, server.boundPort())
                    .putLong(F_SESSION_COUNT, server.sessionCount())
                    .putLong(Protocol.F_VERSION_MAJOR, Protocol.VERSION_MAJOR)
                    .putLong(Protocol.F_VERSION_MINOR, Protocol.VERSION_MINOR);
            if (server.boundAddress() != null) {
                out.putString(F_BIND_ADDRESS, server.boundAddress().getHostAddress());
            }
            if (server.startedAt() != null) {
                out.putString(F_STARTED_AT, server.startedAt().toString());
            }
            if (server.certFingerprint() != null) {
                out.putString(F_FINGERPRINT, server.certFingerprint());
            }
            if (server.dbPath() != null) {
                Path db = Path.of(server.dbPath());
                out.putString(F_DB_NAME, db.getFileName() == null
                        ? server.dbPath() : db.getFileName().toString());
            }
            return out;
        });
        server.registerHandler(Protocol.MSG_BACKUP_STATUS, (s, req, confirmed, rid) -> {
            requireAdminOrCheckerSession(s);
            var settings = backupService.getScheduleSettings();
            Payload out = Payload.create()
                    .putBool(F_ENABLED, settings.enabled())
                    .putString(F_KIND, settings.mode())
                    .putLong(F_YEAR, settings.intervalHours())
                    .putString(F_NOTE, settings.dailyTime())
                    .putLong(F_AMOUNT_MINOR, settings.retentionCount());
            if (settings.lastRunAt() != null) out.putString(F_LAST_AT, settings.lastRunAt());
            if (settings.lastResult() != null) {
                out.putString(F_STATUS_FILTER, settings.lastResult());
            }
            if (settings.lastFailure() != null && !settings.lastFailure().isBlank()) {
                out.putString(F_LAST_ERROR, settings.lastFailure());
            }
            // 最近備份檔（僅檔名＋修改時間，不回完整路徑）
            Path backupDir = Path.of("data", "backups");
            if (Files.isDirectory(backupDir)) {
                try (var stream = Files.list(backupDir)) {
                    var latest = stream.filter(Files::isRegularFile)
                            .max(java.util.Comparator.comparingLong(p -> {
                                try {
                                    return Files.getLastModifiedTime(p).toMillis();
                                } catch (IOException e) {
                                    return 0L;
                                }
                            }));
                    latest.ifPresent(p -> out.putString(F_RESULT_PATH,
                            p.getFileName().toString()));
                } catch (IOException ignored) {
                    // 備份目錄不可讀時僅回排程設定，不阻擋狀態查詢
                }
            }
            return out;
        });
        server.registerHandler(Protocol.MSG_SYSTEM_LINK_STATUS, (s, req, confirmed, rid) -> {
            requireAdminOrCheckerSession(s);
            var status = server.systemLinkStatus();
            Payload out = Payload.create()
                    .putBool(F_CONFIGURED, status.configured())
                    .putBool(SystemServer.F_MANDATORY, status.mandatory());
            if (status.configured()) {
                out.putString(F_BIND_ADDRESS, status.host())
                        .putLong(F_PORT, status.port())
                        .putString(F_TENANT_LOCAL_ID, status.tenantId())
                        .putString(SystemServer.F_VERSION, status.currentVersion());
                if (status.tenantStatus() != null) {
                    out.putString(SystemServer.F_TENANT_STATUS, status.tenantStatus());
                }
                if (status.latestVersion() != null) {
                    out.putString(SystemServer.F_LATEST_VERSION, status.latestVersion());
                }
                if (status.lastHeartbeatAt() != null) {
                    out.putString(F_LAST_AT, status.lastHeartbeatAt().toString());
                }
                if (status.lastError() != null) {
                    out.putString(F_LAST_ERROR, status.lastError());
                }
                // Batch BA：離線寬限狀態（後台可見；不含 token）
                out.putString(F_GRACE_STATE, status.graceState());
                if (status.graceLastSuccessAt() != null) {
                    out.putString(F_GRACE_LAST_SUCCESS_AT,
                            status.graceLastSuccessAt().toString());
                }
                if (status.graceExpiresAt() != null) {
                    out.putString(F_GRACE_EXPIRES_AT, status.graceExpiresAt().toString());
                }
            }
            return out;
        });
    }

    private static void requireAdminOrCheckerSession(CustomerServer.Session s) {
        if (s.role() != OperatorRole.ADMIN && s.role() != OperatorRole.CHECKER) {
            throw new CustomerServer.ForbiddenException("權限不足: " + s.role());
        }
    }

    // =====================================================================
    // AO 批：長尾操作接通（415-435）。全部經既有 service、身分取 session；
    // 檔案產出以 MSG_FILE_CHUNK 串流＋最終 response 帶檔名/總長/sha256
    // （比照附件下載；多檔時每塊帶 F_FILE_NAME 區分、response 帶 F_FILE_LINE
    // 清單與總計）。稅務補充輸入個資不存 DB/log、錯誤不回顯（沿用 exporter）。
    // =====================================================================

    private record ExportFile(String fileName, byte[] content) {
    }

    private void registerLongTail() {
        server.registerHandler(Protocol.MSG_REPORT_QUERY, (s, req, confirmed, rid) -> {
            String kind = upper(req.getString(F_KIND));
            String start = req.getString(F_START_DATE);
            String end = req.getString(F_END_DATE);
            Payload out = Payload.create().putString(F_KIND, kind);
            switch (kind) {
                case "TRIAL" -> {
                    for (var i : reportService.getTrialBalance(start, end)) {
                        out.putString(F_LINE, i.accountCode() + "|" + clean(i.accountName())
                                + "|" + i.totalDebitMinor() + "|" + i.totalCreditMinor()
                                + "|" + i.netMinor());
                    }
                }
                case "BS" -> putStatement(out, reportService.getBalanceSheet(end));
                case "IS" -> putStatement(out, reportService.getIncomeStatement(start, end));
                case "CF" -> putStatement(out, reportService.getCashFlow(start, end));
                case "EQUITY" -> putStatement(out, reportService.getEquityChanges(start, end));
                case "GL" -> {
                    for (var i : reportService.getGeneralLedger(
                            req.getLongOr(F_ACCOUNT_ID, -1), start, end)) {
                        out.putString(F_LINE, i.voucherDate() + "|" + i.voucherNo() + "|"
                                + clean(i.summary()) + "|" + i.debitMinor() + "|"
                                + i.creditMinor() + "|" + i.balanceMinor());
                    }
                }
                default -> throw new BusinessException(
                        "未知報表種類: " + kind + "（TRIAL/BS/IS/CF/EQUITY/GL）");
            }
            return out;
        });

        server.registerHandler(Protocol.MSG_TAX_EXPORT, (s, req, confirmed, rid) -> {
            List<ExportFile> files = taxExportFiles(req);
            return streamFiles(s, rid, files);
        });

        server.registerHandler(Protocol.MSG_NOTE_LIST, (s, req, confirmed, rid) -> {
            Payload out = Payload.create();
            for (var n : noteService.listLatest((int) req.getLongOr(F_YEAR, 0))) {
                out.putString(F_LINE, n.fiscalYear() + "|" + n.noteType() + "|"
                        + clean(n.title()) + "|" + n.version() + "|" + n.createdBy()
                        + "|" + n.updatedAt() + "|" + clean(n.content()));
            }
            return out;
        });
        server.registerHandler(Protocol.MSG_NOTE_SAVE, (s, req, confirmed, rid) -> {
            var n = noteService.saveNote((int) req.getLongOr(F_YEAR, 0),
                    req.getString(F_NOTE_TYPE), req.getString(F_TITLE),
                    req.getString(F_CONTENT), s.username());
            return Payload.create()
                    .putLong(F_YEAR, n.fiscalYear())
                    .putString(F_NOTE_TYPE, n.noteType())
                    .putLong(F_AMOUNT_MINOR, n.version());
        });

        server.registerHandler(Protocol.MSG_ASSET_LIST, (s, req, confirmed, rid) -> {
            Payload out = Payload.create();
            for (var a : assetService.listAssets(req.getString(F_STATUS_FILTER))) {
                out.putString(F_LINE, a.assetCode() + "|" + clean(a.name()) + "|"
                        + a.assetAccountCode() + "|" + a.costMinor() + "|"
                        + a.salvageValueMinor() + "|" + a.usefulLifeMonths() + "|"
                        + a.startDate() + "|" + a.status() + "|" + a.depreciationMethod());
            }
            return out;
        });
        server.registerHandler(Protocol.MSG_ASSET_ACQUIRE, (s, req, confirmed, rid) -> {
            Voucher v = assetService.acquireAsset(
                    req.getString(F_ASSET_CODE), req.getString(F_ASSET_NAME),
                    req.getString(F_ASSET_ACCOUNT), req.getLongOr(F_COST_MINOR, 0),
                    req.getLongOr(F_SALVAGE_MINOR, 0), (int) req.getLongOr(F_LIFE_MONTHS, 0),
                    req.getString(F_ACCUM_ACCOUNT), req.getString(F_EXPENSE_ACCOUNT),
                    req.getString(F_DATE), req.getString(F_PAYMENT_ACCOUNT),
                    s.username(), req.getString(F_METHOD));
            return voucherPayload(v);
        });
        server.registerHandler(Protocol.MSG_ASSET_DISPOSE, (s, req, confirmed, rid) -> {
            String proceedsAccount = req.getString(F_PAYMENT_ACCOUNT);
            Voucher v = proceedsAccount == null || proceedsAccount.isBlank()
                    ? assetService.disposeAsset(req.getString(F_ASSET_CODE),
                            req.getString(F_DATE), req.getLongOr(F_PROCEEDS_MINOR, 0), s.username())
                    : assetService.disposeAsset(req.getString(F_ASSET_CODE),
                            req.getString(F_DATE), req.getLongOr(F_PROCEEDS_MINOR, 0),
                            proceedsAccount, s.username());
            return voucherPayload(v);
        });
        server.registerHandler(Protocol.MSG_ASSET_RETIRE, (s, req, confirmed, rid) -> {
            Voucher v = assetService.retireAsset(req.getString(F_ASSET_CODE),
                    req.getString(F_DATE), s.username());
            return voucherPayload(v);
        });
        server.registerHandler(Protocol.MSG_ASSET_DEPRECIATE, (s, req, confirmed, rid) -> {
            String assetCode = req.getString(F_ASSET_CODE);
            Payload out = Payload.create();
            if (assetCode == null || assetCode.isBlank()) {
                for (Voucher v : assetService.depreciateAllActiveAssets(
                        req.getString(F_DATE), s.username())) {
                    out.putString(F_LINE, (v.id() == null ? -1 : v.id()) + "|" + v.voucherNo());
                }
            } else {
                Voucher v = assetService.depreciateAsset(req.getString(F_DATE),
                        s.username(), assetCode);
                out.putString(F_LINE, (v.id() == null ? -1 : v.id()) + "|" + v.voucherNo());
            }
            return out;
        });

        // 使用者管理：ADMIN 強制由 AuthService（requireAdmin）；清單亦限 ADMIN
        // （避免非管理員枚舉帳號；service listUsers 本身無角色檢查，故此處把關）。
        server.registerHandler(Protocol.MSG_USER_LIST, (s, req, confirmed, rid) -> {
            requireAdminSession(s);
            Payload out = Payload.create();
            for (var u : authService.listUsers()) {
                out.putString(F_LINE, u.username() + "|" + clean(u.displayName()) + "|"
                        + u.role().name() + "|" + (u.enabled() ? "1" : "0"));
            }
            return out;
        });
        server.registerHandler(Protocol.MSG_USER_CREATE, (s, req, confirmed, rid) -> {
            String roleText = upper(req.getString(Protocol.F_ROLE));
            OperatorRole role;
            try {
                role = OperatorRole.valueOf(roleText);
            } catch (IllegalArgumentException e) {
                throw new BusinessException("未知角色: " + roleText);
            }
            authService.createUser(req.getString(Protocol.F_USERNAME),
                    req.getString(CustomerServer.F_PASSWORD),
                    req.getString(Protocol.F_DISPLAY_NAME), role, s.username());
            return Payload.create().putString(Protocol.F_USERNAME,
                    req.getString(Protocol.F_USERNAME));
        });
        server.registerHandler(Protocol.MSG_USER_SET_ENABLED, (s, req, confirmed, rid) -> {
            authService.setEnabled(req.getString(Protocol.F_USERNAME),
                    Boolean.TRUE.equals(req.getBool(F_ENABLED)), s.username());
            return Payload.create();
        });

        server.registerHandler(Protocol.MSG_DESTRUCTION_LIST, (s, req, confirmed, rid) -> {
            Payload out = Payload.create();
            for (var b : destructionService.listBatches()) {
                out.putString(F_LINE, b.id() + "|" + b.batchType() + "|" + b.fiscalYear()
                        + "|" + b.status() + "|" + b.requestedBy() + "|" + b.requestedAt()
                        + "|" + clean(b.reason()));
            }
            return out;
        });
        server.registerHandler(Protocol.MSG_DESTRUCTION_REQUEST, (s, req, confirmed, rid) -> {
            // AQ：F_KIND 擴充銷毀類型參數——缺省／RETENTION 為附件／保管
            // （憑證 5 年，向後相容 AO 既有呼叫）、LEDGER 為帳冊本體
            // （BOOK 10 年）；未知類型拒絕。核准／取消／執行沿用批次編號，
            // 類型由批次本身決定，雙人規則由 service 強制。
            String kind = upper(req.getString(F_KIND));
            int year = (int) req.getLongOr(F_YEAR, 0);
            var b = switch (kind) {
                case "", "RETENTION" -> destructionService.requestDestruction(
                        year, req.getString(F_REASON), s.username());
                case "LEDGER" -> destructionService.requestLedgerDestruction(
                        year, req.getString(F_REASON), s.username());
                default -> throw new BusinessException(
                        "未知銷毀類型: " + kind + "（RETENTION/LEDGER）");
            };
            return destructionPayload(b);
        });
        server.registerHandler(Protocol.MSG_DESTRUCTION_APPROVE, (s, req, confirmed, rid) ->
                destructionPayload(destructionService.approveDestruction(
                        req.getString(F_BATCH_ID), s.username())));
        server.registerHandler(Protocol.MSG_DESTRUCTION_CANCEL, (s, req, confirmed, rid) ->
                destructionPayload(destructionService.cancelDestruction(
                        req.getString(F_BATCH_ID), req.getString(F_REASON), s.username())));
        server.registerHandler(Protocol.MSG_DESTRUCTION_EXECUTE, (s, req, confirmed, rid) -> {
            String dbPath = server.dbPath();
            if (dbPath == null) {
                throw new BusinessException("伺服器未設定帳套路徑，無法執行銷毀（須指定執行前備份來源）");
            }
            var r = destructionService.executeDestruction(req.getString(F_BATCH_ID),
                    s.username(), Path.of(dbPath), Path.of("data", "backups"));
            return Payload.create()
                    .putString(F_BATCH_ID, r.batchId())
                    .putString(F_STATUS_FILTER, r.status())
                    .putLong(F_AMOUNT_MINOR, r.destroyedThisRun())
                    .putLong(F_TOTAL_LEN, r.failedCount());
        });

        // 本地租戶授權：ADMIN 強制由 TenantSecurityService。
        // SecurityException 轉 BusinessException 以回 ERR_BUSINESS（不回顯個資）。
        server.registerHandler(Protocol.MSG_TENANT_LIST_LOCAL, (s, req, confirmed, rid) -> {
            Payload out = Payload.create();
            try {
                for (var t : TenantSecurityService.listTenantRegistrations(s.username())) {
                    out.putString(F_LINE, t.tenantId() + "|" + (t.enabled() ? "1" : "0")
                            + "|" + clean(t.note()));
                }
            } catch (SecurityException e) {
                throw new BusinessException(e.getMessage());
            }
            return out;
        });
        server.registerHandler(Protocol.MSG_TENANT_GRANT, (s, req, confirmed, rid) -> {
            try {
                TenantSecurityService.grant(req.getString(F_TENANT_LOCAL_ID),
                        req.getString(F_NOTE), s.username());
            } catch (SecurityException e) {
                throw new BusinessException(e.getMessage());
            }
            return Payload.create();
        });
        server.registerHandler(Protocol.MSG_TENANT_REVOKE, (s, req, confirmed, rid) -> {
            try {
                TenantSecurityService.revoke(req.getString(F_TENANT_LOCAL_ID), s.username());
            } catch (SecurityException e) {
                throw new BusinessException(e.getMessage());
            }
            return Payload.create();
        });
        server.registerHandler(Protocol.MSG_TENANT_GRANT_USER, (s, req, confirmed, rid) -> {
            try {
                if (Boolean.FALSE.equals(req.getBool(F_ENABLED))) {
                    TenantSecurityService.revokeUser(req.getString(Protocol.F_USERNAME),
                            req.getString(F_TENANT_LOCAL_ID), s.username());
                } else {
                    TenantSecurityService.grantUser(req.getString(Protocol.F_USERNAME),
                            req.getString(F_TENANT_LOCAL_ID), s.username());
                }
            } catch (SecurityException e) {
                throw new BusinessException(e.getMessage());
            }
            return Payload.create();
        });
    }

    private static void putStatement(Payload out, List<FinancialStatementItem> items) {
        for (FinancialStatementItem i : items) {
            out.putString(F_LINE, clean(i.section()) + "|" + i.code() + "|"
                    + clean(i.name()) + "|" + i.amountMinor());
        }
    }

    private static Payload destructionPayload(DestructionExecutionService.DestructionBatch b) {
        return Payload.create()
                .putString(F_BATCH_ID, b.id())
                .putString(F_KIND, b.batchType())
                .putString(F_STATUS_FILTER, b.status())
                .putLong(F_YEAR, b.fiscalYear());
    }

    private static void requireAdminSession(CustomerServer.Session s) {
        if (s.role() != OperatorRole.ADMIN) {
            throw new CustomerServer.ForbiddenException("權限不足: " + s.role());
        }
    }

    private static String upper(String text) {
        return text == null ? "" : text.trim().toUpperCase();
    }

    /** 結果列以 | 分隔：欄位內 | 與換行以空白取代，避免列格式破裂。 */
    private static String clean(String text) {
        return text == null ? "" : text.replace('|', ' ').replaceAll("\\R", " ");
    }

    /**
     * 稅務匯出組裝（AO 批）。參數：F_KIND 種類、F_GUI、F_COMPANY、
     * F_YEAR（401 為民國年、CIT 為西元課稅年度）、F_PERIOD（401 期別）、
     * F_SUPPLEMENT 補充文字、F_ROWS_TEXT 扣繳多行、F_LINE 三個 CIT 調整項
     * minor（不可扣抵|免稅|虧損扣抵，缺省 0）。補充輸入僅在記憶體傳遞
     * 給 exporter，不存 DB、不寫 log；錯誤沿用 exporter 不回顯個資。
     */
    private List<ExportFile> taxExportFiles(Payload req) {
        String kind = upper(req.getString(F_KIND));
        String gui = req.getString(F_GUI);
        String company = req.getString(F_COMPANY);
        int year = (int) req.getLongOr(F_YEAR, 0);
        return switch (kind) {
            case "VAT401_CSV" -> {
                var data = taxAssembly.assembleVat401(gui, company, year,
                        (int) req.getLongOr(F_PERIOD, 0));
                yield List.of(new ExportFile("vat401-" + gui + "-" + year + ".csv",
                        utf8(taxExport.exportVat401Csv(data))));
            }
            case "VAT401_TETU" -> {
                var data = taxAssembly.assembleVat401(gui, company, year,
                        (int) req.getLongOr(F_PERIOD, 0));
                String content = vatTetU.exportTetU(data,
                        vatTetU.parseSupplementalText(req.getString(F_SUPPLEMENT)));
                yield List.of(new ExportFile(Vat401TetUExportService.fileName(gui), utf8(content)));
            }
            case "WH_CSV", "WH_FIXED", "WH_OFFICIAL" -> {
                var rows = taxAssembly.assembleWithholding(gui, company,
                        req.getString(F_ROWS_TEXT));
                yield switch (kind) {
                    case "WH_CSV" -> List.of(new ExportFile("withholding-" + gui + ".csv",
                            utf8(taxExport.exportWithholdingCsv(rows))));
                    case "WH_FIXED" -> List.of(new ExportFile("withholding-" + gui + ".txt",
                            utf8(taxExport.exportWithholdingFixedWidth(rows))));
                    default -> {
                        var result = whOfficial.exportOfficial(rows,
                                whOfficial.parseSupplementalText(req.getString(F_SUPPLEMENT)));
                        yield List.of(new ExportFile(result.fileName(), utf8(result.content())));
                    }
                };
            }
            case "CIT_CSV" -> {
                long[] adj = citAdjustments(req);
                var data = taxAssembly.assembleCit(gui, company, year, adj[0], adj[1], adj[2]);
                yield List.of(new ExportFile("cit-" + gui + "-" + year + ".csv",
                        utf8(taxExport.exportCitCsv(data))));
            }
            case "CIT_OFFICIAL" -> {
                long[] adj = citAdjustments(req);
                var book = taxAssembly.assembleCitOfficialBook(gui, company, year,
                        adj[0], adj[1], adj[2]);
                var multi = citOfficial.exportOfficialMulti(book,
                        citOfficial.parseSupplementalText(req.getString(F_SUPPLEMENT)));
                List<ExportFile> files = new ArrayList<>();
                files.add(new ExportFile(multi.main().fileName(),
                        com.ledger.service.CitMediaFormatEngine.toBytes(multi.main().content())));
                for (var f : multi.separateFiles()) {
                    files.add(new ExportFile(f.fileName(),
                            com.ledger.service.CitMediaFormatEngine.toBytes(f.content())));
                }
                yield files;
            }
            default -> throw new BusinessException("未知稅務匯出種類: " + kind
                    + "（VAT401_CSV/VAT401_TETU/WH_CSV/WH_FIXED/WH_OFFICIAL/CIT_CSV/CIT_OFFICIAL）");
        };
    }

    private static long[] citAdjustments(Payload req) {
        long[] adj = {0, 0, 0};
        List<String> lines = req.getStrings(F_LINE);
        if (!lines.isEmpty() && lines.get(0) != null && !lines.get(0).isBlank()) {
            String[] parts = lines.get(0).split("\\|", -1);
            for (int i = 0; i < Math.min(3, parts.length); i++) {
                String p = parts[i].trim();
                if (!p.isEmpty()) {
                    try {
                        adj[i] = Long.parseLong(p);
                    } catch (NumberFormatException e) {
                        throw new BusinessException("CIT 調整項格式錯誤（須為 minor 整數）");
                    }
                }
            }
        }
        return adj;
    }

    private static byte[] utf8(String content) {
        return content.getBytes(StandardCharsets.UTF_8);
    }

    /** 串流回傳檔案（可多檔）：每塊帶檔名區分，最終 response 帶清單與總計。 */
    private Payload streamFiles(CustomerServer.Session s, int rid, List<ExportFile> files)
            throws IOException {
        Payload out = Payload.create().putLong(F_FILE_COUNT, files.size());
        long grandTotal = 0;
        for (ExportFile file : files) {
            byte[] all = file.content();
            grandTotal += all.length;
            int seq = 0;
            if (all.length == 0) {
                server.sendStreamFrame(s, Protocol.MSG_FILE_CHUNK, rid, Payload.create()
                        .putString(F_FILE_NAME, file.fileName())
                        .putLong(F_CHUNK_SEQ, seq)
                        .putBytes(F_CHUNK_DATA, new byte[0]));
            }
            for (int pos = 0; pos < all.length; pos += CHUNK_BYTES) {
                int len = Math.min(CHUNK_BYTES, all.length - pos);
                byte[] chunk = new byte[len];
                System.arraycopy(all, pos, chunk, 0, len);
                server.sendStreamFrame(s, Protocol.MSG_FILE_CHUNK, rid, Payload.create()
                        .putString(F_FILE_NAME, file.fileName())
                        .putLong(F_CHUNK_SEQ, seq++)
                        .putBytes(F_CHUNK_DATA, chunk));
            }
            out.putString(F_FILE_LINE, file.fileName() + "|" + all.length + "|" + sha256Hex(all));
        }
        if (files.size() == 1) {
            out.putString(F_FILE_NAME, files.get(0).fileName())
                    .putLong(F_TOTAL_LEN, files.get(0).content().length)
                    .putString(F_SHA256, sha256Hex(files.get(0).content()));
        } else {
            out.putLong(F_TOTAL_LEN, grandTotal);
        }
        return out;
    }

    private void registerFileTransfer() {
        server.registerHandler(Protocol.MSG_FILE_BEGIN, (s, req, confirmed, rid) -> {
            long total = req.getLongOr(F_TOTAL_LEN, -1);
            if (total < 0 || total > MAX_UPLOAD_BYTES) {
                throw new BusinessException("檔案大小不合法: " + total);
            }
            // Batch AS（健檢 P1）：強制非空 SHA-256，缺漏不得略過雜湊驗證
            String sha256 = req.getString(F_SHA256);
            if (sha256 == null || sha256.isBlank()) {
                throw new BusinessException("上傳須提供檔案 SHA-256（F_SHA256 不可為空）");
            }
            // Batch AS（健檢 P1）：檔名先淨化，特殊字元回業務錯誤而非內部錯誤
            String fileName = sanitizeUploadFileName(req.getString(F_FILE_NAME));
            purgeExpiredUploads();
            String uploadId = UUID.randomUUID().toString();
            uploads.put(uploadId, new Upload(s.username(), req.getString(F_TARGET),
                    fileName, total, sha256.trim()));
            return Payload.create().putString(F_UPLOAD_ID, uploadId);
        });
        server.registerHandler(Protocol.MSG_FILE_CHUNK, (s, req, confirmed, rid) -> {
            Upload up = requireUpload(s, req);
            byte[] data = req.getBytes(F_CHUNK_DATA);
            long seq = req.getLongOr(F_CHUNK_SEQ, -1);
            if (data == null || data.length > CHUNK_BYTES || seq < 0) {
                throw new BusinessException("分塊序號或大小不合法");
            }
            synchronized (up) {
                // Batch AS（健檢 P1）：序號重複拒絕（亂序到達允許，END 驗連續）
                if (up.chunks.containsKey(seq)) {
                    throw new BusinessException("分塊序號重複: " + seq);
                }
                if (up.received + data.length > up.totalLen) {
                    uploads.values().remove(up);
                    throw new BusinessException("上傳超過宣告總長，廢棄本次上傳");
                }
                up.chunks.put(seq, data);
                up.received += data.length;
            }
            return Payload.create().putLong(F_TOTAL_LEN, up.received);
        });
        server.registerHandler(Protocol.MSG_FILE_END, (s, req, confirmed, rid) -> {
            Upload up = requireUpload(s, req);
            uploads.remove(req.getString(F_UPLOAD_ID));
            byte[] all;
            synchronized (up) {
                if (up.received != up.totalLen) {
                    throw new BusinessException("上傳不完整: " + up.received + "/" + up.totalLen);
                }
                all = new byte[(int) up.totalLen];
                int pos = 0;
                long expectedSeq = 0;
                for (var e : up.chunks.entrySet()) {
                    // Batch AS（健檢 P1）：序號須自 0 連續，缺塊／跳號拒絕
                    if (e.getKey() != expectedSeq++) {
                        throw new BusinessException("分塊序號不連續，廢棄本次上傳");
                    }
                    System.arraycopy(e.getValue(), 0, all, pos, e.getValue().length);
                    pos += e.getValue().length;
                }
            }
            String actual = sha256Hex(all);
            if (!up.sha256.equalsIgnoreCase(actual)) {
                throw new BusinessException("檔案雜湊不符，廢棄上傳");
            }
            return finishUpload(s, up, all);
        });
        server.registerHandler(Protocol.MSG_ATTACHMENT_LIST, (s, req, confirmed, rid) -> {
            Payload out = Payload.create();
            for (var a : attachmentService.listByVoucher(req.getLongOr(F_VOUCHER_ID, -1))) {
                out.putString(F_ATTACHMENT_LINE,
                        a.id() + "|" + a.fileName() + "|" + a.fileSize());
            }
            return out;
        });
        server.registerHandler(Protocol.MSG_ATTACHMENT_DOWNLOAD, (s, req, confirmed, rid) -> {
            long id = req.getLongOr(F_ATTACHMENT_ID, -1);
            Path path = attachmentService.readAttachment(id, s.username());
            byte[] all = Files.readAllBytes(path);
            int seq = 0;
            for (int pos = 0; pos < all.length; pos += CHUNK_BYTES) {
                int len = Math.min(CHUNK_BYTES, all.length - pos);
                byte[] chunk = new byte[len];
                System.arraycopy(all, pos, chunk, 0, len);
                server.sendStreamFrame(s, Protocol.MSG_FILE_CHUNK, rid, Payload.create()
                        .putLong(F_CHUNK_SEQ, seq++)
                        .putBytes(F_CHUNK_DATA, chunk));
            }
            return Payload.create()
                    .putLong(F_TOTAL_LEN, all.length)
                    .putString(F_SHA256, sha256Hex(all))
                    .putString(F_FILE_NAME, path.getFileName().toString());
        });
    }

    private Payload finishUpload(CustomerServer.Session s, Upload up, byte[] all) throws IOException {
        if ("signature".equals(up.target)) {
            var sig = signatureService.uploadOwnSignature(all, up.fileName, s.username());
            return Payload.create().putLong(F_ATTACHMENT_ID, sig.id());
        }
        if (up.target != null && up.target.startsWith("attachment:")) {
            long voucherId;
            try {
                voucherId = Long.parseLong(up.target.substring("attachment:".length()));
            } catch (NumberFormatException e) {
                // Batch AS（健檢 P1）：格式錯誤回業務錯誤，不回內部錯誤
                throw new BusinessException("上傳目標傳票編號格式錯誤");
            }
            // Batch AS（健檢 P1）：暫存目錄內以淨化後原檔名寫入，
            // AttachmentService 取 sourceFile 檔名為原始檔名，不被暫存前綴污染
            Path tmpDir = Files.createTempDirectory("ledger-upload-");
            Path tmp = tmpDir.resolve(up.fileName);
            try {
                Files.write(tmp, all);
                var att = attachmentService.addAttachment(voucherId, tmp, null, s.username());
                return Payload.create().putLong(F_ATTACHMENT_ID, att.id());
            } finally {
                Files.deleteIfExists(tmp);
                Files.deleteIfExists(tmpDir);
            }
        }
        throw new BusinessException("未知上傳目標: " + up.target);
    }

    private Upload requireUpload(CustomerServer.Session s, Payload req) {
        String uploadId = req.getString(F_UPLOAD_ID);
        Upload up = uploadId == null ? null : uploads.get(uploadId);
        if (up != null && isExpired(up)) {
            uploads.remove(uploadId, up);
            up = null;
        }
        if (up == null || !up.owner.equals(s.username())) {
            throw new BusinessException("上傳工作不存在或不屬於此 session");
        }
        return up;
    }

    private static boolean isExpired(Upload up) {
        return Instant.now().isAfter(up.createdAt.plus(uploadTtl()));
    }

    /** 寫入前清理逾時上傳暫存（Batch AS 健檢 P2），避免中途斷線洩漏記憶體。 */
    void purgeExpiredUploads() {
        uploads.values().removeIf(Operations::isExpired);
    }

    /** 伺服器關閉時清空上傳暫存（Batch AS 健檢 P2）。 */
    void clearUploads() {
        uploads.clear();
    }

    /**
     * 上傳檔名淨化（Batch AS 健檢 P1）：去除路徑部分（/ 與 \\ 之後取
     * 最後一段）與控制字元；空白、"."、".."、含 ".." 或過長者拒絕並回
     * 業務錯誤，不讓特殊字元在暫存檔建立時拋內部錯誤。
     */
    static String sanitizeUploadFileName(String fileName) {
        if (fileName == null) {
            throw new BusinessException("上傳檔名不可為空");
        }
        String name = fileName;
        int sep = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (sep >= 0) name = name.substring(sep + 1);
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7F) continue; // 控制字元去除
            sb.append(c);
        }
        String cleaned = sb.toString().trim();
        if (cleaned.isEmpty() || cleaned.equals(".") || cleaned.equals("..")
                || cleaned.contains("..")) {
            throw new BusinessException("上傳檔名不合法");
        }
        if (cleaned.getBytes(StandardCharsets.UTF_8).length > 240) {
            throw new BusinessException("上傳檔名過長");
        }
        return cleaned;
    }

    private static boolean isWarningTrigger(BusinessException e) {
        String m = e.getMessage() == null ? "" : e.getMessage();
        return m.contains("例外理由") || m.contains("必要附件") || m.contains("登帳期限");
    }

    private static List<VoucherEntry> parseEntries(Payload req) {
        List<VoucherEntry> entries = new ArrayList<>();
        int line = 1;
        for (String raw : req.getStrings(F_ENTRY)) {
            String[] parts = raw.split("\\|", 4);
            if (parts.length < 3) throw new BusinessException("分錄格式錯誤（第 " + line + " 行）");
            try {
                entries.add(new VoucherEntry(null, null, line++,
                        Long.parseLong(parts[0].trim()), parts.length > 3 ? parts[3] : "",
                        Long.parseLong(parts[1].trim()), Long.parseLong(parts[2].trim()),
                        null, null));
            } catch (NumberFormatException e) {
                // Batch AS（健檢 P1）：數字格式錯誤回業務錯誤，不回內部錯誤
                throw new BusinessException("分錄數字格式錯誤（第 " + (line - 1) + " 行）");
            }
        }
        return entries;
    }

    private static Payload voucherPayload(Voucher v) {
        return Payload.create()
                .putLong(F_VOUCHER_ID, v.id() == null ? -1 : v.id())
                .putString(F_VOUCHER_NO, v.voucherNo())
                .putString(F_DATE, v.voucherDate())
                .putString(F_SUMMARY, v.summary())
                .putString(F_STATUS_FILTER, v.status());
    }

    static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
