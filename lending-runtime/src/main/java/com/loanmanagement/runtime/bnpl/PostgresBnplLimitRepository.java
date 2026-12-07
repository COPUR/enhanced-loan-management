package com.loanmanagement.runtime.bnpl;

import com.loanmanagement.bnpl.domain.model.BnplLimitId;
import com.loanmanagement.bnpl.domain.model.BnplLimitStatus;
import com.loanmanagement.bnpl.domain.model.MerchantBnplLimit;
import com.loanmanagement.bnpl.domain.port.BnplLimitRepository;
import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import com.loanmanagement.runtime.persistence.SqlConflictSupport;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;

@Repository
@Primary
@DependsOn("lendRuntimeSchemaInitializer")
public class PostgresBnplLimitRepository implements BnplLimitRepository {

    private final JdbcTemplate jdbcTemplate;

    public PostgresBnplLimitRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public MerchantBnplLimit save(MerchantBnplLimit limit) {
        int updated = jdbcTemplate.update("""
                UPDATE lend_bnpl_limits
                SET utilized_minor = ?, status = ?
                WHERE limit_id = ?
                """,
                limit.getUtilizedMinorUnits(),
                limit.getStatus().name(),
                limit.getLimitId().getValue());
        if (updated == 0) {
            String onConflict = SqlConflictSupport.isPostgreSql(jdbcTemplate) ? " ON CONFLICT (limit_id) DO NOTHING" : "";
            jdbcTemplate.update("""
                    INSERT INTO lend_bnpl_limits (
                        limit_id, tenant_id, customer_ref, merchant_id, approved_limit_minor,
                        utilized_minor, currency, max_instalments, status, assigned_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """ + onConflict,
                    limit.getLimitId().getValue(),
                    AuthenticatedCaller.DEFAULT_TENANT,
                    limit.getCustomerRef(),
                    limit.getMerchantId(),
                    limit.getApprovedLimitMinorUnits(),
                    limit.getUtilizedMinorUnits(),
                    limit.getCurrency(),
                    limit.getMaxInstalments(),
                    limit.getStatus().name(),
                    Timestamp.from(limit.getAssignedAt()));
        }
        return limit;
    }

    @Override
    public Optional<MerchantBnplLimit> findById(BnplLimitId limitId) {
        String sql = TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                ? "SELECT * FROM lend_bnpl_limits WHERE limit_id = ?"
                : "SELECT * FROM lend_bnpl_limits WHERE limit_id = ? FOR UPDATE";
        List<MerchantBnplLimit> rows = jdbcTemplate.query(
                sql,
                (rs, rowNum) -> MerchantBnplLimit.rehydrate(
                        BnplLimitId.of(rs.getString("limit_id")),
                        rs.getString("customer_ref"),
                        rs.getString("merchant_id"),
                        rs.getLong("approved_limit_minor"),
                        rs.getLong("utilized_minor"),
                        rs.getString("currency"),
                        rs.getInt("max_instalments"),
                        BnplLimitStatus.valueOf(rs.getString("status")),
                        rs.getTimestamp("assigned_at").toInstant()),
                limitId.getValue());
        return rows.stream().findFirst();
    }

    @Override
    public List<MerchantBnplLimit> findAll() {
        return jdbcTemplate.query(
                "SELECT * FROM lend_bnpl_limits ORDER BY assigned_at",
                (rs, rowNum) -> MerchantBnplLimit.rehydrate(
                        BnplLimitId.of(rs.getString("limit_id")),
                        rs.getString("customer_ref"),
                        rs.getString("merchant_id"),
                        rs.getLong("approved_limit_minor"),
                        rs.getLong("utilized_minor"),
                        rs.getString("currency"),
                        rs.getInt("max_instalments"),
                        BnplLimitStatus.valueOf(rs.getString("status")),
                        rs.getTimestamp("assigned_at").toInstant()));
    }
}
