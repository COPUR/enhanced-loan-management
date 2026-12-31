package com.loanmanagement.runtime.ddh.symbol;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence port for ELMS-71 Digital Dirham statements, idempotency, hash-chained audit entries, and outbox.
 */
public interface DdhDirhamSymbolStore {

    Optional<DdhStatementRecord> findStatement(UUID tenantId, UUID statementId);

    List<DdhStatementRecord> findStatementsByHolder(UUID tenantId, UUID holderId, int limit);

    default List<DdhStatementRecord> findStatementsByHolder(UUID tenantId, UUID holderId) {
        return findStatementsByHolder(tenantId, holderId, 100);
    }

    boolean existsStatementAnyTenant(UUID statementId);

    Optional<StoredSymbolIdempotency> findIdempotency(UUID tenantId, String idempotencyKey);

    List<DdhSymbolAuditEntry> findAuditEntries(UUID tenantId, UUID holderId);

    List<DdhSymbolOutboxEvent> findOutboxEvents(UUID tenantId);

    void commitTransition(
            DdhStatementRecord statement,
            DdhSymbolAuditEntry auditEntry,
            DdhSymbolOutboxEvent outboxEvent,
            StoredSymbolIdempotency idempotency
    );

    record StoredSymbolIdempotency(
            UUID tenantId,
            String idempotencyKey,
            String commandFingerprint,
            DdhStatementReceipt receipt
    ) {
    }
}
