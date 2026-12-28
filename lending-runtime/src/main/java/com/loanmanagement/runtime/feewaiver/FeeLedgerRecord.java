package com.loanmanagement.runtime.feewaiver;

import jakarta.persistence.Version;

import java.math.BigDecimal;
import java.util.UUID;

public record FeeLedgerRecord(
        UUID tenantId,
        String loanId,
        BigDecimal outstandingFee,
        BigDecimal tenantWaiverPolicyLimit,
        @Version long version) {
}
