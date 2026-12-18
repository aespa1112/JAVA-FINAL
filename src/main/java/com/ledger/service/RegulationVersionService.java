package com.ledger.service;

import com.ledger.config.SessionContext;
import com.ledger.dao.RegulationVersionDao;
import com.ledger.dao.RegulationVersionDao.RegulationChangeType;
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
 * <p>P4 結構化過渡欄位（不升 schema）：新登記須提供
 * {@link TransitionDetails}（適用年度、異動類型、官方來源／公告文號），
 * 服務層驗證後以附註式前綴編碼存於 transition_note（見
 * {@link RegulationVersionDao}），適用年度同步寫入既有
 * applicable_year 欄位；自由文字過渡說明仍必填。舊紀錄（種子 v1 等）
 * 無結構化前綴，原文保留可讀、解析為非結構化。異動類型列舉為本系統
 * 登記分類設計，非法規本身之列舉。</p>
 *
 * <p>現行已查證規則登記為 v1（四部法規）；商業會計處理準則另有 R 批
 * （schema v16）依官方本文登記之 v2——2026-07-03 修正（經濟部經商字第
 * 11568001020號令，修正第 15、25、26、33～35、45 條，2028-01-01 施行，
 * 得自願自 2026 會計年度提前適用）。法規版本標籤不驅動程式邏輯：
 * 現行版本取生效日最晚者，v2 登記後即為現行標籤（2028 施行前亦同）。
 * 本服務與文件絕對不發明條文。法條引用只能用已查證的：商會法第 6、10、
 * 11、28、29、34、38 條、營業稅法第 10、19 條、電子會計資料處理辦法
 * 第 3、10、11 條、處理準則第 6、7 條及 2026-07-03 修正第 15、25、26、
 * 33～35、45 條。</p>
 */
public class RegulationVersionService {

    /** 本系統登記的四部法規（v1 種子；處理準則另有 v2，見類別說明）。 */
    public static final List<String> KNOWN_REGULATIONS = List.of(
            "商業會計法", "商業會計處理準則", "營業稅法", "電子會計資料處理辦法");

    /** 適用年度合理範圍（系統驗證，非法規主張；比照附註年度範圍）。 */
    public static final int MIN_APPLICABLE_YEAR = 1900;
    public static final int MAX_APPLICABLE_YEAR = 2100;
    /** 官方來源／公告文號長度上限（字元）。 */
    public static final int MAX_SOURCE_REFERENCE_LENGTH = 200;

    /**
     * 結構化過渡欄位（P4，新登記必填）：
     * <ul>
     *   <li>{@code applicableYear} 適用年度（必填，1900–2100；寫入
     *       既有 applicable_year 欄位）</li>
     *   <li>{@code changeType} 異動類型（必填；本系統登記分類列舉，
     *       非法規列舉）</li>
     *   <li>{@code sourceReference} 官方來源／公告文號（必填，須指向
     *       官方公告本文，如公告字號；不得憑空編造）</li>
     * </ul>
     */
    public record TransitionDetails(Integer applicableYear, RegulationChangeType changeType,
                                    String sourceReference) {}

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

    /** 列出某法規全部歷史版本（生效日降冪，舊版保留）。 */
    public List<RegulationVersion> listHistory(String regulationName) {
        return dao.findHistory(regulationName);
    }

    /** 列出全部法規的現行版本（每法規一列）。 */
    public List<RegulationVersion> listAllCurrent() {
        return dao.findAllCurrent();
    }

    /**
     * 登記新版本（僅 CHECKER，結構化過渡欄位與理由必填，舊版保留）。
     *
     * @param operator       登記人（須為 CHECKER；正式環境以 Session 為準）
     * @param regulationName 法規名稱
     * @param version        新版本（如 "v2"）
     * @param effectiveDate  生效日
     * @param details        結構化過渡欄位（適用年度／異動類型／官方來源，必填）
     * @param policyVersion  對應政策版本（可空）
     * @param transitionNote 自由文字過渡說明（必填；須說明新版依據與異動內容，
     *                       內容須以官方公告本文為準，不得憑空編造）
     */
    public RegulationVersion registerNewVersion(String operator, String regulationName, String version,
                                                LocalDate effectiveDate, TransitionDetails details,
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
        if (details == null) {
            throw new BusinessException("登記法規新版本須提供結構化過渡欄位"
                    + "（適用年度、異動類型、官方來源／公告文號）");
        }
        if (details.changeType() == null) {
            throw new BusinessException("登記法規新版本須選擇異動類型"
                    + "（系統登記分類：首次登記／條文修正／廢止／解釋／勘誤／其他）");
        }
        if (details.applicableYear() == null
                || details.applicableYear() < MIN_APPLICABLE_YEAR
                || details.applicableYear() > MAX_APPLICABLE_YEAR) {
            throw new BusinessException("適用年度必填且須為 " + MIN_APPLICABLE_YEAR
                    + "–" + MAX_APPLICABLE_YEAR + " 的西元年: " + details.applicableYear());
        }
        if (details.sourceReference() == null || details.sourceReference().isBlank()) {
            throw new BusinessException("登記法規新版本須填寫官方來源／公告文號"
                    + "（須以官方公告本文為準，不得憑空編造）");
        }
        if (details.sourceReference().trim().length() > MAX_SOURCE_REFERENCE_LENGTH) {
            throw new BusinessException("官方來源／公告文號過長（上限 "
                    + MAX_SOURCE_REFERENCE_LENGTH + " 字元）");
        }
        String encodedNote = RegulationVersionDao.encodeTransitionNote(
                details.changeType(), details.applicableYear(),
                details.sourceReference(), transitionNote);
        return dao.insert(regulationName, version, effectiveDate,
                details.applicableYear(), policyVersion, encodedNote);
    }
}
