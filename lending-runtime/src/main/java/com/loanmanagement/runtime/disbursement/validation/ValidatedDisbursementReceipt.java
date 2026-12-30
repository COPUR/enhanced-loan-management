package com.loanmanagement.runtime.disbursement.validation;

import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditReceipt;

import java.time.LocalDate;
import java.util.Objects;

/**
 * Auditable disbursement receipt enriched with validated beneficiary IBAN,
 * value date, and canonical SHA-256 command fingerprint.
 */
public record ValidatedDisbursementReceipt(
        DisbursementAuditReceipt auditReceipt,
        String beneficiaryIban,
        LocalDate valueDate,
        String commandFingerprint
) {
    public ValidatedDisbursementReceipt {
        Objects.requireNonNull(auditReceipt, "auditReceipt must not be null");
        Objects.requireNonNull(beneficiaryIban, "beneficiaryIban must not be null");
        Objects.requireNonNull(valueDate, "valueDate must not be null");
        Objects.requireNonNull(commandFingerprint, "commandFingerprint must not be null");
    }

    public boolean replayed() {
        return auditReceipt.replayed();
    }
}
