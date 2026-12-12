package com.ledger.service;

import com.ledger.config.DbManager;
import com.ledger.config.SessionContext;
import com.ledger.dao.AuditDao;
import com.ledger.dao.VoucherDao;
import com.ledger.exception.BusinessException;
import com.ledger.model.OperatorRole;
import com.ledger.model.Voucher;
import com.ledger.model.VoucherEntry;
import com.ledger.service.yearend.ClosingEntryGenerator;
import com.ledger.service.yearend.ClosingEntryGenerator.AcctBal;
import com.ledger.service.yearend.YearEndReversalService;
import com.ledger.service.yearend.YearEndSchema;
import com.ledger.service.yearend.YearEndStateMachine;
import com.ledger.service.yearend.YearEndValidation;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 年度結帳與反結帳服務（門面）：
 * 交易原子性 + 狀態機 + 雙人審核 + 完整歷史保留 + 12月解鎖防護與崩潰復原。
 *
 * <p>本類別只保留公開 API 與交易邊界（Connection 取得、
 * {@code setAutoCommit(false) / commit() / rollback()}），實際工作委派給
 * {@code com.ledger.service.yearend} 子套件：狀態機與紀錄持久化
 * （{@link YearEndStateMachine}）、結帳分錄產生（{@link ClosingEntryGenerator}）、
 * 反結帳（{@link YearEndReversalService}）、期間驗證與一致性檢查
 * （{@link YearEndValidation}）、結構遷移（{@link YearEndSchema}）。
 * 被抽出的類別一律接收 Connection 參數，絕不自行管理交易。
 */
public class YearEndClosingService {

    public static final String VOUCHER_TYPE_YEAR_END = ClosingEntryGenerator.VOUCHER_TYPE_YEAR_END;
    public static final String VOUCHER_TYPE_YEAR_END_REVERSE = ClosingEntryGenerator.VOUCHER_TYPE_YEAR_END_REVERSE;

    /** 測試故障注入標記：在 12 月解鎖後立即拋出異常，模擬程序中斷 */
    public static volatile boolean simulateFailureAfterUnlock = false;

    /** 測試故障注入標記：年結傳票建立後，狀態更新失敗 */
    public static volatile boolean simulateFailureAfterYearEndDraftCreate = false;

    /** 測試故障注入標記：年結傳票過帳後，年度狀態更新失敗 */
    public static volatile boolean simulateFailureAfterYearEndVoucherPost = false;

    /** 測試故障注入標記：年結成功後，期間鎖定失敗 */
    public static volatile boolean simulateFailureAfterYearEndPeriodLock = false;

    /** 測試故障注入標記：反結傳票建立後，狀態更新失敗 */
    public static volatile boolean simulateFailureAfterReopenDraftCreate = false;

    /** 測試故障注入標記：反結傳票過帳後，年度狀態更新失敗 */
    public static volatile boolean simulateFailureAfterReopenVoucherPost = false;

    private final VoucherCommandService voucherService;
    private final VoucherDao voucherDao;
    private final AuditDao auditDao;
    private final YearEndStateMachine stateMachine;
    private final ClosingEntryGenerator entryGenerator;
    private final YearEndValidation validation;
    private final YearEndReversalService reversalService;

    public YearEndClosingService() {
        this(new VoucherService(), new VoucherDao(), new AuditDao());
    }

    public YearEndClosingService(VoucherCommandService voucherService, VoucherDao voucherDao, AuditDao auditDao) {
        this.voucherService = voucherService;
        this.voucherDao = voucherDao;
        this.auditDao = auditDao;
        this.stateMachine = new YearEndStateMachine(auditDao);
        this.entryGenerator = new ClosingEntryGenerator();
        this.validation = new YearEndValidation();
        this.reversalService = new YearEndReversalService(voucherService, voucherDao, auditDao,
                stateMachine, validation, entryGenerator);
        try (Connection conn = DbManager.get()) {
            ensureTable(conn);
        } catch (SQLException ignored) {}
        checkAndRecoverOnStartup();
    }

