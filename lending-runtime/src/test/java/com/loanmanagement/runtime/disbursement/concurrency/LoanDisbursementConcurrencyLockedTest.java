package com.loanmanagement.runtime.disbursement.concurrency;

import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditEntry;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditLedgerState;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditRequest;
import com.loanmanagement.runtime.disbursement.audit.InMemoryDisbursementAuditStore;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RED-FIRST LOCKED TEST SUITE for ELMS-188 (chmod 444 after RED commit):
 * Loan disbursement idempotency guard and ledger reconciliation: concurrency (follow-up 7).
 */
class LoanDisbursementConcurrencyLockedTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T18:00:00Z"), ZoneOffset.UTC);

    @Test
    void concurrentThunderingHerdWithSameIdempotencyKeyDisbursesExactlyOnceAndReplaysOthers() throws Exception {
        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        DisbursementConcurrencyGuardService service = new DisbursementConcurrencyGuardService(
                store,
                DisbursementConcurrencyPolicy.defaultPolicy(),
                FIXED_CLOCK
        );
        UUID loanId = UUID.randomUUID();
        seedLoan(store, TENANT_A, loanId, new BigDecimal("50000.00"), "AED");

        int threads = 12;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<DisbursementConcurrencyReceipt>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    return service.executeDisbursementConcurrently(new DisbursementAuditRequest(
                            TENANT_A,
                            loanId,
                            "idem-elms-188-herd-001",
                            new BigDecimal("50000.00"),
                            "AED",
                            "owner",
                            "corr-herd-" + idx,
                            0L
                    ));
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<DisbursementConcurrencyReceipt> receipts = new ArrayList<>();
            for (Future<DisbursementConcurrencyReceipt> future : futures) {
                receipts.add(future.get(10, TimeUnit.SECONDS));
            }

            long primaryCount = receipts.stream()
                    .filter(r -> r.outcome() == DisbursementConcurrencyOutcome.EXECUTED_PRIMARY)
                    .count();
            long replayCount = receipts.stream()
                    .filter(r -> r.outcome() == DisbursementConcurrencyOutcome.REPLAYED_IDEMPOTENT)
                    .count();
            Set<UUID> disbursementIds = receipts.stream()
                    .map(r -> r.auditReceipt().disbursementId())
                    .collect(Collectors.toSet());
            Set<Long> fencingTokens = receipts.stream()
                    .map(DisbursementConcurrencyReceipt::fencingToken)
                    .collect(Collectors.toSet());

            assertThat(primaryCount).isEqualTo(1L);
            assertThat(replayCount).isEqualTo(threads - 1L);
            assertThat(disbursementIds).hasSize(1);
            assertThat(fencingTokens).hasSize(threads);

            DisbursementConcurrencyReport report = service.verifyConcurrencyAndReconcile(TENANT_A, loanId);
            assertThat(report.concurrencySafe()).isTrue();
            assertThat(report.primaryExecutions()).isEqualTo(1);
            assertThat(report.idempotentReplays()).isEqualTo(threads - 1);
            assertThat(report.rejectedConflicts()).isZero();
            assertThat(report.highestFencingToken()).isEqualTo(threads);
            assertThat(report.ledgerReconciliation().chainIntact()).isTrue();
            assertThat(report.ledgerReconciliation().reconciled()).isTrue();
            assertThat(report.ledgerReconciliation().auditedDisbursedPrincipal()).isEqualByComparingTo("50000.00");
            assertThat(report.ledgerReconciliation().variance()).isEqualByComparingTo("0.00");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentDistinctIdempotencyKeysForSameLoanAllowOnlyOneDisbursementAndFailClosedOthers() throws Exception {
        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        DisbursementConcurrencyGuardService service = new DisbursementConcurrencyGuardService(
                store,
                DisbursementConcurrencyPolicy.defaultPolicy(),
                FIXED_CLOCK
        );
        UUID loanId = UUID.randomUUID();
        seedLoan(store, TENANT_A, loanId, new BigDecimal("40000.00"), "AED");

        int threads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                Callable<Object> task = () -> {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    try {
                        return service.executeDisbursementConcurrently(new DisbursementAuditRequest(
                                TENANT_A,
                                loanId,
                                "idem-elms-188-race-key-" + idx,
                                new BigDecimal("40000.00"),
                                "AED",
                                "owner",
                                "corr-race-" + idx,
                                0L
                        ));
                    } catch (DisbursementConcurrencyException ex) {
                        return ex;
                    }
                };
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<DisbursementConcurrencyReceipt> successes = new ArrayList<>();
            List<DisbursementConcurrencyException> rejections = new ArrayList<>();
            for (Future<Object> future : futures) {
                Object result = future.get(10, TimeUnit.SECONDS);
                if (result instanceof DisbursementConcurrencyReceipt receipt) {
                    successes.add(receipt);
                } else if (result instanceof DisbursementConcurrencyException ex) {
                    rejections.add(ex);
                }
            }

            assertThat(successes).hasSize(1);
            assertThat(successes.get(0).outcome()).isEqualTo(DisbursementConcurrencyOutcome.EXECUTED_PRIMARY);
            assertThat(rejections).hasSize(threads - 1);
            assertThat(rejections).allSatisfy(ex ->
                    assertThat(ex.reason()).isEqualTo(ConcurrencyConflictReason.ALREADY_DISBURSED_DIFFERENT_KEY)
            );

            DisbursementConcurrencyReport report = service.verifyConcurrencyAndReconcile(TENANT_A, loanId);
            assertThat(report.concurrencySafe()).isTrue();
            assertThat(report.primaryExecutions()).isEqualTo(1);
            assertThat(report.idempotentReplays()).isZero();
            assertThat(report.rejectedConflicts()).isEqualTo(threads - 1);
            assertThat(report.ledgerReconciliation().chainIntact()).isTrue();
            assertThat(report.ledgerReconciliation().reconciled()).isTrue();
            assertThat(report.ledgerReconciliation().auditedDisbursedPrincipal()).isEqualByComparingTo("40000.00");
            assertThat(report.ledgerReconciliation().variance()).isEqualByComparingTo("0.00");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentConflictingPayloadOnSameIdempotencyKeyFailsClosedWithZeroCorruption() {
        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        DisbursementConcurrencyGuardService service = new DisbursementConcurrencyGuardService(
                store,
                DisbursementConcurrencyPolicy.defaultPolicy(),
                FIXED_CLOCK
        );
        UUID loanId = UUID.randomUUID();
        seedLoan(store, TENANT_A, loanId, new BigDecimal("25000.00"), "AED");

        DisbursementConcurrencyReceipt primary = service.executeDisbursementConcurrently(new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-188-conflict",
                new BigDecimal("25000.00"),
                "AED",
                "owner",
                "corr-primary",
                0L
        ));
        assertThat(primary.outcome()).isEqualTo(DisbursementConcurrencyOutcome.EXECUTED_PRIMARY);

        assertThatThrownBy(() -> service.executeDisbursementConcurrently(new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-188-conflict",
                new BigDecimal("25500.00"),
                "AED",
                "owner",
                "corr-tampered",
                0L
        )))
                .isInstanceOf(DisbursementConcurrencyException.class)
                .satisfies(ex -> {
                    DisbursementConcurrencyException cex = (DisbursementConcurrencyException) ex;
                    assertThat(cex.reason()).isEqualTo(ConcurrencyConflictReason.IDEMPOTENCY_PAYLOAD_CONFLICT);
                    assertThat(cex.idempotencyKey()).isEqualTo("idem-elms-188-conflict");
                });

        DisbursementConcurrencyReport report = service.verifyConcurrencyAndReconcile(TENANT_A, loanId);
        assertThat(report.concurrencySafe()).isTrue();
        assertThat(report.primaryExecutions()).isEqualTo(1);
        assertThat(report.rejectedConflicts()).isEqualTo(1);
        assertThat(report.ledgerReconciliation().auditedDisbursedPrincipal()).isEqualByComparingTo("25000.00");
        assertThat(report.ledgerReconciliation().variance()).isEqualByComparingTo("0.00");
    }

    @Test
    void staleOptimisticVersionFailsClosedBeforeMutatingLedgerOrOutbox() {
        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        DisbursementConcurrencyGuardService service = new DisbursementConcurrencyGuardService(
                store,
                DisbursementConcurrencyPolicy.defaultPolicy(),
                FIXED_CLOCK
        );
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new DisbursementAuditLedgerState(
                TENANT_A,
                loanId,
                new BigDecimal("18000.00"),
                "AED",
                false,
                3L,
                0L,
                DisbursementAuditEntry.GENESIS_HASH
        ));

        assertThatThrownBy(() -> service.executeDisbursementConcurrently(new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-188-stale-ver",
                new BigDecimal("18000.00"),
                "AED",
                "owner",
                "corr-stale-ver",
                1L
        )))
                .isInstanceOf(DisbursementConcurrencyException.class)
                .satisfies(ex -> {
                    DisbursementConcurrencyException cex = (DisbursementConcurrencyException) ex;
                    assertThat(cex.reason()).isEqualTo(ConcurrencyConflictReason.STALE_OPTIMISTIC_VERSION);
                    assertThat(cex.observedVersion()).isEqualTo(3L);
                });

        assertThat(store.findAuditTrail(TENANT_A, loanId)).isEmpty();
        assertThat(store.findOutboxEvents(TENANT_A)).isEmpty();
        assertThat(service.findConcurrencyEvents(TENANT_A, loanId)).hasSize(1);
    }

    @Test
    void multiTenantParallelDisbursementsRemainIsolatedAndCrossTenantAccessFailsClosed() throws Exception {
        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        DisbursementConcurrencyGuardService service = new DisbursementConcurrencyGuardService(
                store,
                DisbursementConcurrencyPolicy.defaultPolicy(),
                FIXED_CLOCK
        );
        UUID loanA = UUID.randomUUID();
        UUID loanB = UUID.randomUUID();
        seedLoan(store, TENANT_A, loanA, new BigDecimal("15000.00"), "AED");
        seedLoan(store, TENANT_B, loanB, new BigDecimal("22000.00"), "AED");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<DisbursementConcurrencyReceipt> futureA = pool.submit(() ->
                    service.executeDisbursementConcurrently(new DisbursementAuditRequest(
                            TENANT_A, loanA, "idem-elms-188-shared-key",
                            new BigDecimal("15000.00"), "AED", "owner", "corr-a", 0L)));
            Future<DisbursementConcurrencyReceipt> futureB = pool.submit(() ->
                    service.executeDisbursementConcurrently(new DisbursementAuditRequest(
                            TENANT_B, loanB, "idem-elms-188-shared-key",
                            new BigDecimal("22000.00"), "AED", "owner", "corr-b", 0L)));

            DisbursementConcurrencyReceipt receiptA = futureA.get(10, TimeUnit.SECONDS);
            DisbursementConcurrencyReceipt receiptB = futureB.get(10, TimeUnit.SECONDS);

            assertThat(receiptA.outcome()).isEqualTo(DisbursementConcurrencyOutcome.EXECUTED_PRIMARY);
            assertThat(receiptB.outcome()).isEqualTo(DisbursementConcurrencyOutcome.EXECUTED_PRIMARY);
            assertThat(receiptA.auditReceipt().disbursementId())
                    .isNotEqualTo(receiptB.auditReceipt().disbursementId());

            assertThatThrownBy(() -> service.executeDisbursementConcurrently(new DisbursementAuditRequest(
                    TENANT_B, loanA, "idem-elms-188-cross-tenant",
                    new BigDecimal("15000.00"), "AED", "owner", "corr-cross", 0L)))
                    .isInstanceOf(DisbursementConcurrencyException.class)
                    .satisfies(ex -> assertThat(((DisbursementConcurrencyException) ex).reason())
                            .isEqualTo(ConcurrencyConflictReason.CROSS_TENANT_ACCESS_DENIED));

            assertThat(service.verifyConcurrencyAndReconcile(TENANT_A, loanA).concurrencySafe()).isTrue();
            assertThat(service.verifyConcurrencyAndReconcile(TENANT_B, loanB).concurrencySafe()).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void tenantConcurrencyBulkheadRejectsExcessParallelWorkersFailClosed() throws Exception {
        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        DisbursementConcurrencyPolicy tightPolicy = new DisbursementConcurrencyPolicy(1, 50L, 0);
        DisbursementConcurrencyGuardService service = new DisbursementConcurrencyGuardService(
                store,
                tightPolicy,
                FIXED_CLOCK
        );
        UUID loan1 = UUID.randomUUID();
        UUID loan2 = UUID.randomUUID();
        seedLoan(store, TENANT_A, loan1, new BigDecimal("10000.00"), "AED");
        seedLoan(store, TENANT_A, loan2, new BigDecimal("10000.00"), "AED");

        CountDownLatch insideHook = new CountDownLatch(1);
        CountDownLatch releaseHook = new CountDownLatch(1);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<DisbursementConcurrencyReceipt> holder = pool.submit(() ->
                    service.executeDisbursementConcurrentlyWithHook(
                            new DisbursementAuditRequest(
                                    TENANT_A, loan1, "idem-elms-188-hold-1",
                                    new BigDecimal("10000.00"), "AED", "owner", "corr-hold-1", 0L
                            ),
                            () -> {
                                insideHook.countDown();
                                try {
                                    releaseHook.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                    ));

            assertThat(insideHook.await(5, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> service.executeDisbursementConcurrently(new DisbursementAuditRequest(
                    TENANT_A, loan2, "idem-elms-188-overflow-2",
                    new BigDecimal("10000.00"), "AED", "owner", "corr-overflow-2", 0L)))
                    .isInstanceOf(DisbursementConcurrencyException.class)
                    .satisfies(ex -> assertThat(((DisbursementConcurrencyException) ex).reason())
                            .isEqualTo(ConcurrencyConflictReason.TENANT_CONCURRENCY_QUOTA_EXCEEDED));

            releaseHook.countDown();
            DisbursementConcurrencyReceipt completed = holder.get(10, TimeUnit.SECONDS);
            assertThat(completed.outcome()).isEqualTo(DisbursementConcurrencyOutcome.EXECUTED_PRIMARY);
            assertThat(store.findAuditTrail(TENANT_A, loan2)).isEmpty();
            assertThat(service.verifyConcurrencyAndReconcile(TENANT_A, loan1).concurrencySafe()).isTrue();
        } finally {
            releaseHook.countDown();
            pool.shutdownNow();
        }
    }

    private static void seedLoan(
            InMemoryDisbursementAuditStore store,
            UUID tenantId,
            UUID loanId,
            BigDecimal principal,
            String currency
    ) {
        store.seedLoan(new DisbursementAuditLedgerState(
                tenantId,
                loanId,
                principal,
                currency,
                false,
                0L,
                0L,
                DisbursementAuditEntry.GENESIS_HASH
        ));
    }
}
