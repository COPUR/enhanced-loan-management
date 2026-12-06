package com.loanmanagement.runtime.marketplace;

import com.loanmanagement.marketplace.application.exception.DisclosureRequiredException;
import com.loanmanagement.marketplace.application.port.MarketplaceDisclosurePort;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@Primary
@DependsOn("lendRuntimeSchemaInitializer")
public class PostgresMarketplaceDisclosureAdapter implements MarketplaceDisclosurePort {

    private final JdbcTemplate jdbcTemplate;

    public PostgresMarketplaceDisclosureAdapter(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void verifyDisclosurePresent(
            String requestId,
            String offerId,
            String customerRef,
            String currency,
            long principalMinorUnits,
            int termMonths,
            int nominalAnnualRateBps) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM lend_disclosures
                WHERE offer_ref = ? AND customer_ref = ? AND currency = ?
                  AND principal_minor = ? AND term_months = ?
                """,
                Integer.class,
                offerId,
                customerRef,
                currency,
                principalMinorUnits,
                termMonths);
        if (count == null || count == 0) {
            throw new DisclosureRequiredException(
                    "Pre-contract BSMV/KKDF disclosure required for offer " + offerId + " before acceptance");
        }
    }
}
