package com.loanmanagement.runtime.persistence;

import jakarta.persistence.OptimisticLockException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * RULE-BIAN-01 & RULE-DB-12 persistence helper for lending-runtime:
 * claims pending outbox batches with SELECT ... FOR UPDATE SKIP LOCKED and
 * updates versioned aggregates with optimistic locking.
 */
@Component
public class PostgresOutboxRelay {

    private static final String CLAIM_PENDING_SQL = """
            SELECT event_id
            FROM lend_outbox_events
            WHERE published_at IS NULL
              AND claimed_by IS NULL
              AND dead_lettered = FALSE
            ORDER BY occurred_at ASC
            LIMIT ?
            FOR UPDATE SKIP LOCKED
            """;

    private static final String MARK_CLAIMED_SQL =
            "UPDATE lend_outbox_events SET claimed_by = ? WHERE event_id = ?";

    private static final String OPTIMISTIC_UPDATE_WALLET_SQL =
            "UPDATE lend_wallets SET balance_minor_units = ?, version = version + 1 WHERE wallet_id = ? AND version = ?";

    private final JdbcTemplate jdbcTemplate;

    public PostgresOutboxRelay(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    @Transactional
    public List<String> claimNextBatch(String workerId, int batchSize) {
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId must not be blank");
        }
        if (batchSize <= 0) {
            return List.of();
        }
        List<String> claimed = new ArrayList<>(jdbcTemplate.query(
                CLAIM_PENDING_SQL,
                (rs, rowNum) -> rs.getString("event_id"),
                batchSize));
        for (String eventId : claimed) {
            jdbcTemplate.update(MARK_CLAIMED_SQL, workerId, eventId);
        }
        return List.copyOf(claimed);
    }

    @Transactional
    public long saveWalletBalanceWithOptimisticLock(String walletId, long expectedVersion, long newBalanceMinor) {
        if (walletId == null || walletId.isBlank()) {
            throw new IllegalArgumentException("walletId must not be blank");
        }
        int updated = jdbcTemplate.update(
                OPTIMISTIC_UPDATE_WALLET_SQL,
                newBalanceMinor,
                walletId,
                expectedVersion);
        if (updated == 0) {
            throw new OptimisticLockException(
                    "Stale version " + expectedVersion + " for wallet " + walletId);
        }
        return expectedVersion + 1;
    }
}
