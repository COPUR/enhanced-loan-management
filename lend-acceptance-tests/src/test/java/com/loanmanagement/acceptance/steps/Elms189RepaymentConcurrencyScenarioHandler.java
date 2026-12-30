package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.repayment.audit.InMemoryRepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditEntry;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditVerificationReport;
import com.loanmanagement.runtime.repayment.audit.RepaymentBalanceDriftException;
import com.loanmanagement.runtime.repayment.audit.RepaymentLedgerStatus;
import com.loanmanagement.runtime.repayment.audit.RepaymentReconciliationAuditTrailService;
import com.loanmanagement.runtime.repayment.audit.RepaymentScheduleInstallment;
import com.loanmanagement.runtime.repayment.concurrency.ConcurrencyMode;
import com.loanmanagement.runtime.repayment.concurrency.InMemoryRepaymentConcurrencyStore;
import com.loanmanagement.runtime.repayment.concurrency.RepaymentConcurrencyOutcome;
import com.loanmanagement.runtime.repayment.concurrency.RepaymentConcurrencyOutboxEvent;
import com.loanmanagement.runtime.repayment.concurrency.RepaymentConcurrencyPolicy;
import com.loanmanagement.runtime.repayment.concurrency.RepaymentConcurrencyStatus;
import com.loanmanagement.runtime.repayment.concurrency.RepaymentConcurrencyVerificationReport;
import com.loanmanagement.runtime.repayment.concurrency.RepaymentReconciliationConcurrencyService;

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

/**
 * Executable Cucumber scenario handler for ELMS-189:
 * Loan repayment schedule reconciliation and principal-interest balance check: concurrency (follow-up 8).
 */
final class Elms189RepaymentConcurrencyScenarioHandler {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T22:00:00Z"), ZoneOffset.UTC);

    private InMemoryRepaymentAuditStore auditStore;
    private InMemoryRepaymentConcurrencyStore concurrencyStore;
    private RepaymentReconciliationAuditTrailService auditService;
    private RepaymentReconciliationConcurrencyService concurrencyService;
    private UUID loanId;
    private List<RepaymentConcurrencyOutcome> stormOutcomes;
    private RepaymentAuditRequest overpaymentRequest;
    private Exception capturedException;

    void initValidScenario() {
        auditStore = new InMemoryRepaymentAuditStore();
        concurrencyStore = new InMemoryRepaymentConcurrencyStore();
        auditService = new RepaymentReconciliationAuditTrailService(auditStore, FIXED_CLOCK);
        concurrencyService = new RepaymentReconciliationConcurrencyService(
                auditService,
                auditStore,
                concurrencyStore,
                new RepaymentConcurrencyPolicy(ConcurrencyMode.SERIALIZED_RETRY, 4, Duration.ofSeconds(5)),
                FIXED_CLOCK
        );
        loanId = UUID.randomUUID();
        stormOutcomes = new ArrayList<>();
        capturedException = null;
        seedStandardLoan();
    }

    void processValidRequest() {
        int threads = 4;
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
                            "idem-cucumber-elms-189-001",
                            new BigDecimal("4300.00"),
                            "AED",
                            "owner",
                            "corr-cucumber-elms-189-" + idx,
                            0L
                    ));
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<RepaymentConcurrencyOutcome> future : futures) {
                stormOutcomes.add(future.get(10, TimeUnit.SECONDS));
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Concurrent Cucumber execution failed", ex);
        }
    }

    void assertAtomicAuditableOutcome() {
        assertThat(stormOutcomes).hasSize(4);
        long committed = stormOutcomes.stream()
                .filter(o -> !o.replayed() && o.status() == RepaymentConcurrencyStatus.COMMITTED)
                .count();
        long replayed = stormOutcomes.stream()
                .filter(o -> o.replayed() && o.status() == RepaymentConcurrencyStatus.REPLAYED)
                .count();
        assertThat(committed).isEqualTo(1L);
        assertThat(replayed).isEqualTo(3L);

        UUID canonicalRepaymentId = stormOutcomes.getFirst().repaymentReceipt().repaymentId();
        for (RepaymentConcurrencyOutcome outcome : stormOutcomes) {
            assertThat(outcome.repaymentReceipt().repaymentId()).isEqualTo(canonicalRepaymentId);
            assertThat(outcome.outboxEvent().eventType()).isEqualTo(RepaymentConcurrencyOutboxEvent.EVENT_TYPE);
        }

        RepaymentAuditVerificationReport ledgerReport = auditService.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(ledgerReport.chainIntact()).isTrue();
        assertThat(ledgerReport.scheduleBalanced()).isTrue();
        assertThat(ledgerReport.reconciled()).isTrue();
        assertThat(ledgerReport.remainingPrincipal()).isEqualByComparingTo("8000.00");
        assertThat(ledgerReport.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(ledgerReport.interestVariance()).isEqualByComparingTo("0.00");

        RepaymentConcurrencyVerificationReport concurrencyReport =
                concurrencyService.verifyConcurrencyIntegrity(TENANT_A, loanId);
        assertThat(concurrencyReport.eventChainIntact()).isTrue();
        assertThat(concurrencyReport.ledgerReconciled()).isTrue();
        assertThat(concurrencyReport.committedCount()).isEqualTo(1);
        assertThat(concurrencyReport.replayedCount()).isEqualTo(3);
    }

    void initMalformedOverpaymentScenario() {
        initValidScenario();
        concurrencyService.executeConcurrently(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-189-base",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-elms-189-base",
                0L
        ));
        overpaymentRequest = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-189-overpay",
                new BigDecimal("8300.01"),
                "AED",
                "owner",
                "corr-elms-189-overpay",
                1L
        );
    }

    void validateMalformedRequest() {
        try {
            concurrencyService.executeConcurrently(overpaymentRequest);
        } catch (Exception ex) {
            capturedException = ex;
        }
    }

    void assertFailClosedZeroStateCorruption() {
        assertThat(capturedException)
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("OVERPAYMENT_EXCEEDS_PAYOFF");

        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(auditStore.findOutboxEvents(TENANT_A)).hasSize(1);

        RepaymentAuditVerificationReport ledgerReport = auditService.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(ledgerReport.chainIntact()).isTrue();
        assertThat(ledgerReport.scheduleBalanced()).isTrue();
        assertThat(ledgerReport.reconciled()).isTrue();
        assertThat(ledgerReport.remainingPrincipal()).isEqualByComparingTo("8000.00");
        assertThat(ledgerReport.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(ledgerReport.interestVariance()).isEqualByComparingTo("0.00");

        RepaymentConcurrencyVerificationReport concurrencyReport =
                concurrencyService.verifyConcurrencyIntegrity(TENANT_A, loanId);
        assertThat(concurrencyReport.eventChainIntact()).isTrue();
        assertThat(concurrencyReport.ledgerReconciled()).isTrue();
        assertThat(concurrencyReport.conflictCount()).isEqualTo(1);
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
