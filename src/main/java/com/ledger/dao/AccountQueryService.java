package com.ledger.dao;

import com.ledger.model.Account;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

/**
 * 會計科目查詢面（read side）：依代號／ID／全部查詢。
 *
 * <p>由 {@link AccountDao} 實作。只依賴科目查詢的服務
 * （{@link com.ledger.service.TaxService}、
 * {@link com.ledger.service.AdjustmentService}、
 * {@link com.ledger.service.VoucherService} 的科目可用性檢查）
 * 改為依賴本介面，不再直接依賴具體的 {@code AccountDao}。
 * 寫入面（create／update）仍留在 {@code AccountDao}，不在本介面範圍內。</p>
 */
public interface AccountQueryService {

    List<Account> findAll() throws SQLException;

    List<Account> findAll(Connection conn) throws SQLException;

    Optional<Account> findById(long id) throws SQLException;

    Optional<Account> findById(Connection conn, long id) throws SQLException;

    Optional<Account> findByCode(String code) throws SQLException;

    Optional<Account> findByCode(Connection conn, String code) throws SQLException;
}
