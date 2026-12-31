package com.loanmanagement.runtime.ddh.symbol;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Rendered statement line item preserving ISO 4217 AED alongside official Dirham display metadata.
 */
public record DdhStatementLineView(
        int lineNumber,
        String entryRef,
        String description,
        BigDecimal amount,
        String currency,
        DirhamRenderedAmount display,
        Instant postedAt
) {
}
