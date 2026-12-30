package com.loanmanagement.runtime.disbursement.recovery;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Tenant-isolated persistence port for loan disbursement recovery records, append-only attempt trails,
 * dead-letter quarantine entries, and transactional outbox events.
 */
public interface DisbursementRecoveryStore {

    Optional<DisbursementRecoveryRecord> findByIdempotencyKey(UUID tenantId, String idempotencyKey);

    Optional<DisbursementRecoveryRecord> findRecovery(UUID tenantId, UUID recoveryId);

    boolean existsRecoveryInAnyTenant(UUID recoveryId);

    Optional<DisbursementRecoveryDeadLetterRecord> findDeadLetter(UUID tenantId, UUID deadLetterId);

    boolean existsDeadLetterInAnyTenant(UUID deadLetterId);

    List<DisbursementRecoveryDeadLetterRecord> findDeadLetters(UUID tenantId);

    List<DisbursementRecoveryAttempt> findAttempts(UUID tenantId, UUID recoveryId);

    List<DisbursementRecoveryOutboxEvent> findOutboxEvents(UUID tenantId);

    void commitRecoveryStateAtomically(
            DisbursementRecoveryRecord record,
            List<DisbursementRecoveryAttempt> newAttempts,
            DisbursementRecoveryDeadLetterRecord deadLetterOrNull,
            DisbursementRecoveryOutboxEvent outboxEvent
    );
}
