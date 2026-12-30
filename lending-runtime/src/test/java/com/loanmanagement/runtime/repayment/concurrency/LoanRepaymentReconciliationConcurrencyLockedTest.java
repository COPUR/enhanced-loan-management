package com.loanmanagement.runtime.repayment.concurrency;

import com.loanmanagement.runtime.repayment.audit.InMemoryRepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditConflictException;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditEntry;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditVerificationReport;
import com.loanmanagement.runtime.repayment.audit.RepaymentBalanceDriftException;
import com.loanmanagement.runtime.repayment.audit.RepaymentLedgerStatus;
import com.loanmanagement.runtime.repayment.audit.RepaymentReconciliationAuditTrailService;
import com.loanmanagement.runtime.repayment.audit.RepaymentScheduleInstallment;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * LOCKED RED-FIRST TDD SUITE for ELMS-189 (chmod 444, untouched after RED commit).
 * Verifies concurrency control for loan repayment schedule reconciliation and principal-interest balance check:
 * 1. Concurrent duplicate idempotency-key storm produces a single ledger debit and deterministic replays.
 * 2. Optimistic fail-fast concurrency rejects stale-version racers without state corruption.
 * 3. Serialized retry concurrency sequences distinct valid repayments with exact principal-interest conservation.
 * 4. Concurrent overpayment/payoff race fails closed with zero negative balance drift.
 * 5. Concurrent conflicting idempotency payload fails closed with RepaymentAuditConflictException.
 * 6. Cross-tenant concurrent operations remain strictly isolated with intact hash-chained audit verification.
 */
