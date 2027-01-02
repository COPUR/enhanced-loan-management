package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.repayment.audit.InMemoryRepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditEntry;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;
import com.loanmanagement.runtime.repayment.audit.RepaymentLedgerStatus;
import com.loanmanagement.runtime.repayment.audit.RepaymentScheduleInstallment;
import com.loanmanagement.runtime.repayment.concurrency.InMemoryRepaymentConcurrencyStore;
import com.loanmanagement.runtime.repayment.concurrency.RepaymentConcurrencyConflictReason;
import com.loanmanagement.runtime.repayment.concurrency.RepaymentConcurrencyException;
import com.loanmanagement.runtime.repayment.concurrency.RepaymentConcurrencyOutcome;
import com.loanmanagement.runtime.repayment.concurrency.RepaymentConcurrencyOutboxEvent;
import com.loanmanagement.runtime.repayment.concurrency.RepaymentConcurrencyPolicy;
import com.loanmanagement.runtime.repayment.concurrency.RepaymentConcurrencyReceipt;
import com.loanmanagement.runtime.repayment.concurrency.RepaymentConcurrencyReport;
import com.loanmanagement.runtime.repayment.concurrency.RepaymentReconciliationConcurrencyGuardService;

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

/**
 * Executable Cucumber scenario handler for ELMS-204:
 * Loan repayment schedule reconciliation and principal-interest balance check: concurrency (follow-up 20).
 */
final class Elms204RepaymentConcurrencyScenarioHandler {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2027-01-02T12:00:00Z"), ZoneOffset.UTC);

    private InMemoryRepaymentAuditStore auditStore;
    private InMemoryRepaymentConcurrencyStore concurrencyStore;
    private RepaymentReconciliationConcurrencyGuardService service;
    private UUID loanId;
    private List<RepaymentConcurrencyReceipt> herdReceipts;
    private RepaymentAuditRequest overpaymentRequest;
    private RepaymentAuditRequest staleVersionRequest;
    private Exception capturedOverpaymentException;
    private Exception capturedStaleException;

    void initValidScenario() {
        auditStore = new InMemoryRepaymentAuditStore();
        concurrencyStore = new InMemoryRepaymentConcurrencyStore();
        service = new RepaymentReconciliationConcurrencyGuardService(
                auditStore, concurrencyStore, RepaymentConcurrencyPolicy.defaults(), FIXED_CLOCK
        );
        loanId = UUID.randomUUID();
        herdReceipts = new ArrayList<>();
        capturedOverpaymentException = null;
        capturedStaleException = null;
        seedStandardLoan();
    }

