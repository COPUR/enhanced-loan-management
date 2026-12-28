package com.loanmanagement.runtime.prepayment;

import jakarta.persistence.Version;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public record LoanScheduleRecord(
        UUID tenantId,
        String loanId,
        BigDecimal remainingPrincipal,
        BigDecimal annualInterestRate,
        int remainingInstalments,
        LocalDate nextDueDate,
        @Version long version,
        List<ReamortizedInstalment> schedule) {
}
