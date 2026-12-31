package com.loanmanagement.runtime.ddh.multiwallet;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Storage port for Digital Dirham multi-wallet Control Records, idempotency fingerprints,
 * append-only holder audit entries, and transactional outbox records.
 *
 * <p>All holder lookups operate as single bounded batch reads (no per-wallet N+1 queries)
 * within configured query-count and page-size I/O budgets.</p>
 */
public interface DdhMultiWalletStore {

    Optional<StoredDdhIdempotency> findIdempotency(UUID tenantId, String idempotencyKey);

    Optional<DdhWalletRecord> findWallet(UUID tenantId, UUID walletId);

    boolean existsWalletAnyTenant(UUID walletId);

    List<DdhWalletRecord> findWalletsByHolder(UUID tenantId, UUID holderId, int limit);

    default List<DdhWalletRecord> findWalletsByHolder(UUID tenantId, UUID holderId) {
        return findWalletsByHolder(tenantId, holderId, DdhMultiWalletPolicy.defaults().maxQueryPageSize());
    }

    List<DdhWalletAuditEntry> findAuditEntries(UUID tenantId, UUID holderId);

    List<DdhMultiWalletOutboxEvent> findOutboxEvents(UUID tenantId);

    void commitTransition(
            DdhWalletRecord walletRecord,
            DdhWalletAuditEntry auditEntry,
            DdhMultiWalletOutboxEvent outboxEvent,
            StoredDdhIdempotency idempotencyRecord
    );

    record StoredDdhIdempotency(
            UUID tenantId,
            String idempotencyKey,
            String commandFingerprint,
            DdhWalletReceipt receipt
    ) {
    }
}