    void processValidRequest() {
        int workers = 6;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<RepaymentConcurrencyReceipt>> futures = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Start latch timed out");
                    }
                    return service.executeRepaymentConcurrently(new RepaymentAuditRequest(
                            TENANT_A,
                            loanId,
                            "idem-cucumber-elms-204-001",
                            new BigDecimal("4300.00"),
                            "AED",
                            "owner",
                            "corr-cucumber-elms-204-" + idx,
                            0L
                    ));
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<RepaymentConcurrencyReceipt> future : futures) {
                herdReceipts.add(future.get(10, TimeUnit.SECONDS));
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Concurrent Cucumber repayment execution failed", ex);
        } finally {
            pool.shutdownNow();
        }
    }

    void assertAtomicAuditableOutcome() {
        assertThat(herdReceipts).hasSize(6);
        long primaryCount = herdReceipts.stream()
                .filter(r -> r.outcome() == RepaymentConcurrencyOutcome.EXECUTED_PRIMARY)
                .count();
        long replayCount = herdReceipts.stream()
                .filter(RepaymentConcurrencyReceipt::replayed)
                .count();
        Set<UUID> repaymentIds = herdReceipts.stream()
                .map(r -> r.auditReceipt().repaymentId())
                .collect(Collectors.toSet());

        assertThat(primaryCount).isEqualTo(1L);
        assertThat(replayCount).isEqualTo(5L);
        assertThat(repaymentIds).hasSize(1);
        assertThat(herdReceipts).allSatisfy(r -> {
            assertThat(r.auditReceipt().interestApplied()).isEqualByComparingTo("300.00");
            assertThat(r.auditReceipt().principalApplied()).isEqualByComparingTo("4000.00");
            assertThat(r.auditReceipt().remainingPrincipalAfter()).isEqualByComparingTo("8000.00");
            assertThat(r.outboxEvent().eventType()).isEqualTo(RepaymentConcurrencyOutboxEvent.EVENT_TYPE);
        });

        RepaymentConcurrencyReport report = service.verifyConcurrencyAndReconcile(TENANT_A, loanId);
        assertThat(report.concurrencySafe()).isTrue();
        assertThat(report.primaryExecutions()).isEqualTo(1);
        assertThat(report.idempotentReplays()).isEqualTo(5);
        assertThat(report.rejectedConflicts()).isZero();
        assertThat(report.highestFencingToken()).isEqualTo(6L);
        assertThat(report.scheduleBalanced()).isTrue();
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
        assertThat(report.ledgerReconciliation().chainIntact()).isTrue();
        assertThat(report.ledgerReconciliation().reconciled()).isTrue();
        assertThat(report.ledgerReconciliation().remainingPrincipal()).isEqualByComparingTo("8000.00");
    }

    void initMalformedOverpaymentScenario() {
        auditStore = new InMemoryRepaymentAuditStore();
        concurrencyStore = new InMemoryRepaymentConcurrencyStore();
        service = new RepaymentReconciliationConcurrencyGuardService(
                auditStore, concurrencyStore, RepaymentConcurrencyPolicy.defaults(), FIXED_CLOCK
        );
        loanId = UUID.randomUUID();
        capturedOverpaymentException = null;
        capturedStaleException = null;
        seedStandardLoan();

        service.executeRepaymentConcurrently(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-204-base",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-elms-204-base",
                0L
        ));

        overpaymentRequest = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-204-overpay",
                new BigDecimal("8300.01"),
                "AED",
                "owner",
                "corr-elms-204-overpay",
                1L
        );

        staleVersionRequest = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-204-stale",
                new BigDecimal("4200.00"),
                "AED",
                "owner",
                "corr-elms-204-stale",
                0L
        );
    }

    void validateMalformedRequest() {
        try {
            service.executeRepaymentConcurrently(overpaymentRequest);
        } catch (Exception ex) {
            capturedOverpaymentException = ex;
        }
        try {
            service.executeRepaymentConcurrently(staleVersionRequest);
        } catch (Exception ex) {
            capturedStaleException = ex;
        }
    }

    void assertFailClosedZeroStateCorruption() {
        assertThat(capturedOverpaymentException)
                .isInstanceOf(RepaymentConcurrencyException.class)
                .satisfies(ex -> assertThat(((RepaymentConcurrencyException) ex).reason())
                        .isEqualTo(RepaymentConcurrencyConflictReason.OVERPAYMENT_EXCEEDS_PAYOFF));

        assertThat(capturedStaleException)
                .isInstanceOf(RepaymentConcurrencyException.class)
                .satisfies(ex -> assertThat(((RepaymentConcurrencyException) ex).reason())
                        .isEqualTo(RepaymentConcurrencyConflictReason.STALE_OPTIMISTIC_VERSION));

        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(auditStore.findOutboxEvents(TENANT_A)).hasSize(1);
        assertThat(concurrencyStore.findOutboxEvents(TENANT_A)).hasSize(1);

        RepaymentConcurrencyReport report = service.verifyConcurrencyAndReconcile(TENANT_A, loanId);
        assertThat(report.concurrencySafe()).isTrue();
        assertThat(report.primaryExecutions()).isEqualTo(1);
        assertThat(report.rejectedConflicts()).isEqualTo(2);
        assertThat(report.scheduleBalanced()).isTrue();
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
        assertThat(report.ledgerReconciliation().remainingPrincipal()).isEqualByComparingTo("8000.00");
    }

    private void seedStandardLoan() {
        List<RepaymentScheduleInstallment> installments = List.of(
                new RepaymentScheduleInstallment(1, new BigDecimal("4000.00"), new BigDecimal("300.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO),
                new RepaymentScheduleInstallment(2, new BigDecimal("4000.00"), new BigDecimal("200.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO),
                new RepaymentScheduleInstallment(3, new BigDecimal("4000.00"), new BigDecimal("100.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO)
        );
        auditStore.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A,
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
