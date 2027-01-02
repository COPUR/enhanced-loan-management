package com.loanmanagement.runtime.repayment.validation;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditReceipt;

import java.time.LocalDate;
import java.util.Objects;

/**
 * Validated repayment execution receipt combining the atomic repayment reconciliation audit receipt
 * with the validated channel, payer reference, value date, and canonical command SHA-256 fingerprint.
 */
public record ValidatedRepaymentReceipt(
        RepaymentAuditReceipt auditReceipt,
        String paymentChannel,
        String payerReference,
        LocalDate valueDate,
        String commandFingerprint
) {
    public ValidatedRepaymentReceipt {
        Objects.requireNonNull(auditReceipt, "auditReceipt must not be null");
        Objects.requireNonNull(paymentChannel, "paymentChannel must not be null");
        Objects.requireNonNull(payerReference, "payerReference must not be null");
        Objects.requireNonNull(valueDate, "valueDate must not be null");
        Objects.requireNonNull(commandFingerprint, "commandFingerprint must not be null");
    }

    public boolean replayed() {
        return auditReceipt.replayed();
    }
}
