package com.loanmanagement.runtime.disbursement.validation;

import com.loanmanagement.runtime.disbursement.audit.AuditChainVerificationReport;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditConflictException;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditReceipt;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditStore;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditTrailService;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Single-domain BIAN loan disbursement validation guard service.
 * Enforces fail-closed input validation before delegating to the tenant-scoped
 * idempotency guard, hash-chained audit trail, and ledger reconciliation service.
 */
public class DisbursementValidationGuardService {

    private final DisbursementInputValidator validator;
    private final DisbursementAuditTrailService auditTrailService;
    private final Map<String, String> validatedFingerprintByTenantIdemKey = new ConcurrentHashMap<>();

    public DisbursementValidationGuardService(DisbursementAuditStore store, Clock clock) {
        this(store, DisbursementValidationPolicy.defaultPolicy(), clock);
    }

    public DisbursementValidationGuardService(
            DisbursementAuditStore store,
            DisbursementValidationPolicy policy,
            Clock clock
    ) {
        Objects.requireNonNull(store, "store must not be null");
        Objects.requireNonNull(policy, "policy must not be null");
        Objects.requireNonNull(clock, "clock must not be null");
        this.validator = new DisbursementInputValidator(policy, clock);
        this.auditTrailService = new DisbursementAuditTrailService(store, clock);
    }

    @Transactional(rollbackFor = Exception.class)
    public synchronized ValidatedDisbursementReceipt validateAndDisburse(RawDisbursementCommand rawCommand) {
        ValidatedDisbursementCommand validated = validator.validate(rawCommand);

        String bindingKey = validated.tenantId() + ":" + validated.idempotencyKey();
        String existingFingerprint = validatedFingerprintByTenantIdemKey.get(bindingKey);
        if (existingFingerprint != null && !existingFingerprint.equals(validated.commandFingerprint())) {
            throw new DisbursementAuditConflictException(
                    "Idempotency key reused with conflicting validated command payload: " + validated.idempotencyKey()
            );
        }

        DisbursementAuditReceipt auditReceipt =
                auditTrailService.recordAndExecuteDisbursement(validated.toAuditRequest());
        validatedFingerprintByTenantIdemKey.putIfAbsent(bindingKey, validated.commandFingerprint());

        return new ValidatedDisbursementReceipt(
                auditReceipt,
                validated.beneficiaryIban(),
                validated.requestedValueDate(),
                validated.commandFingerprint()
        );
    }

    @Transactional(readOnly = true)
    public AuditChainVerificationReport verifyDisbursementReconciliation(UUID tenantId, UUID loanId) {
        return auditTrailService.verifyAuditTrailAndReconcile(tenantId, loanId);
    }
}
