package com.loanmanagement.runtime.disbursement.concurrencyguard;

import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditEntry;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditLedgerState;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditRequest;
import com.loanmanagement.runtime.disbursement.audit.InMemoryDisbursementAuditStore;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RED-FIRST LOCKED TEST SUITE for ELMS-203 (chmod 444 after RED commit):
 * Loan disbursement idempotency guard and ledger reconciliation: concurrency (follow-up 19).
 */
class LoanDisbursementConcurrencyControlLockedTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Instant BASE_TIME = Instant.parse("2027-01-02T14:40:00Z");

    @Test
    void concurrentThunderingHerdWithSameIdempotencyKeyDisbursesExactlyOnceAndCoalescesReplays() throws Exception {
        InMemoryDisbursementAuditStore auditStore = new InMemoryDisbursementAuditStore();
        InMemoryDisbursementConcurrencyControlStore controlStore = new InMemoryDisbursementConcurrencyControlStore();
        DisbursementConcurrencyControlService service = new DisbursementConcurrencyControlService(
                auditStore,
                controlStore,
                DisbursementConcurrencyControlPolicy.defaultPolicy(),
                Clock.fixed(BASE_TIME, ZoneOffset.UTC)
        );
        UUID loanId = UUID.randomUUID();
        seedLoan(auditStore, TENANT_A, loanId, new BigDecimal("75000.00"), "AED");

        int threads = 12;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<DisbursementConcurrencyControlReceipt>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    return service.executeDisbursement(new DisbursementAuditRequest(
                            TENANT_A,
                            loanId,
                            "idem-elms-203-herd-001",
                            new BigDecimal("75000.00"),
                            "AED",
                            "owner",
                            "corr-elms-203-herd-" + idx,
                            0L
                    ));
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<DisbursementConcurrencyControlReceipt> receipts = new ArrayList<>();
            for (Future<DisbursementConcurrencyControlReceipt> future : futures) {
                receipts.add(future.get(10, TimeUnit.SECONDS));
            }

            long primaryCount = receipts.stream()
                    .filter(r -> r.outcome() == DisbursementConcurrencyControlOutcome.EXECUTED_PRIMARY)
                    .count();
            long replayCount = receipts.stream()
                    .filter(DisbursementConcurrencyControlReceipt::replayed)
                    .count();
            Set<UUID> disbursementIds = receipts.stream()
                    .map(r -> r.auditReceipt().disbursementId())
                    .collect(Collectors.toSet());
            Set<Long> fencingTokens = receipts.stream()
                    .map(DisbursementConcurrencyControlReceipt::fencingToken)
                    .collect(Collectors.toSet());

            assertThat(primaryCount).isEqualTo(1L);
            assertThat(replayCount).isEqualTo(threads - 1L);
            assertThat(disbursementIds).hasSize(1);
            assertThat(fencingTokens).hasSize(threads);
            assertThat(receipts).allSatisfy(r -> {
                assertThat(r.leaseTakenOver()).isFalse();
                assertThat(r.concurrencyOutboxEvent().eventType())
                        .isEqualTo(DisbursementConcurrencyOutboxEvent.EVENT_TYPE);
            });

            DisbursementConcurrencyVerificationReport report =
                    service.verifyConcurrentReconciliation(TENANT_A, loanId);
            assertThat(report.concurrencySafe()).isTrue();
            assertThat(report.primaryExecutions()).isEqualTo(1);
            assertThat(report.idempotentReplays()).isEqualTo(threads - 1);
            assertThat(report.rejectedConflicts()).isZero();
            assertThat(report.leaseTakeovers()).isZero();
            assertThat(report.activeLeaseHeld()).isFalse();
            assertThat(report.highestFencingToken()).isEqualTo(threads);
            assertThat(report.ledgerReconciliation().chainIntact()).isTrue();
            assertThat(report.ledgerReconciliation().reconciled()).isTrue();
            assertThat(report.ledgerReconciliation().auditedDisbursedPrincipal()).isEqualByComparingTo("75000.00");
            assertThat(report.ledgerReconciliation().variance()).isEqualByComparingTo("0.00");
            assertThat(service.findOutboxEvents(TENANT_A)).hasSize(threads);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentDistinctIdempotencyKeysForSameLoanAllowSingleDisbursementAndFailClosedRivals() throws Exception {
        InMemoryDisbursementAuditStore auditStore = new InMemoryDisbursementAuditStore();
        InMemoryDisbursementConcurrencyControlStore controlStore = new InMemoryDisbursementConcurrencyControlStore();
        DisbursementConcurrencyControlService service = new DisbursementConcurrencyControlService(
                auditStore,
                controlStore,
                DisbursementConcurrencyControlPolicy.defaultPolicy(),
                Clock.fixed(BASE_TIME, ZoneOffset.UTC)
        );
        UUID loanId = UUID.randomUUID();
        seedLoan(auditStore, TENANT_A, loanId, new BigDecimal("42000.00"), "AED");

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
                        return service.executeDisbursement(new DisbursementAuditRequest(
                                TENANT_A,
                                loanId,
                                "idem-elms-203-race-key-" + idx,
                                new BigDecimal("42000.00"),
                                "AED",
                                "owner",
                                "corr-elms-203-race-" + idx,
                                0L
                        ));
                    } catch (DisbursementConcurrencyControlException ex) {
                        return ex;
                    }
                };
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<DisbursementConcurrencyControlReceipt> successes = new ArrayList<>();
            List<DisbursementConcurrencyControlException> rejections = new ArrayList<>();
            for (Future<Object> future : futures) {
                Object result = future.get(10, TimeUnit.SECONDS);
                if (result instanceof DisbursementConcurrencyControlReceipt receipt) {
                    successes.add(receipt);
                } else if (result instanceof DisbursementConcurrencyControlException ex) {
                    rejections.add(ex);
                }
            }

            assertThat(successes).hasSize(1);
            assertThat(successes.get(0).outcome()).isEqualTo(DisbursementConcurrencyControlOutcome.EXECUTED_PRIMARY);
            assertThat(rejections).hasSize(threads - 1);
            assertThat(rejections).allSatisfy(ex ->
                    assertThat(ex.reason()).isEqualTo(DisbursementConcurrencyViolationReason.ALREADY_DISBURSED_DIFFERENT_KEY)
            );

            assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);
            assertThat(auditStore.findOutboxEvents(TENANT_A)).hasSize(1);
            assertThat(service.findOutboxEvents(TENANT_A)).hasSize(1);

            DisbursementConcurrencyVerificationReport report =
                    service.verifyConcurrentReconciliation(TENANT_A, loanId);
            assertThat(report.concurrencySafe()).isTrue();
            assertThat(report.primaryExecutions()).isEqualTo(1);
            assertThat(report.rejectedConflicts()).isEqualTo(threads - 1);
            assertThat(report.activeLeaseHeld()).isFalse();
            assertThat(report.ledgerReconciliation().auditedDisbursedPrincipal()).isEqualByComparingTo("42000.00");
            assertThat(report.ledgerReconciliation().variance()).isEqualByComparingTo("0.00");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void duplicateIdempotencyKeyWithMutatedPayloadFailsClosedWithoutMutatingLedgerOrAudit() {
        InMemoryDisbursementAuditStore auditStore = new InMemoryDisbursementAuditStore();
        InMemoryDisbursementConcurrencyControlStore controlStore = new InMemoryDisbursementConcurrencyControlStore();
        DisbursementConcurrencyControlService service = new DisbursementConcurrencyControlService(
                auditStore,
                controlStore,
                DisbursementConcurrencyControlPolicy.defaultPolicy(),
                Clock.fixed(BASE_TIME, ZoneOffset.UTC)
        );
        UUID loanId = UUID.randomUUID();
        seedLoan(auditStore, TENANT_A, loanId, new BigDecimal("28000.00"), "AED");

        DisbursementAuditRequest legitimate = new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-203-payload-guard",
                new BigDecimal("28000.00"),
                "AED",
                "owner",
                "corr-elms-203-legit",
                0L
        );
        DisbursementConcurrencyControlReceipt primary = service.executeDisbursement(legitimate);
        assertThat(primary.outcome()).isEqualTo(DisbursementConcurrencyControlOutcome.EXECUTED_PRIMARY);

        DisbursementAuditRequest tamperedAmount = new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-203-payload-guard",
                new BigDecimal("28500.00"),
                "AED",
                "owner",
                "corr-elms-203-tampered-amount",
                0L
        );
        assertThatThrownBy(() -> service.executeDisbursement(tamperedAmount))
                .isInstanceOf(DisbursementConcurrencyControlException.class)
                .satisfies(ex -> {
                    DisbursementConcurrencyControlException cce = (DisbursementConcurrencyControlException) ex;
                    assertThat(cce.reason()).isEqualTo(DisbursementConcurrencyViolationReason.IDEMPOTENCY_PAYLOAD_CONFLICT);
                    assertThat(cce.idempotencyKey()).isEqualTo("idem-elms-203-payload-guard");
                });

        DisbursementConcurrencyControlReceipt cleanReplay = service.executeDisbursement(legitimate);
        assertThat(cleanReplay.replayed()).isTrue();
        assertThat(cleanReplay.auditReceipt().disbursementId()).isEqualTo(primary.auditReceipt().disbursementId());

        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(2);
        DisbursementConcurrencyVerificationReport report =
                service.verifyConcurrentReconciliation(TENANT_A, loanId);
        assertThat(report.concurrencySafe()).isTrue();
        assertThat(report.primaryExecutions()).isEqualTo(1);
        assertThat(report.idempotentReplays()).isEqualTo(1);
        assertThat(report.rejectedConflicts()).isEqualTo(1);
        assertThat(report.ledgerReconciliation().variance()).isEqualByComparingTo("0.00");
    }

    @Test
    void expiredLeaseTakeoverAndStaleFencingTokenRejectionPreventSplitBrainDoublePayout() {
        InMemoryDisbursementAuditStore auditStore = new InMemoryDisbursementAuditStore();
        InMemoryDisbursementConcurrencyControlStore controlStore = new InMemoryDisbursementConcurrencyControlStore();
        MutableClock mutableClock = new MutableClock(BASE_TIME);
        DisbursementConcurrencyControlPolicy policy = new DisbursementConcurrencyControlPolicy(
                4,
                1_000L,
                30L,
                128,
                128,
                Set.of("owner", "lending-ops", "disbursement-service")
        );
        DisbursementConcurrencyControlService service = new DisbursementConcurrencyControlService(
                auditStore,
                controlStore,
                policy,
                mutableClock
        );
        UUID loanId = UUID.randomUUID();
        seedLoan(auditStore, TENANT_A, loanId, new BigDecimal("60000.00"), "AED");

        // Simulate a crashed worker holding an active lease (fencingToken = 1) that expires at BASE_TIME + 30s
        controlStore.seedActiveLease(new DisbursementLeaseRecord(
                UUID.randomUUID(),
                TENANT_A,
                loanId,
                1L,
                "corr-crashed-worker",
                BASE_TIME,
                BASE_TIME.plusSeconds(30),
                DisbursementLeaseState.ACTIVE,
                0L
        ));

        // Advance clock past lease TTL so healthy worker takes over with fencingToken = 2
        mutableClock.advance(Duration.ofSeconds(45));
        DisbursementAuditRequest healthyRequest = new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-203-takeover-001",
                new BigDecimal("60000.00"),
                "AED",
                "owner",
                "corr-healthy-worker",
                0L
        );
        DisbursementConcurrencyControlReceipt takeoverReceipt = service.executeDisbursement(healthyRequest);
        assertThat(takeoverReceipt.outcome()).isEqualTo(DisbursementConcurrencyControlOutcome.EXECUTED_PRIMARY);
        assertThat(takeoverReceipt.fencingToken()).isEqualTo(2L);
        assertThat(takeoverReceipt.leaseTakenOver()).isTrue();

        // Paused zombie worker wakes up with stale fencingToken = 1 and attempts commit -> must fail closed
        DisbursementAuditRequest zombieRequest = new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-203-zombie-001",
                new BigDecimal("60000.00"),
                "AED",
                "owner",
                "corr-crashed-worker",
                0L
        );
        assertThatThrownBy(() -> service.commitWithExplicitFencingToken(zombieRequest, 1L))
                .isInstanceOf(DisbursementConcurrencyControlException.class)
                .satisfies(ex -> {
                    DisbursementConcurrencyControlException cce = (DisbursementConcurrencyControlException) ex;
                    assertThat(cce.reason()).isEqualTo(DisbursementConcurrencyViolationReason.STALE_FENCING_TOKEN);
                    assertThat(cce.observedFencingToken()).isEqualTo(2L);
                });

        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        DisbursementConcurrencyVerificationReport report =
                service.verifyConcurrentReconciliation(TENANT_A, loanId);
        assertThat(report.concurrencySafe()).isTrue();
        assertThat(report.primaryExecutions()).isEqualTo(1);
        assertThat(report.leaseTakeovers()).isEqualTo(1);
        assertThat(report.rejectedConflicts()).isEqualTo(1);
        assertThat(report.highestFencingToken()).isEqualTo(2L);
        assertThat(report.activeLeaseHeld()).isFalse();
        assertThat(report.ledgerReconciliation().variance()).isEqualByComparingTo("0.00");
    }

    @Test
    void staleOptimisticVersionBulkheadAndLeaseTimeoutFailClosedAtomically() throws Exception {
        InMemoryDisbursementAuditStore auditStore = new InMemoryDisbursementAuditStore();
        InMemoryDisbursementConcurrencyControlStore controlStore = new InMemoryDisbursementConcurrencyControlStore();
        DisbursementConcurrencyControlPolicy tightPolicy = new DisbursementConcurrencyControlPolicy(
                1,
                80L,
                30L,
                128,
                128,
                Set.of("owner", "lending-ops")
        );
        DisbursementConcurrencyControlService service = new DisbursementConcurrencyControlService(
                auditStore,
                controlStore,
                tightPolicy,
                Clock.fixed(BASE_TIME, ZoneOffset.UTC)
        );
        UUID loanA = UUID.randomUUID();
        UUID loanB = UUID.randomUUID();
        seedLoan(auditStore, TENANT_A, loanA, new BigDecimal("18000.00"), "AED");
        seedLoan(auditStore, TENANT_A, loanB, new BigDecimal("22000.00"), "AED");

        // 1. Stale optimistic version rejected pre-flight with zero ledger mutation
        assertThatThrownBy(() -> service.executeDisbursement(new DisbursementAuditRequest(
                TENANT_A,
                loanA,
                "idem-elms-203-stale-ver",
                new BigDecimal("18000.00"),
                "AED",
                "owner",
                "corr-stale-ver",
                4L
        )))
                .isInstanceOf(DisbursementConcurrencyControlException.class)
                .satisfies(ex -> assertThat(((DisbursementConcurrencyControlException) ex).reason())
                        .isEqualTo(DisbursementConcurrencyViolationReason.STALE_OPTIMISTIC_VERSION));
        assertThat(auditStore.findAuditTrail(TENANT_A, loanA)).isEmpty();

        // 2. Disallowed actor role fails closed with SecurityException
        assertThatThrownBy(() -> service.executeDisbursement(new DisbursementAuditRequest(
                TENANT_A,
                loanA,
                "idem-elms-203-bad-role",
                new BigDecimal("18000.00"),
                "AED",
                "guest-anonymous",
                "corr-bad-role",
                0L
        )))
                .isInstanceOf(SecurityException.class);
        assertThat(auditStore.findAuditTrail(TENANT_A, loanA)).isEmpty();

        // 3. Per-tenant bulkhead saturation (max=1) rejects second concurrent worker on another loan
        CountDownLatch holderEntered = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<DisbursementConcurrencyControlReceipt> holder = pool.submit(() ->
                    service.executeDisbursementWithHook(
                            new DisbursementAuditRequest(
                                    TENANT_A,
                                    loanA,
                                    "idem-elms-203-bulkhead-holder",
                                    new BigDecimal("18000.00"),
                                    "AED",
                                    "owner",
                                    "corr-holder",
                                    0L
                            ),
                            () -> {
                                holderEntered.countDown();
                                try {
                                    releaseHolder.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException ie) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                    )
            );
            assertThat(holderEntered.await(5, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> service.executeDisbursement(new DisbursementAuditRequest(
                    TENANT_A,
                    loanB,
                    "idem-elms-203-bulkhead-rejected",
                    new BigDecimal("22000.00"),
                    "AED",
                    "owner",
                    "corr-bulkhead-reject",
                    0L
            )))
                    .isInstanceOf(DisbursementConcurrencyControlException.class)
                    .satisfies(ex -> assertThat(((DisbursementConcurrencyControlException) ex).reason())
                            .isEqualTo(DisbursementConcurrencyViolationReason.TENANT_CONCURRENCY_QUOTA_EXCEEDED));

            releaseHolder.countDown();
            DisbursementConcurrencyControlReceipt holderReceipt = holder.get(5, TimeUnit.SECONDS);
            assertThat(holderReceipt.outcome()).isEqualTo(DisbursementConcurrencyControlOutcome.EXECUTED_PRIMARY);
        } finally {
            releaseHolder.countDown();
            pool.shutdownNow();
        }

        // 4. Lease lock timeout on same loan (max=2, timeout=50ms) fails closed cleanly
        DisbursementConcurrencyControlService timeoutService = new DisbursementConcurrencyControlService(
                auditStore,
                controlStore,
                new DisbursementConcurrencyControlPolicy(2, 50L, 30L, 128, 128, Set.of("owner")),
                Clock.fixed(BASE_TIME, ZoneOffset.UTC)
        );
        CountDownLatch lockEntered = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        ExecutorService lockPool = Executors.newSingleThreadExecutor();
        try {
            Future<DisbursementConcurrencyControlReceipt> lockHolder = lockPool.submit(() ->
                    timeoutService.executeDisbursementWithHook(
                            new DisbursementAuditRequest(
                                    TENANT_A,
                                    loanB,
                                    "idem-elms-203-timeout-holder",
                                    new BigDecimal("22000.00"),
                                    "AED",
                                    "owner",
                                    "corr-timeout-holder",
                                    0L
                            ),
                            () -> {
                                lockEntered.countDown();
                                try {
                                    releaseLock.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException ie) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                    )
            );
            assertThat(lockEntered.await(5, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> timeoutService.executeDisbursement(new DisbursementAuditRequest(
                    TENANT_A,
                    loanB,
                    "idem-elms-203-timeout-waiter",
                    new BigDecimal("22000.00"),
                    "AED",
                    "owner",
                    "corr-timeout-waiter",
                    0L
            )))
                    .isInstanceOf(DisbursementConcurrencyControlException.class)
                    .satisfies(ex -> assertThat(((DisbursementConcurrencyControlException) ex).reason())
                            .isEqualTo(DisbursementConcurrencyViolationReason.LEASE_ACQUISITION_TIMEOUT));

            releaseLock.countDown();
            assertThat(lockHolder.get(5, TimeUnit.SECONDS).outcome())
                    .isEqualTo(DisbursementConcurrencyControlOutcome.EXECUTED_PRIMARY);
        } finally {
            releaseLock.countDown();
            lockPool.shutdownNow();
        }
    }

    @Test
    void crossTenantDisbursementAttemptFailsClosedWithoutLeakingStateOrCorruptingLedger() {
        InMemoryDisbursementAuditStore auditStore = new InMemoryDisbursementAuditStore();
        InMemoryDisbursementConcurrencyControlStore controlStore = new InMemoryDisbursementConcurrencyControlStore();
        DisbursementConcurrencyControlService service = new DisbursementConcurrencyControlService(
                auditStore,
                controlStore,
                DisbursementConcurrencyControlPolicy.defaultPolicy(),
                Clock.fixed(BASE_TIME, ZoneOffset.UTC)
        );
        UUID loanId = UUID.randomUUID();
        seedLoan(auditStore, TENANT_A, loanId, new BigDecimal("31000.00"), "AED");

        assertThatThrownBy(() -> service.executeDisbursement(new DisbursementAuditRequest(
                TENANT_B,
                loanId,
                "idem-elms-203-cross-tenant",
                new BigDecimal("31000.00"),
                "AED",
                "owner",
                "corr-cross-tenant",
                0L
        )))
                .isInstanceOf(DisbursementConcurrencyControlException.class)
                .satisfies(ex -> assertThat(((DisbursementConcurrencyControlException) ex).reason())
                        .isEqualTo(DisbursementConcurrencyViolationReason.CROSS_TENANT_ACCESS_DENIED));

        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).isEmpty();
        assertThat(auditStore.findAuditTrail(TENANT_B, loanId)).isEmpty();
        assertThat(service.findOutboxEvents(TENANT_B)).isEmpty();

        DisbursementConcurrencyControlReceipt legit = service.executeDisbursement(new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-203-tenant-a-legit",
                new BigDecimal("31000.00"),
                "AED",
                "owner",
                "corr-tenant-a",
                0L
        ));
        assertThat(legit.outcome()).isEqualTo(DisbursementConcurrencyControlOutcome.EXECUTED_PRIMARY);

        assertThatThrownBy(() -> service.verifyConcurrentReconciliation(TENANT_B, loanId))
                .isInstanceOf(SecurityException.class);

        DisbursementConcurrencyVerificationReport report =
                service.verifyConcurrentReconciliation(TENANT_A, loanId);
        assertThat(report.concurrencySafe()).isTrue();
        assertThat(report.primaryExecutions()).isEqualTo(1);
        assertThat(report.ledgerReconciliation().auditedDisbursedPrincipal()).isEqualByComparingTo("31000.00");
        assertThat(report.ledgerReconciliation().variance()).isEqualByComparingTo("0.00");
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

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        private MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(now -> now.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
