package com.ledger.service;

import com.ledger.config.SessionContext;
import com.ledger.dao.ReportDao;
import com.ledger.dao.ReportNoteDao;
import com.ledger.dao.ReportNoteDao.NoteType;
import com.ledger.dao.ReportNoteDao.ReportNote;
import com.ledger.exception.BusinessException;
import com.ledger.model.OperatorRole;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

/**
 * 財務報表附註服務（商會法第 28、29 條揭露；P1-03）。
 *
 * <p>機制重點——可輸入、可版本化、可匯出，不自動推導假數字：</p>
 * <ul>
 *   <li>附註內容一律人工輸入；本服務只做格式／權限驗證，不從傳票或科目餘額推導附註文字。</li>
 *   <li>每次編輯皆產生新版本（舊版保留可查），版本號由 {@link ReportNoteDao} 按
 *       （年度、類型）遞增。</li>
 *   <li>寫入限 MAKER／CHECKER（職責分離白名單；ADMIN 與 AUDITOR 不可寫入，
 *       AUDITOR 全系統唯讀）。操作人身分以 {@link SessionContext} 為準，
 *       正式環境未登入時拒絕。</li>
 * </ul>
 */
public class ReportNoteService {

    private static final DateTimeFormatter UPDATED_AT_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final ReportNoteDao noteDao;

    public ReportNoteService() {
        this(new ReportNoteDao());
    }

    public ReportNoteService(ReportNoteDao noteDao) {
        this.noteDao = noteDao;
    }

    /**
     * 儲存（新增一版）附註。標題為空時以類型名稱補預設標題；內容不得為空。
     *
     * @return 新產生的版本
     */
    public ReportNote saveNote(int fiscalYear, String noteType, String title, String content, String operator) {
        NoteType type = NoteType.fromCode(noteType);
        if (type == null) {
            throw new BusinessException("附註類型無效: " + noteType);
        }
        if (fiscalYear < 1900 || fiscalYear > 2100) {
            throw new BusinessException("附註年度無效: " + fiscalYear + "（須為 1900–2100）");
        }
        if (content == null || content.isBlank()) {
            throw new BusinessException("附註內容不可為空");
        }
        String normOperator = SessionContext.resolveOperator(operator);
        SessionContext.requireOperatorRole(normOperator, OperatorRole.MAKER, OperatorRole.CHECKER);
        String finalTitle = (title == null || title.isBlank()) ? type.label() : title.trim();
        String updatedAt = LocalDateTime.now().format(UPDATED_AT_FORMAT);
        try {
            return noteDao.insertNewVersion(fiscalYear, type.code(), finalTitle,
                    content.trim(), normOperator, updatedAt);
        } catch (SQLException e) {
            throw new BusinessException("儲存附註失敗: " + e.getMessage(), e);
        }
    }

    /** 某（年度、類型）的最新一版；無資料時為空。 */
    public Optional<ReportNote> getLatest(int fiscalYear, String noteType) {
        try {
            return noteDao.findLatest(fiscalYear, noteType);
        } catch (SQLException e) {
            throw new BusinessException("查詢附註失敗: " + e.getMessage(), e);
        }
    }

    /** 某年度各類型最新一版（依類型代號排序）。 */
    public List<ReportNote> listLatest(int fiscalYear) {
        try {
            return noteDao.findLatestAll(fiscalYear);
        } catch (SQLException e) {
            throw new BusinessException("查詢附註失敗: " + e.getMessage(), e);
        }
    }

    /** 某（年度、類型）的全部版本（版號由新到舊）。 */
    public List<ReportNote> getHistory(int fiscalYear, String noteType) {
        try {
            return noteDao.findHistory(fiscalYear, noteType);
        } catch (SQLException e) {
            throw new BusinessException("查詢附註歷史失敗: " + e.getMessage(), e);
        }
    }

    /** 某（年度、類型、版號）的特定舊版。 */
    public Optional<ReportNote> getVersion(int fiscalYear, String noteType, int version) {
        try {
            return noteDao.findVersion(fiscalYear, noteType, version);
        } catch (SQLException e) {
            throw new BusinessException("查詢附註舊版失敗: " + e.getMessage(), e);
        }
    }

    /**
     * 流動與非流動分類標準揭露文字：優先取當年度 report_notes 的
     * CLASSIFICATION_STANDARD 最新版內容；若無，取程式現有分類規則的
     * 預設文字（{@link ReportDao#defaultClassificationStandardText()}）。
     */
    public String getClassificationDisclosure(int fiscalYear) {
        Optional<ReportNote> saved = getLatest(fiscalYear, NoteType.CLASSIFICATION_STANDARD.code());
        if (saved.isPresent() && saved.get().content() != null && !saved.get().content().isBlank()) {
            return saved.get().content();
        }
        return ReportDao.defaultClassificationStandardText();
    }

    /** 當年度是否有人工登錄的分類標準附註（供匯出時標示來源用）。 */
    public boolean hasSavedClassificationStandard(int fiscalYear) {
        return getLatest(fiscalYear, NoteType.CLASSIFICATION_STANDARD.code()).isPresent();
    }
}
