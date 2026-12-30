package com.loanmanagement.runtime.repayment.validation;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditReceipt;

import java.time.LocalDate;
import java.util.Objects;

/**
 * Result of executing or replaying a validated and audited loan repayment allocation.
 */
public record ValidatedRepaymentReceipt(
        RepaymentAuditReceipt auditReceipt,
        String paymentChannel,
        LocalDate paymentValueDate,
        String commandFingerprint
) {
    public ValidatedRepaymentReceipt {
        Objects.requireNonNull(auditReceipt, "auditReceipt must not be null");
        Objects.requireNonNull(paymentChannel, "paymentChannel must not be null");
        Objects.requireNonNull(paymentValueDate, "paymentValueDate must not be null");
        Objects.requireNonNull(commandFingerprint, "commandFingerprint must not be null");
    }

    public boolean replayed() {
        return auditReceipt.replayed();
    }
}
