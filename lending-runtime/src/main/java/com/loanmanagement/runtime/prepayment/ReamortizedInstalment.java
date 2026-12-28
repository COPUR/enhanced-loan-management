package com.loanmanagement.runtime.prepayment;

import java.math.BigDecimal;
import java.time.LocalDate;

public record ReamortizedInstalment(
        int instalmentNumber,
        LocalDate dueDate,
        BigDecimal principalAmount,
        BigDecimal interestAmount,
        BigDecimal totalAmount) {
}