class LoanRepaymentReconciliationConcurrencyLockedTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T22:00:00Z"), ZoneOffset.UTC);

    @Test
    void concurrentDuplicateIdempotencyStormCommitsOnceAndReplaysDeterministicallyWithZeroDrift() throws Exception {
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentConcurrencyStore concurrencyStore = new InMemoryRepaymentConcurrencyStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, FIXED_CLOCK);
        RepaymentReconciliationConcurrencyService concurrencyService = new RepaymentReconciliationConcurrencyService(
                auditService,
                auditStore,
                concurrencyStore,
                new RepaymentConcurrencyPolicy(ConcurrencyMode.SERIALIZED_RETRY, 5, Duration.ofSeconds(5)),
                FIXED_CLOCK
        );

        UUID loanId = UUID.randomUUID();
        seedStandardLoan(auditStore, TENANT_A, loanId);

        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<RepaymentConcurrencyOutcome>> futures = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    return concurrencyService.executeConcurrently(new RepaymentAuditRequest(
                            TENANT_A,
                            loanId,
                            "idem-elms-189-storm-001",
                            new BigDecimal("4300.00"),
                            "AED",
                            "owner",
                            "corr-storm-" + idx,
                            0L
                    ));
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<RepaymentConcurrencyOutcome> outcomes = new ArrayList<>();
            for (Future<RepaymentConcurrencyOutcome> future : futures) {
                outcomes.add(future.get(10, TimeUnit.SECONDS));
            }

            long committedCount = outcomes.stream()
                    .filter(o -> !o.replayed() && o.status() == RepaymentConcurrencyStatus.COMMITTED)
                    .count();
            long replayedCount = outcomes.stream()
                    .filter(o -> o.replayed() && o.status() == RepaymentConcurrencyStatus.REPLAYED)
                    .count();

            assertThat(committedCount).isEqualTo(1L);
            assertThat(replayedCount).isEqualTo(threads - 1L);

            UUID canonicalRepaymentId = outcomes.getFirst().repaymentReceipt().repaymentId();
            for (RepaymentConcurrencyOutcome outcome : outcomes) {
                assertThat(outcome.repaymentReceipt().repaymentId()).isEqualTo(canonicalRepaymentId);
                assertThat(outcome.outboxEvent().eventType()).isEqualTo(RepaymentConcurrencyOutboxEvent.EVENT_TYPE);
            }
        }

        RepaymentAuditLedgerState finalState = auditStore.findLoan(TENANT_A, loanId).orElseThrow();
        assertThat(finalState.remainingPrincipal()).isEqualByComparingTo("8000.00");
        assertThat(finalState.totalPrincipalPaid()).isEqualByComparingTo("4000.00");
        assertThat(finalState.totalInterestPaid()).isEqualByComparingTo("300.00");

        RepaymentAuditVerificationReport ledgerReport = auditService.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(ledgerReport.chainIntact()).isTrue();
        assertThat(ledgerReport.scheduleBalanced()).isTrue();
        assertThat(ledgerReport.reconciled()).isTrue();
        assertThat(ledgerReport.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(ledgerReport.interestVariance()).isEqualByComparingTo("0.00");

        RepaymentConcurrencyVerificationReport concurrencyReport =
                concurrencyService.verifyConcurrencyIntegrity(TENANT_A, loanId);
        assertThat(concurrencyReport.eventChainIntact()).isTrue();
        assertThat(concurrencyReport.ledgerReconciled()).isTrue();
        assertThat(concurrencyReport.committedCount()).isEqualTo(1);
        assertThat(concurrencyReport.replayedCount()).isEqualTo(threads - 1);
    }

    @Test
    void optimisticFailFastModeAcceptsOneRacerAndRejectsStaleVersionsWithoutCorruption() throws Exception {
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentConcurrencyStore concurrencyStore = new InMemoryRepaymentConcurrencyStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, FIXED_CLOCK);
        RepaymentReconciliationConcurrencyService concurrencyService = new RepaymentReconciliationConcurrencyService(
                auditService,
                auditStore,
                concurrencyStore,
                new RepaymentConcurrencyPolicy(ConcurrencyMode.OPTIMISTIC_FAIL_FAST, 0, Duration.ofSeconds(5)),
                FIXED_CLOCK
        );

        UUID loanId = UUID.randomUUID();
        seedStandardLoan(auditStore, TENANT_A, loanId);

        int threads = 5;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Object>> futures = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    try {
                        return concurrencyService.executeConcurrently(new RepaymentAuditRequest(
                                TENANT_A,
                                loanId,
                                "idem-elms-189-opt-" + idx,
                                new BigDecimal("4300.00"),
                                "AED",
                                "owner",
                                "corr-opt-" + idx,
                                0L
                        ));
                    } catch (Exception ex) {
                        return ex;
                    }
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            int succeeded = 0;
            int versionConflicts = 0;
            for (Future<Object> future : futures) {
                Object result = future.get(10, TimeUnit.SECONDS);
                if (result instanceof RepaymentConcurrencyOutcome outcome) {
                    assertThat(outcome.status()).isEqualTo(RepaymentConcurrencyStatus.COMMITTED);
                    succeeded++;
                } else if (result instanceof OptimisticLockingFailureException) {
                    versionConflicts++;
                } else {
                    throw new AssertionError("Unexpected result: " + result);
                }
            }

            assertThat(succeeded).isEqualTo(1);
            assertThat(versionConflicts).isEqualTo(threads - 1);
        }

        RepaymentAuditLedgerState state = auditStore.findLoan(TENANT_A, loanId).orElseThrow();
        assertThat(state.version()).isEqualTo(1L);
        assertThat(state.remainingPrincipal()).isEqualByComparingTo("8000.00");
        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);

        RepaymentConcurrencyVerificationReport report =
                concurrencyService.verifyConcurrencyIntegrity(TENANT_A, loanId);
        assertThat(report.eventChainIntact()).isTrue();
        assertThat(report.ledgerReconciled()).isTrue();
        assertThat(report.committedCount()).isEqualTo(1);
        assertThat(report.conflictCount()).isEqualTo(threads - 1);
    }

    @Test
    void serializedRetryModeOrdersConcurrentDistinctRepaymentsWithExactBalanceConservation() throws Exception {
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentConcurrencyStore concurrencyStore = new InMemoryRepaymentConcurrencyStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, FIXED_CLOCK);
        RepaymentReconciliationConcurrencyService concurrencyService = new RepaymentReconciliationConcurrencyService(
                auditService,
                auditStore,
                concurrencyStore,
                new RepaymentConcurrencyPolicy(ConcurrencyMode.SERIALIZED_RETRY, 4, Duration.ofSeconds(5)),
                FIXED_CLOCK
        );

        UUID loanId = UUID.randomUUID();
        seedStandardLoan(auditStore, TENANT_A, loanId);

        List<BigDecimal> amounts = List.of(
                new BigDecimal("4300.00"),
                new BigDecimal("4200.00"),
                new BigDecimal("4100.00")
        );
        CountDownLatch ready = new CountDownLatch(amounts.size());
        CountDownLatch start = new CountDownLatch(1);
        List<Future<RepaymentConcurrencyOutcome>> futures = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(amounts.size())) {
            for (int i = 0; i < amounts.size(); i++) {
                final int idx = i;
                final BigDecimal amount = amounts.get(i);
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    return concurrencyService.executeConcurrently(new RepaymentAuditRequest(
                            TENANT_A,
                            loanId,
                            "idem-elms-189-seq-" + idx,
                            amount,
                            "AED",
                            "owner",
                            "corr-seq-" + idx,
                            0L
                    ));
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            for (Future<RepaymentConcurrencyOutcome> future : futures) {
                RepaymentConcurrencyOutcome outcome = future.get(10, TimeUnit.SECONDS);
                assertThat(outcome.status()).isEqualTo(RepaymentConcurrencyStatus.COMMITTED);
                assertThat(outcome.replayed()).isFalse();
            }
        }

        RepaymentAuditLedgerState finalState = auditStore.findLoan(TENANT_A, loanId).orElseThrow();
        assertThat(finalState.status()).isEqualTo(RepaymentLedgerStatus.PAID_OFF);
        assertThat(finalState.remainingPrincipal()).isEqualByComparingTo("0.00");
        assertThat(finalState.remainingInterestTotal()).isEqualByComparingTo("0.00");
        assertThat(finalState.totalPrincipalPaid()).isEqualByComparingTo("12000.00");
        assertThat(finalState.totalInterestPaid()).isEqualByComparingTo("600.00");
        assertThat(finalState.version()).isEqualTo(3L);

        RepaymentAuditVerificationReport ledgerReport = auditService.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(ledgerReport.chainIntact()).isTrue();
        assertThat(ledgerReport.scheduleBalanced()).isTrue();
        assertThat(ledgerReport.reconciled()).isTrue();
        assertThat(ledgerReport.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(ledgerReport.interestVariance()).isEqualByComparingTo("0.00");
    }

    @Test
    void concurrentOverpaymentRaceFailsClosedWithoutNegativeBalanceDrift() throws Exception {
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentConcurrencyStore concurrencyStore = new InMemoryRepaymentConcurrencyStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, FIXED_CLOCK);
        RepaymentReconciliationConcurrencyService concurrencyService = new RepaymentReconciliationConcurrencyService(
                auditService,
                auditStore,
                concurrencyStore,
                new RepaymentConcurrencyPolicy(ConcurrencyMode.SERIALIZED_RETRY, 5, Duration.ofSeconds(5)),
                FIXED_CLOCK
        );

        UUID loanId = UUID.randomUUID();
        seedStandardLoan(auditStore, TENANT_A, loanId); // total payoff = 12600.00

        int threads = 4;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Object>> futures = new ArrayList<>();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    try {
                        return concurrencyService.executeConcurrently(new RepaymentAuditRequest(
                                TENANT_A,
                                loanId,
                                "idem-elms-189-race-" + idx,
                                new BigDecimal("5000.00"),
                                "AED",
                                "owner",
                                "corr-race-" + idx,
                                0L
                        ));
                    } catch (Exception ex) {
                        return ex;
                    }
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            int committed = 0;
            int overpaymentRejected = 0;
            for (Future<Object> future : futures) {
                Object result = future.get(10, TimeUnit.SECONDS);
                if (result instanceof RepaymentConcurrencyOutcome outcome) {
                    assertThat(outcome.status()).isEqualTo(RepaymentConcurrencyStatus.COMMITTED);
                    committed++;
                } else if (result instanceof RepaymentBalanceDriftException driftEx) {
                    assertThat(driftEx.getMessage()).contains("OVERPAYMENT_EXCEEDS_PAYOFF");
                    overpaymentRejected++;
                } else {
                    throw new AssertionError("Unexpected result: " + result);
                }
            }

            assertThat(committed).isEqualTo(2);
            assertThat(overpaymentRejected).isEqualTo(2);
        }

        RepaymentAuditLedgerState finalState = auditStore.findLoan(TENANT_A, loanId).orElseThrow();
        assertThat(finalState.totalPayoffRemaining()).isEqualByComparingTo("2600.00");
        assertThat(finalState.remainingPrincipal()).isGreaterThanOrEqualTo(BigDecimal.ZERO);
        assertThat(finalState.remainingInterestTotal()).isGreaterThanOrEqualTo(BigDecimal.ZERO);

        RepaymentAuditVerificationReport ledgerReport = auditService.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(ledgerReport.chainIntact()).isTrue();
        assertThat(ledgerReport.scheduleBalanced()).isTrue();
        assertThat(ledgerReport.reconciled()).isTrue();
        assertThat(ledgerReport.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(ledgerReport.interestVariance()).isEqualByComparingTo("0.00");
    }

    @Test
    void conflictingIdempotencyPayloadFailsClosedWithoutMutatingLedger() {
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentConcurrencyStore concurrencyStore = new InMemoryRepaymentConcurrencyStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, FIXED_CLOCK);
        RepaymentReconciliationConcurrencyService concurrencyService = new RepaymentReconciliationConcurrencyService(
                auditService,
                auditStore,
                concurrencyStore,
                RepaymentConcurrencyPolicy.defaults(),
                FIXED_CLOCK
        );

        UUID loanId = UUID.randomUUID();
        seedStandardLoan(auditStore, TENANT_A, loanId);

        RepaymentConcurrencyOutcome first = concurrencyService.executeConcurrently(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-189-conflict",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-legit",
                0L
        ));
        assertThat(first.status()).isEqualTo(RepaymentConcurrencyStatus.COMMITTED);

        assertThatThrownBy(() -> concurrencyService.executeConcurrently(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-189-conflict",
                new BigDecimal("4400.00"),
                "AED",
                "owner",
                "corr-tampered",
                1L
        ))).isInstanceOf(RepaymentAuditConflictException.class)
                .hasMessageContaining("idem-elms-189-conflict");

        RepaymentAuditLedgerState state = auditStore.findLoan(TENANT_A, loanId).orElseThrow();
        assertThat(state.remainingPrincipal()).isEqualByComparingTo("8000.00");
        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);
    }

    @Test
    void crossTenantConcurrentOperationsStayIsolatedAndRejectForeignTenantAccess() throws Exception {
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentConcurrencyStore concurrencyStore = new InMemoryRepaymentConcurrencyStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, FIXED_CLOCK);
        RepaymentReconciliationConcurrencyService concurrencyService = new RepaymentReconciliationConcurrencyService(
                auditService,
                auditStore,
                concurrencyStore,
                RepaymentConcurrencyPolicy.defaults(),
                FIXED_CLOCK
        );

        UUID loanA = UUID.randomUUID();
        UUID loanB = UUID.randomUUID();
        seedStandardLoan(auditStore, TENANT_A, loanA);
        seedStandardLoan(auditStore, TENANT_B, loanB);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<RepaymentConcurrencyOutcome> futureA = pool.submit(() -> {
                ready.countDown();
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return concurrencyService.executeConcurrently(new RepaymentAuditRequest(
                        TENANT_A, loanA, "idem-shared-key", new BigDecimal("4300.00"),
                        "AED", "owner", "corr-a", 0L
                ));
            });
            Future<RepaymentConcurrencyOutcome> futureB = pool.submit(() -> {
                ready.countDown();
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return concurrencyService.executeConcurrently(new RepaymentAuditRequest(
                        TENANT_B, loanB, "idem-shared-key", new BigDecimal("4300.00"),
                        "AED", "owner", "corr-b", 0L
                ));
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            assertThat(futureA.get(10, TimeUnit.SECONDS).status()).isEqualTo(RepaymentConcurrencyStatus.COMMITTED);
            assertThat(futureB.get(10, TimeUnit.SECONDS).status()).isEqualTo(RepaymentConcurrencyStatus.COMMITTED);
        }

        assertThatThrownBy(() -> concurrencyService.executeConcurrently(new RepaymentAuditRequest(
                TENANT_B, loanA, "idem-cross-tenant", new BigDecimal("100.00"),
                "AED", "owner", "corr-x", 1L
        ))).isInstanceOf(SecurityException.class);

        assertThat(concurrencyService.verifyConcurrencyIntegrity(TENANT_A, loanA).eventChainIntact()).isTrue();
        assertThat(concurrencyService.verifyConcurrencyIntegrity(TENANT_B, loanB).eventChainIntact()).isTrue();
    }

    private static void seedStandardLoan(InMemoryRepaymentAuditStore store, UUID tenantId, UUID loanId) {
        List<RepaymentScheduleInstallment> installments = List.of(
                new RepaymentScheduleInstallment(1, new BigDecimal("4000.00"), new BigDecimal("300.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO),
                new RepaymentScheduleInstallment(2, new BigDecimal("4000.00"), new BigDecimal("200.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO),
                new RepaymentScheduleInstallment(3, new BigDecimal("4000.00"), new BigDecimal("100.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO)
        );
        store.seedLoan(new RepaymentAuditLedgerState(
                tenantId,
                loanId,
                "AED",
                new BigDecimal("12000.00"),
                new BigDecimal("12000.00"),
                new BigDecimal("600.00"),
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                RepaymentLedgerStatus.ACTIVE,
                0L,
                0L,
                RepaymentAuditEntry.GENESIS_HASH,
                installments
        ));
    }
}
