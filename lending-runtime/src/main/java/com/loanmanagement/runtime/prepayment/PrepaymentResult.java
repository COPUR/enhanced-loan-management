package com.loanmanagement.runtime.prepayment;

import java.math.BigDecimal;
import java.util.List;

public record PrepaymentResult(
        String loanId,
        BigDecimal prepaymentAmount,
        BigDecimal remainingPrincipal,
        long newVersion,
        List<ReamortizedInstalment> schedule,
        String outboxEventType) {
}
