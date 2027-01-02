package com.loanmanagement.runtime.repayment.concurrency;

import com.loanmanagement.runtime.repayment.audit.InMemoryRepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditEntry;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;
import com.loanmanagement.runtime.repayment.audit.RepaymentLedgerStatus;
import com.loanmanagement.runtime.repayment.audit.RepaymentScheduleInstallment;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Locked RED-first TDD acceptance and unit test suite for ELMS-204:
 * Loan repayment schedule reconciliation and principal-interest balance check: concurrency (follow-up 20).
 *
 * File is locked read-only (0444) after RED commit and must not be altered during GREEN implementation.
 */
class LoanRepaymentReconciliationConcurrencyLockedTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2027-01-02T12:00:00Z"), ZoneOffset.UTC);

    @Test
    void concurrentThunderingHerdWithSameIdempotencyKeyAppliesPrincipalAndInterestOnceWithMonotonicFencingTokens()
            throws Exception {
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentConcurrencyStore concurrencyStore = new InMemoryRepaymentConcurrencyStore();
        RepaymentReconciliationConcurrencyGuardService service = new RepaymentReconciliationConcurrencyGuardService(
                auditStore, concurrencyStore, RepaymentConcurrencyPolicy.defaults(), FIXED_CLOCK
        );
        UUID loanId = seedStandardLoan(auditStore, TENANT_A);

        int workers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<RepaymentConcurrencyReceipt>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < workers; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    return service.executeRepaymentConcurrently(new RepaymentAuditRequest(
                            TENANT_A,
                            loanId,
                            "idem-elms-204-herd-001",
                            new BigDecimal("4300.00"),
                            "AED",
                            "owner",
                            "corr-elms-204-herd-" + idx,
                            0L
                    ));
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<RepaymentConcurrencyReceipt> receipts = new ArrayList<>();
            for (Future<RepaymentConcurrencyReceipt> future : futures) {
                receipts.add(future.get(10, TimeUnit.SECONDS));
            }

            long primaryCount = receipts.stream()
                    .filter(r -> r.outcome() == RepaymentConcurrencyOutcome.EXECUTED_PRIMARY)
                    .count();
            long replayCount = receipts.stream()
                    .filter(RepaymentConcurrencyReceipt::replayed)
                    .count();
            Set<UUID> repaymentIds = receipts.stream()
                    .map(r -> r.auditReceipt().repaymentId())
                    .collect(Collectors.toSet());
            Set<Long> fencingTokens = receipts.stream()
                    .map(RepaymentConcurrencyReceipt::fencingToken)
                    .collect(Collectors.toSet());

            assertThat(primaryCount).isEqualTo(1L);
            assertThat(replayCount).isEqualTo(workers - 1L);
            assertThat(repaymentIds).hasSize(1);
            assertThat(fencingTokens).hasSize(workers);
            assertThat(receipts).allSatisfy(r -> {
                assertThat(r.auditReceipt().interestApplied()).isEqualByComparingTo("300.00");
                assertThat(r.auditReceipt().principalApplied()).isEqualByComparingTo("4000.00");
                assertThat(r.auditReceipt().remainingPrincipalAfter()).isEqualByComparingTo("8000.00");
                assertThat(r.auditReceipt().remainingInterestAfter()).isEqualByComparingTo("300.00");
                assertThat(r.outboxEvent().eventType()).isEqualTo(RepaymentConcurrencyOutboxEvent.EVENT_TYPE);
            });

            RepaymentConcurrencyReport report = service.verifyConcurrencyAndReconcile(TENANT_A, loanId);
            assertThat(report.concurrencySafe()).isTrue();
            assertThat(report.primaryExecutions()).isEqualTo(1);
            assertThat(report.idempotentReplays()).isEqualTo(workers - 1);
            assertThat(report.rejectedConflicts()).isZero();
            assertThat(report.highestFencingToken()).isEqualTo(workers);
            assertThat(report.scheduleBalanced()).isTrue();
            assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
            assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
            assertThat(report.ledgerReconciliation().chainIntact()).isTrue();
            assertThat(report.ledgerReconciliation().reconciled()).isTrue();
            assertThat(report.ledgerReconciliation().remainingPrincipal()).isEqualByComparingTo("8000.00");
            assertThat(concurrencyStore.findOutboxEvents(TENANT_A)).hasSize(workers);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentDistinctIdempotencyKeysAtSameExpectedVersionAllowExactlyOneWinnerAndFailClosedStaleCompetitors()
            throws Exception {
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentConcurrencyStore concurrencyStore = new InMemoryRepaymentConcurrencyStore();
        RepaymentReconciliationConcurrencyGuardService service = new RepaymentReconciliationConcurrencyGuardService(
                auditStore, concurrencyStore, RepaymentConcurrencyPolicy.defaults(), FIXED_CLOCK
        );
        UUID loanId = seedStandardLoan(auditStore, TENANT_A);

        int competitors = 6;
        ExecutorService pool = Executors.newFixedThreadPool(competitors);
        CountDownLatch ready = new CountDownLatch(competitors);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Object>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < competitors; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    try {
                        return service.executeRepaymentConcurrently(new RepaymentAuditRequest(
                                TENANT_A,
                                loanId,
                                "idem-elms-204-race-" + idx,
                                new BigDecimal("4300.00"),
                                "AED",
                                "owner",
                                "corr-elms-204-race-" + idx,
                                0L
                        ));
                    } catch (RepaymentConcurrencyException ex) {
                        return ex;
                    }
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<RepaymentConcurrencyReceipt> winners = new ArrayList<>();
            List<RepaymentConcurrencyException> losers = new ArrayList<>();
            for (Future<Object> future : futures) {
                Object result = future.get(10, TimeUnit.SECONDS);
                if (result instanceof RepaymentConcurrencyReceipt receipt) {
                    winners.add(receipt);
                } else if (result instanceof RepaymentConcurrencyException ex) {
                    losers.add(ex);
                } else {
                    throw new AssertionError("Unexpected result type: " + result);
                }
            }

            assertThat(winners).hasSize(1);
            assertThat(winners.getFirst().outcome()).isEqualTo(RepaymentConcurrencyOutcome.EXECUTED_PRIMARY);
            assertThat(losers).hasSize(competitors - 1);
            assertThat(losers).allSatisfy(ex -> {
                assertThat(ex.reason()).isEqualTo(RepaymentConcurrencyConflictReason.STALE_OPTIMISTIC_VERSION);
                assertThat(ex.observedVersion()).isEqualTo(1L);
            });

            RepaymentConcurrencyReport report = service.verifyConcurrencyAndReconcile(TENANT_A, loanId);
            assertThat(report.concurrencySafe()).isTrue();
            assertThat(report.primaryExecutions()).isEqualTo(1);
            assertThat(report.idempotentReplays()).isZero();
            assertThat(report.rejectedConflicts()).isEqualTo(competitors - 1);
            assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
            assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
            assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);
            assertThat(auditStore.findOutboxEvents(TENANT_A)).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentOverpaymentAndPostPayoffRepaymentFailClosedWithZeroNegativeBalanceDrift() {
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentConcurrencyStore concurrencyStore = new InMemoryRepaymentConcurrencyStore();
        RepaymentReconciliationConcurrencyGuardService service = new RepaymentReconciliationConcurrencyGuardService(
                auditStore, concurrencyStore, RepaymentConcurrencyPolicy.defaults(), FIXED_CLOCK
        );
        UUID loanId = seedStandardLoan(auditStore, TENANT_A);

        // Overpayment exceeds total payoff (12000.00 + 600.00 = 12600.00) -> fails closed pre-flight
        assertThatThrownBy(() -> service.executeRepaymentConcurrently(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-204-overpay",
                new BigDecimal("12600.01"),
                "AED",
                "owner",
                "corr-elms-204-overpay",
                0L
        )))
                .isInstanceOf(RepaymentConcurrencyException.class)
                .satisfies(ex -> assertThat(((RepaymentConcurrencyException) ex).reason())
                        .isEqualTo(RepaymentConcurrencyConflictReason.OVERPAYMENT_EXCEEDS_PAYOFF));

        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).isEmpty();
        assertThat(auditStore.findOutboxEvents(TENANT_A)).isEmpty();
        assertThat(concurrencyStore.findOutboxEvents(TENANT_A)).isEmpty();

        // Full payoff succeeds cleanly -> PAID_OFF
        RepaymentConcurrencyReceipt payoff = service.executeRepaymentConcurrently(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-204-payoff",
                new BigDecimal("12600.00"),
                "AED",
                "owner",
                "corr-elms-204-payoff",
                0L
        ));
        assertThat(payoff.outcome()).isEqualTo(RepaymentConcurrencyOutcome.EXECUTED_PRIMARY);
        assertThat(payoff.auditReceipt().loanStatusAfter()).isEqualTo(RepaymentLedgerStatus.PAID_OFF);
        assertThat(payoff.auditReceipt().remainingPrincipalAfter()).isEqualByComparingTo("0.00");
        assertThat(payoff.auditReceipt().remainingInterestAfter()).isEqualByComparingTo("0.00");

        // Subsequent repayment after payoff fails closed without mutating balances below zero
        assertThatThrownBy(() -> service.executeRepaymentConcurrently(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-204-after-payoff",
                new BigDecimal("1.00"),
                "AED",
                "owner",
                "corr-elms-204-after-payoff",
                1L
        )))
                .isInstanceOf(RepaymentConcurrencyException.class)
                .satisfies(ex -> assertThat(((RepaymentConcurrencyException) ex).reason())
                        .isEqualTo(RepaymentConcurrencyConflictReason.LOAN_ALREADY_PAID_OFF));

        RepaymentConcurrencyReport report = service.verifyConcurrencyAndReconcile(TENANT_A, loanId);
        assertThat(report.concurrencySafe()).isTrue();
        assertThat(report.primaryExecutions()).isEqualTo(1);
        assertThat(report.rejectedConflicts()).isEqualTo(2);
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
        assertThat(report.ledgerReconciliation().remainingPrincipal()).isEqualByComparingTo("0.00");
        assertThat(report.ledgerReconciliation().auditedInterestPaid()).isEqualByComparingTo("600.00");
        assertThat(auditStore.findLoan(TENANT_A, loanId).orElseThrow().remainingInterestTotal())
                .isEqualByComparingTo("0.00");
    }

    @Test
    void preExistingScheduleBalanceDriftAndTamperedIdempotencyPayloadFailClosedWithZeroMutation() {
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentConcurrencyStore concurrencyStore = new InMemoryRepaymentConcurrencyStore();
        RepaymentReconciliationConcurrencyGuardService service = new RepaymentReconciliationConcurrencyGuardService(
                auditStore, concurrencyStore, RepaymentConcurrencyPolicy.defaults(), FIXED_CLOCK
        );

        // 1. Seed loan with drifted installment schedule (installments sum to 11000 vs remainingPrincipal 12000)
        UUID driftedLoanId = UUID.randomUUID();
        auditStore.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A,
                driftedLoanId,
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
                List.of(
                        new RepaymentScheduleInstallment(1, new BigDecimal("5000.00"), new BigDecimal("300.00"),
                                BigDecimal.ZERO, BigDecimal.ZERO),
                        new RepaymentScheduleInstallment(2, new BigDecimal("6000.00"), new BigDecimal("300.00"),
                                BigDecimal.ZERO, BigDecimal.ZERO)
                )
        ));

        assertThatThrownBy(() -> service.executeRepaymentConcurrently(new RepaymentAuditRequest(
                TENANT_A,
                driftedLoanId,
                "idem-elms-204-drift",
                new BigDecimal("1000.00"),
                "AED",
                "owner",
                "corr-elms-204-drift",
                0L
        )))
                .isInstanceOf(RepaymentConcurrencyException.class)
                .satisfies(ex -> assertThat(((RepaymentConcurrencyException) ex).reason())
                        .isEqualTo(RepaymentConcurrencyConflictReason.PRE_REPAYMENT_BALANCE_DRIFT));
        assertThat(auditStore.findAuditTrail(TENANT_A, driftedLoanId)).isEmpty();

        // 2. Conflicting payload under reused idempotency key fails closed
        UUID cleanLoanId = seedStandardLoan(auditStore, TENANT_A);
        service.executeRepaymentConcurrently(new RepaymentAuditRequest(
                TENANT_A,
                cleanLoanId,
                "idem-elms-204-conflict",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-elms-204-orig",
                0L
        ));

        assertThatThrownBy(() -> service.executeRepaymentConcurrently(new RepaymentAuditRequest(
                TENANT_A,
                cleanLoanId,
                "idem-elms-204-conflict",
                new BigDecimal("4500.00"),
                "AED",
                "owner",
                "corr-elms-204-tampered",
                0L
        )))
                .isInstanceOf(RepaymentConcurrencyException.class)
                .satisfies(ex -> assertThat(((RepaymentConcurrencyException) ex).reason())
                        .isEqualTo(RepaymentConcurrencyConflictReason.IDEMPOTENCY_PAYLOAD_CONFLICT));

        assertThat(auditStore.findAuditTrail(TENANT_A, cleanLoanId)).hasSize(1);
        assertThat(concurrencyStore.findOutboxEvents(TENANT_A)).hasSize(1);
        RepaymentConcurrencyReport report = service.verifyConcurrencyAndReconcile(TENANT_A, cleanLoanId);
        assertThat(report.concurrencySafe()).isTrue();
        assertThat(report.rejectedConflicts()).isEqualTo(1);
    }

    @Test
    void tenantBulkheadSaturationAndCrossTenantIsolationFailClosedWithoutCorruptingActiveLoan()
            throws Exception {
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentConcurrencyStore concurrencyStore = new InMemoryRepaymentConcurrencyStore();
        RepaymentConcurrencyPolicy tightPolicy = new RepaymentConcurrencyPolicy(
                1,
                50L,
                30L,
                128,
                128,
                Set.of("owner", "servicing-operator")
        );
        RepaymentReconciliationConcurrencyGuardService service = new RepaymentReconciliationConcurrencyGuardService(
                auditStore, concurrencyStore, tightPolicy, FIXED_CLOCK
        );
        UUID loanA1 = seedStandardLoan(auditStore, TENANT_A);
        UUID loanA2 = seedStandardLoan(auditStore, TENANT_A);

        // Cross-tenant attempt against TENANT_A's loan from TENANT_B fails closed
        assertThatThrownBy(() -> service.executeRepaymentConcurrently(new RepaymentAuditRequest(
                TENANT_B,
                loanA1,
                "idem-elms-204-cross-tenant",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-elms-204-cross",
                0L
        )))
                .isInstanceOf(RepaymentConcurrencyException.class)
                .satisfies(ex -> assertThat(((RepaymentConcurrencyException) ex).reason())
                        .isEqualTo(RepaymentConcurrencyConflictReason.CROSS_TENANT_ACCESS_DENIED));

        // Hold TENANT_A's single bulkhead permit deterministically while second request hits quota limit
        CountDownLatch insideLock = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<RepaymentConcurrencyReceipt> holder = pool.submit(() ->
                    service.executeRepaymentConcurrentlyWithHook(
                            new RepaymentAuditRequest(
                                    TENANT_A,
                                    loanA1,
                                    "idem-elms-204-bulkhead-1",
                                    new BigDecimal("4300.00"),
                                    "AED",
                                    "owner",
                                    "corr-elms-204-bh-1",
                                    0L
                            ),
                            () -> {
                                insideLock.countDown();
                                try {
                                    if (!releaseLock.await(5, TimeUnit.SECONDS)) {
                                        throw new IllegalStateException("Release latch timed out");
                                    }
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new IllegalStateException(e);
                                }
                            }
                    )
            );
            assertThat(insideLock.await(5, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> service.executeRepaymentConcurrently(new RepaymentAuditRequest(
                    TENANT_A,
                    loanA2,
                    "idem-elms-204-bulkhead-2",
                    new BigDecimal("4300.00"),
                    "AED",
                    "owner",
                    "corr-elms-204-bh-2",
                    0L
            )))
                    .isInstanceOf(RepaymentConcurrencyException.class)
                    .satisfies(ex -> assertThat(((RepaymentConcurrencyException) ex).reason())
                            .isEqualTo(RepaymentConcurrencyConflictReason.TENANT_CONCURRENCY_QUOTA_EXCEEDED));

            releaseLock.countDown();
            RepaymentConcurrencyReceipt completed = holder.get(10, TimeUnit.SECONDS);
            assertThat(completed.outcome()).isEqualTo(RepaymentConcurrencyOutcome.EXECUTED_PRIMARY);
            assertThat(auditStore.findAuditTrail(TENANT_A, loanA2)).isEmpty();
        } finally {
            releaseLock.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void sequentialMultiInstallmentRepaymentsAcrossFencingEpochsPreserveExactPrincipalInterestConservation() {
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentConcurrencyStore concurrencyStore = new InMemoryRepaymentConcurrencyStore();
        RepaymentReconciliationConcurrencyGuardService service = new RepaymentReconciliationConcurrencyGuardService(
                auditStore, concurrencyStore, RepaymentConcurrencyPolicy.defaults(), FIXED_CLOCK
        );
        UUID loanId = seedStandardLoan(auditStore, TENANT_A);

        RepaymentConcurrencyReceipt r1 = service.executeRepaymentConcurrently(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-elms-204-seq-1", new BigDecimal("4300.00"), "AED",
                "owner", "corr-elms-204-seq-1", 0L
        ));
        RepaymentConcurrencyReceipt r2 = service.executeRepaymentConcurrently(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-elms-204-seq-2", new BigDecimal("4200.00"), "AED",
                "owner", "corr-elms-204-seq-2", r1.auditReceipt().newVersion()
        ));
        RepaymentConcurrencyReceipt r3 = service.executeRepaymentConcurrently(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-elms-204-seq-3", new BigDecimal("4100.00"), "AED",
                "owner", "corr-elms-204-seq-3", r2.auditReceipt().newVersion()
        ));

        assertThat(r1.fencingToken()).isEqualTo(1L);
        assertThat(r2.fencingToken()).isEqualTo(2L);
        assertThat(r3.fencingToken()).isEqualTo(3L);
        assertThat(r3.auditReceipt().loanStatusAfter()).isEqualTo(RepaymentLedgerStatus.PAID_OFF);
        assertThat(r3.auditReceipt().remainingPrincipalAfter()).isEqualByComparingTo("0.00");
        assertThat(r3.auditReceipt().remainingInterestAfter()).isEqualByComparingTo("0.00");

        RepaymentConcurrencyReport report = service.verifyConcurrencyAndReconcile(TENANT_A, loanId);
        assertThat(report.concurrencySafe()).isTrue();
        assertThat(report.primaryExecutions()).isEqualTo(3);
        assertThat(report.idempotentReplays()).isZero();
        assertThat(report.rejectedConflicts()).isZero();
        assertThat(report.highestFencingToken()).isEqualTo(3L);
        assertThat(report.scheduleBalanced()).isTrue();
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
        assertThat(service.findActiveLease(TENANT_A, loanId)).isPresent();
        assertThat(service.findActiveLease(TENANT_A, loanId).orElseThrow().fencingToken()).isEqualTo(3L);
    }

    private static UUID seedStandardLoan(InMemoryRepaymentAuditStore store, UUID tenantId) {
        UUID loanId = UUID.randomUUID();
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
        return loanId;
    }
}
