package com.ledger.service;

import com.ledger.config.SessionContext;
import com.ledger.dao.RegulationVersionDao;
import com.ledger.dao.RegulationVersionDao.RegulationVersion;
import com.ledger.exception.BusinessException;
import com.ledger.model.OperatorRole;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 法規版本管理服務（regulation_versions，schema v9）。
 *
 * <p>本表為「只新增、不覆寫、不刪除」的登記簿：登記新版本時舊版保留為
 * 歷史，現行版本為生效日最晚者。登記新版本僅限 CHECKER（會計師／審核人，
 * 職責分離白名單），且理由（transition_note）必填。</p>
 *
 * <p>現行已查證規則登記為 v1（四部法規）。2026-07-03 商業會計處理準則
 * 修正的具體內容待取得官方公告本文後再登記，本服務與文件絕對不發明條文。
 * 法條引用只能用已查證的：商會法第 6、10、11、28、29、34、38 條、
 * 營業稅法第 10、19 條、電子會計資料處理辦法第 3、10、11 條、
 * 處理準則第 6、7 條。</p>
 */
public class RegulationVersionService {

    /** 本系統登記的四部法規（現行已查證規則皆為 v1）。 */
    public static final List<String> KNOWN_REGULATIONS = List.of(
            "商業會計法", "商業會計處理準則", "營業稅法", "電子會計資料處理辦法");

    private final RegulationVersionDao dao;

    public RegulationVersionService() {
        this(new RegulationVersionDao());
    }

    public RegulationVersionService(RegulationVersionDao dao) {
        this.dao = dao;
    }

    /** 依法規名稱取現行版本（生效日最晚者）；未登記者回傳空。 */
    public Optional<RegulationVersion> currentVersion(String regulationName) {
        return dao.findCurrent(regulationName);
    }

    /** 依法規名稱取現行版本字串（如 "v1"）；未登記者回傳 null，不得以 "v1" 掩蓋未登記狀態。 */
    public String currentVersionString(String regulationName) {
        return dao.findCurrent(regulationName)
                .map(RegulationVersion::version)
                .orElse(null);
    }

    /** 列出某法規全部歷史版本（生效日降冪，最新在前；舊版保留）。 */
    public List<RegulationVersion> listHistory(String regulationName) {
        return dao.findHistory(regulationName);
    }

    /** 列出全部法規的現行版本（每法規一列）。 */
    public List<RegulationVersion> listAllCurrent() {
        return dao.findAllCurrent();
    }

    /**
     * 登記新版本（僅 CHECKER，理由必填，舊版保留）。
     *
     * @param operator       登記人（須為 CHECKER；正式環境以 Session 為準）
     * @param regulationName 法規名稱
     * @param version        新版本（如 "v2"）
     * @param effectiveDate  生效日
     * @param applicableYear 適用年度（可空）
     * @param policyVersion  對應政策版本（可空）
     * @param transitionNote 過渡／登記理由（必填；須說明新版依據與異動內容，
     *                       內容須以官方公告本文為準，不得憑空編造）
     */
    public RegulationVersion registerNewVersion(String operator, String regulationName, String version,
                                                LocalDate effectiveDate, Integer applicableYear,
                                                String policyVersion, String transitionNote) {
        String norm = SessionContext.resolveOperator(operator);
        if (OperatorRole.resolve(norm) != OperatorRole.CHECKER) {
            throw new BusinessException("權限不足：僅會計師（CHECKER）可登記法規新版本");
        }
        if (transitionNote == null || transitionNote.isBlank()) {
            throw new BusinessException("登記法規新版本須填寫理由（過渡說明），不可空白");
        }
        if (regulationName == null || regulationName.isBlank()) {
            throw new BusinessException("法規名稱不可為空");
        }
        if (version == null || version.isBlank()) {
            throw new BusinessException("法規版本不可為空");
        }
        if (effectiveDate == null) {
            throw new BusinessException("法規生效日不可為空");
        }
        return dao.insert(regulationName, version, effectiveDate,
                applicableYear, policyVersion, transitionNote.trim());
    }
}
