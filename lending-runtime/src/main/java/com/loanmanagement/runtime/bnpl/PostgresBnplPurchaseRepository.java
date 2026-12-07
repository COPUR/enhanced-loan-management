package com.loanmanagement.runtime.bnpl;

import com.loanmanagement.bnpl.domain.model.BnplFundingRail;
import com.loanmanagement.bnpl.domain.model.BnplInstalment;
import com.loanmanagement.bnpl.domain.model.BnplInstalmentStatus;
import com.loanmanagement.bnpl.domain.model.BnplLimitId;
import com.loanmanagement.bnpl.domain.model.BnplPurchase;
import com.loanmanagement.bnpl.domain.model.BnplPurchaseId;
import com.loanmanagement.bnpl.domain.port.BnplPurchaseRepository;
import com.loanmanagement.runtime.persistence.SqlConflictSupport;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;

@Repository
@Primary
@DependsOn("lendRuntimeSchemaInitializer")
public class PostgresBnplPurchaseRepository implements BnplPurchaseRepository {

    private final JdbcTemplate jdbcTemplate;

    public PostgresBnplPurchaseRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public BnplPurchase save(BnplPurchase purchase) {
        int updated = jdbcTemplate.update(
                "UPDATE lend_bnpl_purchases SET funding_rail = ?, funding_ref = ? WHERE purchase_id = ?",
                purchase.getFundingRail().name(),
                purchase.getFundingRef(),
                purchase.getPurchaseId().getValue());
        boolean pg = SqlConflictSupport.isPostgreSql(jdbcTemplate);
        if (updated == 0) {
            String onConflict = pg ? " ON CONFLICT (purchase_id) DO NOTHING" : "";
            jdbcTemplate.update("""
                    INSERT INTO lend_bnpl_purchases (
                        purchase_id, limit_id, merchant_id, order_id, principal_minor,
                        currency, instalments_count, funding_rail, funding_ref, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """ + onConflict,
                    purchase.getPurchaseId().getValue(),
                    purchase.getLimitId().getValue(),
                    purchase.getMerchantId(),
                    purchase.getOrderId(),
                    purchase.getPrincipalMinorUnits(),
                    purchase.getCurrency(),
                    purchase.getInstalmentsCount(),
                    purchase.getFundingRail().name(),
                    purchase.getFundingRef(),
                    Timestamp.from(purchase.getCreatedAt()));
        }
        for (BnplInstalment inst : purchase.getSchedule()) {
            int instUpdated = jdbcTemplate.update("""
                    UPDATE lend_bnpl_instalments
                    SET status = ?, retry_attempt = ?, collection_ref = ?, last_failure_reason = ?,
                        next_retry_at = ?, updated_at = ?
                    WHERE purchase_id = ? AND instalment_no = ?
                    """,
                    inst.getStatus().name(),
                    inst.getRetryAttempt(),
                    inst.getCollectionRef(),
                    inst.getLastFailureReason(),
                    inst.getNextRetryAtUtc() != null ? Timestamp.from(inst.getNextRetryAtUtc()) : null,
                    Timestamp.from(inst.getUpdatedAt()),
                    purchase.getPurchaseId().getValue(),
                    inst.getInstalmentNumber());
            if (instUpdated == 0) {
                String instConflict = pg ? " ON CONFLICT (purchase_id, instalment_no) DO NOTHING" : "";
                jdbcTemplate.update("""
                        INSERT INTO lend_bnpl_instalments (
                            purchase_id, instalment_no, due_date, amount_minor, status, retry_attempt,
                            collection_ref, last_failure_reason, next_retry_at, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """ + instConflict,
                        purchase.getPurchaseId().getValue(),
                        inst.getInstalmentNumber(),
                        Date.valueOf(inst.getDueDate()),
                        inst.getAmountMinorUnits(),
                        inst.getStatus().name(),
                        inst.getRetryAttempt(),
                        inst.getCollectionRef(),
                        inst.getLastFailureReason(),
                        inst.getNextRetryAtUtc() != null ? Timestamp.from(inst.getNextRetryAtUtc()) : null,
                        Timestamp.from(inst.getUpdatedAt()));
            }
        }
        return purchase;
    }

    @Override
    public List<BnplPurchase> findAll() {
        return jdbcTemplate.query(
                "SELECT * FROM lend_bnpl_purchases ORDER BY created_at",
                this::mapPurchaseRow);
    }

    @Override
    public Optional<BnplPurchase> findById(BnplPurchaseId purchaseId) {
        if (purchaseId == null) {
            return Optional.empty();
        }
        List<BnplPurchase> rows = jdbcTemplate.query(
                "SELECT * FROM lend_bnpl_purchases WHERE purchase_id = ?",
                this::mapPurchaseRow,
                purchaseId.getValue());
        return rows.stream().findFirst();
    }

    @Override
    public List<BnplPurchase> findByLimitId(BnplLimitId limitId) {
        if (limitId == null) {
            return List.of();
        }
        return jdbcTemplate.query(
                "SELECT * FROM lend_bnpl_purchases WHERE limit_id = ? ORDER BY created_at",
                this::mapPurchaseRow,
                limitId.getValue());
    }

    private BnplPurchase mapPurchaseRow(ResultSet rs, int rowNum) throws SQLException {
        String purchaseId = rs.getString("purchase_id");
        List<BnplInstalment> schedule = jdbcTemplate.query(
                "SELECT * FROM lend_bnpl_instalments WHERE purchase_id = ? ORDER BY instalment_no",
                (irs, idx) -> {
                    Timestamp nextRetry = irs.getTimestamp("next_retry_at");
                    return BnplInstalment.rehydrate(
                            irs.getInt("instalment_no"),
                            irs.getDate("due_date").toLocalDate(),
                            irs.getLong("amount_minor"),
                            BnplInstalmentStatus.valueOf(irs.getString("status")),
                            irs.getInt("retry_attempt"),
                            irs.getString("collection_ref"),
                            irs.getString("last_failure_reason"),
                            nextRetry != null ? nextRetry.toInstant() : null,
                            irs.getTimestamp("updated_at").toInstant());
                },
                purchaseId);
        return BnplPurchase.rehydrate(
                BnplPurchaseId.of(purchaseId),
                BnplLimitId.of(rs.getString("limit_id")),
                rs.getString("merchant_id"),
                rs.getString("order_id"),
                rs.getLong("principal_minor"),
                rs.getString("currency"),
                rs.getInt("instalments_count"),
                BnplFundingRail.valueOf(rs.getString("funding_rail")),
                rs.getString("funding_ref"),
                rs.getTimestamp("created_at").toInstant(),
                schedule);
    }
}
