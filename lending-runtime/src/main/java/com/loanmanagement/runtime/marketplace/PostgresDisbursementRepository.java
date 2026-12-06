package com.loanmanagement.runtime.marketplace;

import com.loanmanagement.marketplace.domain.model.LoanDisbursement;
import com.loanmanagement.marketplace.domain.port.DisbursementRepository;
import com.loanmanagement.runtime.persistence.SqlConflictSupport;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;

@Repository
@Primary
@DependsOn("lendRuntimeSchemaInitializer")
public class PostgresDisbursementRepository implements DisbursementRepository {

    private final JdbcTemplate jdbcTemplate;

    public PostgresDisbursementRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public LoanDisbursement save(LoanDisbursement disbursement) {
        int updated = jdbcTemplate.update("""
                UPDATE lend_marketplace_disbursements
                SET status = ?, compensation_ref = ?, occurred_at = ?
                WHERE disbursement_id = ?
                """,
                disbursement.getStatus().name(),
                disbursement.getCompensationRef(),
                Timestamp.from(disbursement.getOccurredAt()),
                disbursement.getDisbursementId());
        if (updated == 0) {
            String onConflict = SqlConflictSupport.isPostgreSql(jdbcTemplate)
                    ? " ON CONFLICT (disbursement_id) DO NOTHING" : "";
            jdbcTemplate.update("""
                    INSERT INTO lend_marketplace_disbursements (
                        disbursement_id, request_id, offer_id, bank_code, wallet_id, amount_minor,
                        currency, bank_channel_ref, status, compensation_ref, occurred_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """ + onConflict,
                    disbursement.getDisbursementId(),
                    disbursement.getRequestId().getValue(),
                    disbursement.getOfferId().getValue(),
                    disbursement.getBankCode().name(),
                    disbursement.getWalletId(),
                    disbursement.getAmountMinorUnits(),
                    disbursement.getCurrency(),
                    disbursement.getBankChannelRef(),
                    disbursement.getStatus().name(),
                    disbursement.getCompensationRef(),
                    Timestamp.from(disbursement.getOccurredAt()));
        }
        return disbursement;
    }
}
