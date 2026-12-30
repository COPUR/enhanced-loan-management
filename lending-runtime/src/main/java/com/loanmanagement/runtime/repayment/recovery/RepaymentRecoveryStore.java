package com.loanmanagement.runtime.repayment.recovery;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence port for tenant-scoped repayment reconciliation recovery records, append-only attempt trails,
 * dead-letter queue entries, and recovery transactional outbox events.
 */
public interface RepaymentRecoveryStore {

    Optional<RepaymentRecoveryRecord> findByIdempotencyKey(UUID tenantId, String idempotencyKey);

    Optional<RepaymentRecoveryRecord> findRecovery(UUID tenantId, UUID recoveryId);

    boolean existsRecoveryInAnyTenant(UUID recoveryId);

    Optional<RepaymentRecoveryDeadLetterRecord> findDeadLetter(UUID tenantId, UUID deadLetterId);

    boolean existsDeadLetterInAnyTenant(UUID deadLetterId);

    List<RepaymentRecoveryDeadLetterRecord> findDeadLetters(UUID tenantId);

    List<RepaymentRecoveryAttempt> findAttempts(UUID tenantId, UUID recoveryId);

    List<RepaymentRecoveryOutboxEvent> findOutboxEvents(UUID tenantId);

    void commitRecoveryStateAtomically(
            RepaymentRecoveryRecord record,
            List<RepaymentRecoveryAttempt> newAttempts,
            RepaymentRecoveryDeadLetterRecord deadLetterOrNull,
            RepaymentRecoveryOutboxEvent outboxEvent
    );
}