    public void ensureTable(Connection conn) throws SQLException {
        boolean ac = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            YearEndSchema.ensureSchema(conn);
            conn.commit();
        } catch (SQLException e) {
            conn.rollback();
            throw new SQLException("資料庫年結相關表格遷移升級失敗: " + e.getMessage(), e);
        } finally {
            conn.setAutoCommit(ac);
        }
    }

    public boolean isRetryable(String status) {
        return YearEndStateMachine.isRetryable(status);
    }

    public boolean isRetryable(int year) {
        try (Connection conn = DbManager.get()) {
            ensureTable(conn);
            return stateMachine.isRetryable(conn, year);
        } catch (SQLException e) {
            return false;
        }
    }

    public long createYearEndDraft(int year, String preparer) {
        String normPrep = SessionContext.resolveOperator(preparer);
        if (OperatorRole.resolve(normPrep) != OperatorRole.MAKER) {
            throw new BusinessException("年度結帳製單人必須為記帳員（MAKER）");
        }
        if (SessionContext.isLoggedIn()) {
            String su = SessionContext.requireUser();
            if (!su.equalsIgnoreCase(normPrep)) {
                throw new BusinessException("身分不符：當前登入者為 " + su + "，不可代 " + preparer + " 製單");
            }
        } else if (!SessionContext.isTestMode()) {
            throw new BusinessException("尚未登入，無法執行年度結帳製單");
        }

        String yearStart = String.format("%04d-01-01", year);
        String yearEnd = String.format("%04d-12-31", year);

        try (Connection conn = DbManager.get()) {
            ensureTable(conn);

            stateMachine.assertNoActiveClosing(conn, year);
            validation.assertTwelveMonthsClosed(conn, year);
            validation.assertNoDrafts(conn, yearStart, yearEnd);
            validation.assertNoIncompleteReversals(conn, yearStart, yearEnd);

            List<AcctBal> revenues = entryGenerator.balancesByType(conn, yearStart, yearEnd, "REVENUE");
            List<AcctBal> expenses = entryGenerator.balancesByType(conn, yearStart, yearEnd, "EXPENSE");
            entryGenerator.validateNoAbnormalSkipped(revenues, expenses);

            long accountId3302 = entryGenerator.findAccountId(conn, "3302");
            long accountId3301 = entryGenerator.findAccountId(conn, "3301");
            if (accountId3302 <= 0 || accountId3301 <= 0) {
                throw new BusinessException("缺少會計科目 3301 或 3302");
            }

            List<VoucherEntry> entries = entryGenerator.buildClosingEntries(revenues, expenses, accountId3302, accountId3301);
            if (entries.isEmpty()) {
                throw new BusinessException(year + " 年度無收支餘額，無須結帳分錄");
            }
            long dr = 0, cr = 0;
            for (VoucherEntry e : entries) {
                dr += e.debitMinor();
                cr += e.creditMinor();
            }
            if (dr != cr) {
                throw new BusinessException(String.format("結帳分錄借貸不平衡：借 %d / 貸 %d", dr, cr));
            }

            String summary = String.format("年度結帳分錄 %d（收入費用結轉本期損益）", year);
            boolean month12OriginallyClosed = validation.isMonth12Closed(conn, year);

            boolean ac = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                int nextSeq = stateMachine.getNextClosingSequence(conn, year);
                String idemKey = "YE-CLOSE-" + year + "-v" + nextSeq + "-" + UUID.randomUUID().toString().substring(0, 8);

                if (month12OriginallyClosed) {
                    stateMachine.recordRecoveryIntent(conn, year, 12, "CLOSED", "YEAR_END_DRAFT");
                    validation.setMonth12Status(conn, year, "OPEN");
                }

                if (simulateFailureAfterUnlock) {
                    throw new RuntimeException("測試注入：12 月解鎖後模擬程序中斷異常");
                }

                Voucher draft = voucherService.createDraft(conn, yearEnd, summary, normPrep, entries);
                entryGenerator.tagVoucherAsYearEnd(conn, draft.id(), year);

                if (simulateFailureAfterYearEndDraftCreate) {
                    throw new RuntimeException("測試注入：年結傳票建立後，狀態更新失敗");
                }

                stateMachine.insertDraftClosing(conn, year, nextSeq, draft.id(), idemKey, normPrep);

                if (month12OriginallyClosed) {
                    validation.setMonth12Status(conn, year, "CLOSED");
                    stateMachine.completeRecoveryIntent(conn, year, 12);
                }

                auditDao.log(conn, "YEAR_END_DRAFT_CREATED", "year_end_closings", (long) year, normPrep,
                        null, "DRAFT; seq=" + nextSeq + "; voucher=" + draft.id() + "; key=" + idemKey);

                conn.commit();
                return draft.id();
            } catch (Exception e) {
                conn.rollback();
                handleSqlException("建立年結草稿失敗", e);
                if (e instanceof BusinessException be) throw be;
                throw new BusinessException("年度結帳草稿失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(ac);
            }
        } catch (SQLException e) {
            handleSqlException("資料庫連線或操作失敗", e);
            throw new BusinessException("資料庫錯誤: " + e.getMessage(), e);
        }
    }

    public long reviewAndPostYearEnd(int year, String reviewer) {
        return reviewAndPostYearEnd(year, reviewer, null);
    }

    /**
     * 審核並過帳年度結帳草稿，附例外理由（P1-04 登帳期限）。
     * 結帳傳票日期為該年度 12 月 31 日；結帳作業延遲至次年逾兩個月
     * （即次年 3 月起）才審核過帳時，CHECKER 須提供例外理由方可過帳，
     * 理由寫入審計紀錄（與 {@code VoucherService.post} 例外行為一致）；
     * 無理由時逾期結帳傳票將被拒絕，不再硬擋而無例外通道。
     */
    public long reviewAndPostYearEnd(int year, String reviewer, String exceptionReason) {
        String normRev = SessionContext.resolveOperator(reviewer);
        if (OperatorRole.resolve(normRev) != OperatorRole.CHECKER) {
            throw new BusinessException("年度結帳審核人必須為會計師（CHECKER）");
        }
        if (SessionContext.isLoggedIn()) {
            String su = SessionContext.requireUser();
            if (!su.equalsIgnoreCase(normRev)) {
                throw new BusinessException("身分不符：當前登入者為 " + su + "，不可代 " + reviewer + " 覆核");
            }
        } else if (!SessionContext.isTestMode()) {
            throw new BusinessException("尚未登入，無法執行年度結帳覆核");
        }

        try (Connection conn = DbManager.get()) {
            ensureTable(conn);

            YearEndClosingRecord draft = stateMachine.findDraftClosing(conn, year);
            if (draft == null) {
                String latestStatus = stateMachine.findLatestStatus(conn, year);
                if ("POSTED".equals(latestStatus)) {
                    throw new BusinessException(year + " 年度已存在結帳紀錄（已完成結帳），禁止重複結帳");
                }
                throw new BusinessException(year + " 年度尚未建立結帳草稿");
            }
            long closingId = draft.id();
            long voucherId = draft.voucherId() == null ? 0L : draft.voucherId();
            String createdBy = draft.createdBy();
            int closingSeq = draft.closingSequence();

            if (normRev.equalsIgnoreCase(createdBy)) {
                throw new BusinessException(String.format(
                        "職責分離原則：制單人（%s）不得覆核自己的年度結帳傳票，必須由會計師（CHECKER）覆核！", createdBy));
            }

            Voucher voucher = voucherDao.findById(conn, voucherId)
                    .orElseThrow(() -> new BusinessException("結帳傳票不存在 ID " + voucherId));

            boolean ac = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                if (!voucher.isPosted()) {
                    voucherService.post(conn, voucherId, normRev, exceptionReason);
                }

                Voucher checked = voucherDao.findById(conn, voucherId)
                        .orElseThrow(() -> new BusinessException("結帳傳票不存在 ID " + voucherId));
                if (!checked.isPosted()) {
                    throw new BusinessException("結帳傳票尚未過帳，不得將年度標記為 POSTED");
                }

                if (simulateFailureAfterYearEndVoucherPost) {
                    throw new RuntimeException("測試注入：年結傳票過帳後，年度狀態更新失敗");
                }

                stateMachine.markPosted(conn, closingId, normRev);

                if (simulateFailureAfterYearEndPeriodLock) {
                    throw new RuntimeException("測試注入：年結成功後，期間鎖定失敗");
                }

                stateMachine.closeAllPeriods(conn, year);

                auditDao.log(conn, "YEAR_END_CLOSE", "year_end_closings", (long) year, normRev,
                        "DRAFT", "POSTED; voucher=" + voucherId + "; seq=" + closingSeq);

                conn.commit();
                return voucherId;
            } catch (Exception e) {
                conn.rollback();
                handleSqlException("年度結帳審核過帳失敗", e);
                if (e instanceof BusinessException be) throw be;
                throw new BusinessException("年度結帳過帳失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(ac);
            }
        } catch (SQLException e) {
            handleSqlException("資料庫操作異常", e);
            throw new BusinessException("資料庫錯誤: " + e.getMessage(), e);
        }
    }

    public List<Long> closeYear(int year, String preparer, String reviewer) {
        return closeYear(year, preparer, reviewer, null);
    }

    /** 完整雙人結帳流程，附登帳期限例外理由（見 {@link #reviewAndPostYearEnd(int, String, String)}）。 */
    public List<Long> closeYear(int year, String preparer, String reviewer, String exceptionReason) {
        if (preparer != null && reviewer != null && preparer.trim().equalsIgnoreCase(reviewer.trim())) {
            throw new BusinessException("職責分離原則：制單人與審核人不可為同一人");
        }
        createYearEndDraft(year, preparer);
        long postedId = reviewAndPostYearEnd(year, reviewer, exceptionReason);
        return List.of(postedId);
    }

    public List<Long> closeYear(int year, String operator) {
        throw new BusinessException("請使用 closeYear(year, preparer, reviewer) 進行完整雙人結帳流程");
    }

    public long initiateReopenYear(int year, String initiator, String reason) {
        String normOp = SessionContext.resolveOperator(initiator);
        if (OperatorRole.resolve(normOp) != OperatorRole.CHECKER) {
            throw new BusinessException("年度反結帳僅會計師可發起");
        }
        if (SessionContext.isLoggedIn()) {
            String su = SessionContext.requireUser();
            if (!su.equalsIgnoreCase(normOp)) {
                throw new BusinessException("身分不符：當前登入者為 " + su + "，不可代 " + initiator + " 執行");
            }
        } else if (!SessionContext.isTestMode()) {
            throw new BusinessException("尚未登入，無法執行年度反結帳");
        }
        if (reason == null || reason.isBlank()) {
            throw new BusinessException("年度反結帳必須填寫原因");
        }

        try (Connection conn = DbManager.get()) {
            ensureTable(conn);

            boolean ac = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                long revDraftId = reversalService.initiateReopenYear(conn, year, normOp, reason);
                conn.commit();
                return revDraftId;
            } catch (Exception e) {
                conn.rollback();
                handleSqlException("發起反結失敗", e);
                if (e instanceof BusinessException be) throw be;
                throw new BusinessException("建立紅字沖銷傳票失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(ac);
            }
        } catch (SQLException e) {
            handleSqlException("資料庫操作異常", e);
            throw new BusinessException("資料庫錯誤: " + e.getMessage(), e);
        }
    }

    public long confirmReopenYear(int year, String reviewer) {
        return confirmReopenYear(year, reviewer, null);
    }

    /**
     * 確認年度反結帳（審核過帳沖銷傳票），附例外理由（P1-04 登帳期限）。
     * 沖銷傳票日期為該年度 12 月 31 日；反結確認延遲至次年逾兩個月才執行時，
     * CHECKER 須提供例外理由方可過帳，理由寫入審計紀錄
     * （與 {@code VoucherService.post} 例外行為一致）。
     */
    public long confirmReopenYear(int year, String reviewer, String exceptionReason) {
        String normRev = SessionContext.resolveOperator(reviewer);
        if (OperatorRole.resolve(normRev) != OperatorRole.CHECKER) {
            throw new BusinessException("年度反結帳審核人必須為會計師");
        }
        if (SessionContext.isLoggedIn()) {
            String su = SessionContext.requireUser();
            if (!su.equalsIgnoreCase(normRev)) {
                throw new BusinessException("身分不符：當前登入者為 " + su + "，不可代 " + reviewer + " 覆核");
            }
        } else if (!SessionContext.isTestMode()) {
            throw new BusinessException("尚未登入，無法執行年度反結帳覆核");
        }

        try (Connection conn = DbManager.get()) {
            ensureTable(conn);

            boolean ac = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                long revVoucherId = reversalService.confirmReopenYear(conn, year, normRev, exceptionReason);
                conn.commit();
                return revVoucherId;
            } catch (Exception e) {
                conn.rollback();
                handleSqlException("確認反結失敗", e);
                if (e instanceof BusinessException be) throw be;
                throw new BusinessException("確認年度反結帳失敗: " + e.getMessage(), e);
            } finally {
                conn.setAutoCommit(ac);
            }
        } catch (SQLException e) {
            handleSqlException("資料庫操作異常", e);
            throw new BusinessException("資料庫錯誤: " + e.getMessage(), e);
        }
    }

    public long reopenYear(int year, String initiator, String reviewer, String reason) {
        return reopenYear(year, initiator, reviewer, reason, null);
    }

    /** 完整雙人反結帳流程，附登帳期限例外理由（見 {@link #confirmReopenYear(int, String, String)}）。 */
    public long reopenYear(int year, String initiator, String reviewer, String reason, String exceptionReason) {
        if (initiator != null && reviewer != null && initiator.trim().equalsIgnoreCase(reviewer.trim())) {
            throw new BusinessException("職責分離原則：反結發起人與審核人不可為同一人");
        }
        initiateReopenYear(year, initiator, reason);
        return confirmReopenYear(year, reviewer, exceptionReason);
    }

    public long reopenYear(int year, String operator, String reason) {
        if (SessionContext.isTestMode()) {
            String norm = OperatorRole.normalize(operator);
            String reviewer = "david".equalsIgnoreCase(norm) ? "bob" : "david";
            return reopenYear(year, norm, reviewer, reason);
        }
        throw new BusinessException("請使用 initiateReopenYear 與 confirmReopenYear 進行雙人反結帳");
    }

    public List<String> checkConsistency() {
        try (Connection conn = DbManager.get()) {
            ensureTable(conn);
            return validation.checkConsistency(conn);
        } catch (SQLException e) {
            List<String> issues = new ArrayList<>();
            issues.add("檢查一致性資料庫異常: " + e.getMessage());
            return issues;
        }
    }

    public int repairConsistency() {
        try (Connection conn = DbManager.get()) {
            ensureTable(conn);
            return validation.repairConsistency(conn);
        } catch (SQLException e) {
            System.err.println("WARN: 一致性修復異常: " + e.getMessage());
            return 0;
        }
    }

    public int checkAndRecoverOnStartup() {
        return recoverUnfinishedClosing();
    }

    public int recoverUnfinishedClosing() {
        int repaired = 0;
        try (Connection conn = DbManager.get()) {
            ensureTable(conn);

            boolean ac = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                repaired = stateMachine.recoverUnfinishedClosing(conn);
                conn.commit();
            } catch (Exception e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(ac);
            }
        } catch (SQLException e) {
            System.err.println("WARN: checkAndRecoverOnStartup 異常: " + e.getMessage());
        }
        return repaired;
    }

    public record YearEndClosingRecord(
            long id,
            int fiscalYear,
            int closingSequence,
            int closingVersion,
            Long voucherId,
            Long reverseVoucherId,
            String status,
            String idempotencyKey,
            String createdBy,
            String reviewedBy,
            String createdAt,
            String reviewedAt,
            String closedAt,
            String failReason,
            String reopenInitiatedBy,
            String reopenInitiatedAt,
            String reopenReviewedBy,
            String reopenReviewedAt,
            String reopenReason
    ) {}

    public List<YearEndClosingRecord> getClosingHistory(int year) {
        try (Connection conn = DbManager.get()) {
            ensureTable(conn);
            return stateMachine.getClosingHistory(conn, year);
        } catch (SQLException e) {
            throw new BusinessException("讀取年結歷史失敗: " + e.getMessage(), e);
        }
    }

    public YearEndClosingRecord getLatestClosing(int year) {
        try (Connection conn = DbManager.get()) {
            ensureTable(conn);
            return stateMachine.getLatestClosing(conn, year);
        } catch (SQLException e) {
            throw new BusinessException("讀取年結紀錄失敗: " + e.getMessage(), e);
        }
    }

    public void recordRecoveryIntent(Connection conn, String operationId, int year, int month, String originalStatus, String actionType) throws SQLException {
        stateMachine.recordRecoveryIntent(conn, operationId, year, month, originalStatus, actionType);
    }

    public void recordRecoveryIntent(Connection conn, int year, int month, String originalStatus, String actionType) throws SQLException {
        stateMachine.recordRecoveryIntent(conn, year, month, originalStatus, actionType);
    }

    public void completeRecoveryIntent(Connection conn, String operationId) throws SQLException {
        stateMachine.completeRecoveryIntent(conn, operationId);
    }

    public void completeRecoveryIntent(Connection conn, int year, int month) throws SQLException {
        stateMachine.completeRecoveryIntent(conn, year, month);
    }

    private void handleSqlException(String context, Exception e) {
        if (e instanceof SQLException sqle) {
            String msg = sqle.getMessage() == null ? "" : sqle.getMessage().toLowerCase();
            int errorCode = sqle.getErrorCode();
            if (msg.contains("busy") || msg.contains("locked") || errorCode == 5 || errorCode == 6) {
                throw new BusinessException(context + "：資料庫忙碌 (BUSY/LOCKED)，請稍後再試", sqle);
            }
            if (msg.contains("full") || errorCode == 13) {
                throw new BusinessException(context + "：磁碟空間不足 (DISK FULL)，無法完成交易", sqle);
            }
            if (msg.contains("closed") || msg.contains("connection")) {
                throw new BusinessException(context + "：資料庫連線中斷，請重新連線", sqle);
            }
        }
    }
}
