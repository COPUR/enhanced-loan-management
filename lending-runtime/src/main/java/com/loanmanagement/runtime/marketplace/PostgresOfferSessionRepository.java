package com.loanmanagement.runtime.marketplace;

import com.loanmanagement.marketplace.domain.model.BankCode;
import com.loanmanagement.marketplace.domain.model.LoanOfferSession;
import com.loanmanagement.marketplace.domain.model.LoanRequestId;
import com.loanmanagement.marketplace.domain.model.OfferId;
import com.loanmanagement.marketplace.domain.model.OfferRequestStatus;
import com.loanmanagement.marketplace.domain.model.OfferStatus;
import com.loanmanagement.marketplace.domain.model.PartnerBankOffer;
import com.loanmanagement.marketplace.domain.model.TurkishTaxBreakdown;
import com.loanmanagement.marketplace.domain.port.OfferSessionRepository;
import com.loanmanagement.runtime.persistence.SqlConflictSupport;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;

@Repository
@Primary
@DependsOn("lendRuntimeSchemaInitializer")
public class PostgresOfferSessionRepository implements OfferSessionRepository {

    private final JdbcTemplate jdbcTemplate;

    public PostgresOfferSessionRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public LoanOfferSession save(LoanOfferSession session) {
        String requestId = session.getRequestId().getValue();
        int updated = jdbcTemplate.update(
                "UPDATE lend_marketplace_sessions SET status = ? WHERE request_id = ?",
                session.getStatus().name(),
                requestId);
        boolean pg = SqlConflictSupport.isPostgreSql(jdbcTemplate);
        if (updated == 0) {
            String onConflict = pg ? " ON CONFLICT (request_id) DO NOTHING" : "";
            jdbcTemplate.update("""
                    INSERT INTO lend_marketplace_sessions (
                        request_id, customer_ref, wallet_id, requested_amount_minor, currency,
                        requested_term_months, status, created_at, pre_limit_expires_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """ + onConflict,
                    requestId,
                    session.getCustomerRef(),
                    session.getWalletId(),
                    session.getRequestedAmountMinorUnits(),
                    session.getCurrency(),
                    session.getRequestedTermMonths(),
                    session.getStatus().name(),
                    Timestamp.from(session.getCreatedAt()),
                    Timestamp.from(session.getPreLimitExpiresAt()));
        }

        List<PartnerBankOffer> offers = session.getOffers();
        for (int i = 0; i < offers.size(); i++) {
            PartnerBankOffer offer = offers.get(i);
            int offerUpdated = jdbcTemplate.update(
                    "UPDATE lend_marketplace_offers SET status = ?, rank_order = ? WHERE offer_id = ?",
                    offer.getStatus().name(),
                    i,
                    offer.getOfferId().getValue());
            if (offerUpdated == 0) {
                String offerConflict = pg ? " ON CONFLICT (offer_id) DO NOTHING" : "";
                TurkishTaxBreakdown tax = offer.getTaxBreakdown();
                jdbcTemplate.update("""
                        INSERT INTO lend_marketplace_offers (
                            offer_id, request_id, rank_order, bank_code, bank_name, principal_minor,
                            currency, term_months, nominal_annual_rate_bps, bsmv_minor, kkdf_minor,
                            bsmv_rate_bps, kkdf_rate_bps, effective_annual_apr_bps, total_interest_minor,
                            monthly_installment_minor, total_repayment_minor, expires_at, status
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """ + offerConflict,
                        offer.getOfferId().getValue(),
                        requestId,
                        i,
                        offer.getBankCode().name(),
                        offer.getBankName(),
                        offer.getPrincipalMinorUnits(),
                        offer.getCurrency(),
                        offer.getTermMonths(),
                        offer.getNominalAnnualRateBps(),
                        tax.bsmvMinorUnits(),
                        tax.kkdfMinorUnits(),
                        tax.bsmvRateBps(),
                        tax.kkdfRateBps(),
                        tax.effectiveAnnualAprBps(),
                        tax.totalInterestMinorUnits(),
                        tax.monthlyInstallmentMinorUnits(),
                        tax.totalRepaymentMinorUnits(),
                        Timestamp.from(offer.getExpiresAt()),
                        offer.getStatus().name());
            }
        }
        return session;
    }

    @Override
    public Optional<LoanOfferSession> findById(LoanRequestId requestId) {
        String forUpdate = (!TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                && TransactionSynchronizationManager.isActualTransactionActive())
                ? " FOR UPDATE"
                : "";
        List<LoanOfferSession> sessions = jdbcTemplate.query(
                "SELECT * FROM lend_marketplace_sessions WHERE request_id = ?" + forUpdate,
                this::mapSessionRow,
                requestId.getValue());
        return sessions.stream().findFirst();
    }

    @Override
    public List<LoanOfferSession> findAllOpen() {
        return jdbcTemplate.query(
                "SELECT * FROM lend_marketplace_sessions WHERE status = 'OPEN' ORDER BY created_at",
                this::mapSessionRow);
    }

    private LoanOfferSession mapSessionRow(ResultSet rs, int rowNum) throws SQLException {
        String reqId = rs.getString("request_id");
        List<PartnerBankOffer> offers = jdbcTemplate.query(
                "SELECT * FROM lend_marketplace_offers WHERE request_id = ? ORDER BY rank_order ASC, offer_id ASC",
                (ors, idx) -> PartnerBankOffer.rehydrate(
                        OfferId.of(ors.getString("offer_id")),
                        BankCode.valueOf(ors.getString("bank_code")),
                        ors.getString("bank_name"),
                        ors.getLong("principal_minor"),
                        ors.getString("currency"),
                        ors.getInt("term_months"),
                        ors.getInt("nominal_annual_rate_bps"),
                        new TurkishTaxBreakdown(
                                ors.getLong("bsmv_minor"),
                                ors.getLong("kkdf_minor"),
                                ors.getInt("bsmv_rate_bps"),
                                ors.getInt("kkdf_rate_bps"),
                                ors.getInt("effective_annual_apr_bps"),
                                ors.getLong("total_interest_minor"),
                                ors.getLong("monthly_installment_minor"),
                                ors.getLong("total_repayment_minor")),
                        ors.getTimestamp("expires_at").toInstant(),
                        OfferStatus.valueOf(ors.getString("status"))),
                reqId);

        return LoanOfferSession.rehydrate(
                LoanRequestId.of(reqId),
                rs.getString("customer_ref"),
                rs.getString("wallet_id"),
                rs.getLong("requested_amount_minor"),
                rs.getString("currency"),
                rs.getInt("requested_term_months"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("pre_limit_expires_at").toInstant(),
                OfferRequestStatus.valueOf(rs.getString("status")),
                offers);
    }
}
