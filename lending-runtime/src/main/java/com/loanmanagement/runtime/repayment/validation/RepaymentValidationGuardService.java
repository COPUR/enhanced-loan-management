package com.loanmanagement.runtime.repayment.validation;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditConflictException;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditReceipt;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditVerificationReport;
import com.loanmanagement.runtime.repayment.audit.RepaymentReconciliationAuditTrailService;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Single-domain BIAN loan repayment schedule reconciliation input validation guard service.
 * Enforces fail-closed input validation and validated replay fingerprint parity before delegating
 * to the tenant-scoped repayment allocation, principal-interest balance check, hash-chained audit
 * trail, and transactional outbox service.
 */
public class RepaymentValidationGuardService {

    private final RepaymentInputValidator validator;
    private final RepaymentReconciliationAuditTrailService auditTrailService;
    private final Map<String, String> validatedFingerprintByTenantIdemKey = new ConcurrentHashMap<>();

    public RepaymentValidationGuardService(RepaymentAuditStore store, Clock clock) {
        this(store, RepaymentValidationPolicy.defaultPolicy(), clock);
    }

    public RepaymentValidationGuardService(
            RepaymentAuditStore store,
            RepaymentValidationPolicy policy,
            Clock clock
    ) {
        Objects.requireNonNull(store, "store must not be null");
        Objects.requireNonNull(policy, "policy must not be null");
        Objects.requireNonNull(clock, "clock must not be null");
        this.validator = new RepaymentInputValidator(policy, clock);
        this.auditTrailService = new RepaymentReconciliationAuditTrailService(store, clock);
    }

    @Transactional(rollbackFor = Exception.class)
    public synchronized ValidatedRepaymentReceipt validateAndApplyRepayment(RawRepaymentCommand rawCommand) {
        ValidatedRepaymentCommand validated = validator.validate(rawCommand);

        String bindingKey = validated.tenantId() + ":" + validated.idempotencyKey();
        String existingFingerprint = validatedFingerprintByTenantIdemKey.get(bindingKey);
        if (existingFingerprint != null && !existingFingerprint.equals(validated.commandFingerprint())) {
            throw new RepaymentAuditConflictException(
                    "Idempotency key reused with conflicting validated repayment command payload: "
                            + validated.idempotencyKey()
            );
        }

        RepaymentAuditReceipt auditReceipt =
                auditTrailService.recordAndApplyRepayment(validated.toAuditRequest());
        validatedFingerprintByTenantIdemKey.putIfAbsent(bindingKey, validated.commandFingerprint());

        return new ValidatedRepaymentReceipt(
                auditReceipt,
                validated.paymentChannel(),
                validated.payerReference(),
                validated.valueDate(),
                validated.commandFingerprint()
        );
    }

    @Transactional(readOnly = true)
    public RepaymentAuditVerificationReport verifyRepaymentReconciliation(UUID tenantId, UUID loanId) {
        return auditTrailService.verifyAuditTrailAndReconcile(tenantId, loanId);
    }
}
