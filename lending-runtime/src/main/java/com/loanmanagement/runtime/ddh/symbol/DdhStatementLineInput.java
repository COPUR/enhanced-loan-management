package com.loanmanagement.runtime.ddh.symbol;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Input line item for issuing an ISO 4217 AED Digital Dirham wallet statement.
 */
public record DdhStatementLineInput(
        String entryRef,
        String description,
        BigDecimal signedAmount,
        String currency,
        Instant postedAt
) {
}
