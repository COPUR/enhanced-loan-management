package com.loanmanagement.runtime.feewaiver;

import java.math.BigDecimal;

public record FeeWaiverResult(
        String loanId,
        BigDecimal waivedAmount,
        BigDecimal remainingFee,
        long newVersion,
        String outboxEventType) {
}
