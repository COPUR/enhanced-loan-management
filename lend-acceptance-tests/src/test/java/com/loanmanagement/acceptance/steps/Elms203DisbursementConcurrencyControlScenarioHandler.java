package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditEntry;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditLedgerState;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditOutboxEvent;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditRequest;
import com.loanmanagement.runtime.disbursement.audit.InMemoryDisbursementAuditStore;
import com.loanmanagement.runtime.disbursement.concurrencyguard.DisbursementConcurrencyControlException;
import com.loanmanagement.runtime.disbursement.concurrencyguard.DisbursementConcurrencyControlOutcome;
import com.loanmanagement.runtime.disbursement.concurrencyguard.DisbursementConcurrencyControlPolicy;
import com.loanmanagement.runtime.disbursement.concurrencyguard.DisbursementConcurrencyControlReceipt;
import com.loanmanagement.runtime.disbursement.concurrencyguard.DisbursementConcurrencyControlService;
import com.loanmanagement.runtime.disbursement.concurrencyguard.DisbursementConcurrencyOutboxEvent;
import com.loanmanagement.runtime.disbursement.concurrencyguard.DisbursementConcurrencyVerificationReport;
import com.loanmanagement.runtime.disbursement.concurrencyguard.DisbursementConcurrencyViolationReason;
import com.loanmanagement.runtime.disbursement.concurrencyguard.InMemoryDisbursementConcurrencyControlStore;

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
 * Executable Cucumber scenario handler for ELMS-203:
 * Loan disbursement idempotency guard and ledger reconciliation: concurrency (follow-up 19).
 */
final class Elms203DisbursementConcurrencyControlScenarioHandler {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2027-01-02T14:40:00Z"), ZoneOffset.UTC);

    private InMemoryDisbursementAuditStore auditStore;
    private InMemoryDisbursementConcurrencyControlStore controlStore;
    private DisbursementConcurrencyControlService service;
    private UUID loanId;
    private List<DisbursementConcurrencyControlReceipt> herdReceipts;
    private DisbursementAuditRequest duplicatePayloadConflictRequest;
    private DisbursementAuditRequest conflictingDifferentKeyRequest;
    private Exception capturedPayloadConflictException;
    private Exception capturedDifferentKeyException;
    private Exception capturedStaleFencingException;

    void initValidScenario() {
        auditStore = new InMemoryDisbursementAuditStore();
        controlStore = new InMemoryDisbursementConcurrencyControlStore();
        service = new DisbursementConcurrencyControlService(
                auditStore,
                controlStore,
                DisbursementConcurrencyControlPolicy.defaultPolicy(),
                FIXED_CLOCK
        );
        loanId = UUID.randomUUID();
        herdReceipts = new ArrayList<>();
        capturedPayloadConflictException = null;
        capturedDifferentKeyException = null;
        capturedStaleFencingException = null;
        seedLoan(new BigDecimal("48000.00"));
    }

    void processValidRequest() {
        int workers = 6;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<DisbursementConcurrencyControlReceipt>> futures = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Start latch timed out");
                    }
                    return service.executeDisbursement(new DisbursementAuditRequest(
                            TENANT_A,
                            loanId,
                            "idem-cucumber-elms-203-001",
                            new BigDecimal("48000.00"),
                            "AED",
                            "owner",
                            "corr-cucumber-elms-203-" + idx,
                            0L
                    ));
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<DisbursementConcurrencyControlReceipt> future : futures) {
                herdReceipts.add(future.get(10, TimeUnit.SECONDS));
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Concurrent Cucumber ELMS-203 execution failed", ex);
        } finally {
            pool.shutdownNow();
        }
    }

    void assertAtomicAuditableOutcome() {
        assertThat(herdReceipts).hasSize(6);
        long primaryCount = herdReceipts.stream()
                .filter(r -> r.outcome() == DisbursementConcurrencyControlOutcome.EXECUTED_PRIMARY)
                .count();
        long replayCount = herdReceipts.stream()
                .filter(DisbursementConcurrencyControlReceipt::replayed)
                .count();
        Set<UUID> disbursementIds = herdReceipts.stream()
                .map(r -> r.auditReceipt().disbursementId())
                .collect(Collectors.toSet());

        assertThat(primaryCount).isEqualTo(1L);
        assertThat(replayCount).isEqualTo(5L);
        assertThat(disbursementIds).hasSize(1);
        assertThat(herdReceipts).allSatisfy(r -> {
            assertThat(r.auditReceipt().outboxEvent().eventType())
                    .isEqualTo(DisbursementAuditOutboxEvent.EVENT_TYPE);
            assertThat(r.concurrencyOutboxEvent().eventType())
                    .isEqualTo(DisbursementConcurrencyOutboxEvent.EVENT_TYPE);
        });

        DisbursementConcurrencyVerificationReport report =
                service.verifyConcurrentReconciliation(TENANT_A, loanId);
        assertThat(report.concurrencySafe()).isTrue();
        assertThat(report.primaryExecutions()).isEqualTo(1);
        assertThat(report.idempotentReplays()).isEqualTo(5);
        assertThat(report.rejectedConflicts()).isZero();
        assertThat(report.activeLeaseHeld()).isFalse();
        assertThat(report.highestFencingToken()).isEqualTo(6L);
        assertThat(report.ledgerReconciliation().chainIntact()).isTrue();
        assertThat(report.ledgerReconciliation().reconciled()).isTrue();
        assertThat(report.ledgerReconciliation().auditedDisbursedPrincipal()).isEqualByComparingTo("48000.00");
        assertThat(report.ledgerReconciliation().variance()).isEqualByComparingTo("0.00");
    }

    void initMalformedScenario() {
        auditStore = new InMemoryDisbursementAuditStore();
        controlStore = new InMemoryDisbursementConcurrencyControlStore();
        service = new DisbursementConcurrencyControlService(
                auditStore,
                controlStore,
                DisbursementConcurrencyControlPolicy.defaultPolicy(),
                FIXED_CLOCK
        );
        loanId = UUID.randomUUID();
        capturedPayloadConflictException = null;
        capturedDifferentKeyException = null;
        capturedStaleFencingException = null;
        seedLoan(new BigDecimal("26000.00"));

        service.executeDisbursement(new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-203-guard",
                new BigDecimal("26000.00"),
                "AED",
                "owner",
                "corr-elms-203-base",
                0L
        ));

        duplicatePayloadConflictRequest = new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-203-guard",
                new BigDecimal("26500.00"),
                "AED",
                "owner",
                "corr-elms-203-tampered",
                0L
        );

        conflictingDifferentKeyRequest = new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-203-other-key",
                new BigDecimal("26000.00"),
                "AED",
                "owner",
                "corr-elms-203-other",
                0L
        );
    }

    void validateMalformedRequest() {
        try {
            service.executeDisbursement(duplicatePayloadConflictRequest);
        } catch (Exception ex) {
            capturedPayloadConflictException = ex;
        }
        try {
            service.executeDisbursement(conflictingDifferentKeyRequest);
        } catch (Exception ex) {
            capturedDifferentKeyException = ex;
        }
        try {
            service.commitWithExplicitFencingToken(conflictingDifferentKeyRequest, 1L);
        } catch (Exception ex) {
            capturedStaleFencingException = ex;
        }
    }

    void assertFailClosedZeroStateCorruption() {
        assertThat(capturedPayloadConflictException)
                .isInstanceOf(DisbursementConcurrencyControlException.class)
                .satisfies(ex -> assertThat(((DisbursementConcurrencyControlException) ex).reason())
                        .isEqualTo(DisbursementConcurrencyViolationReason.IDEMPOTENCY_PAYLOAD_CONFLICT));

        assertThat(capturedDifferentKeyException)
                .isInstanceOf(DisbursementConcurrencyControlException.class)
                .satisfies(ex -> assertThat(((DisbursementConcurrencyControlException) ex).reason())
                        .isEqualTo(DisbursementConcurrencyViolationReason.ALREADY_DISBURSED_DIFFERENT_KEY));

        assertThat(capturedStaleFencingException)
                .isInstanceOf(DisbursementConcurrencyControlException.class)
                .satisfies(ex -> assertThat(((DisbursementConcurrencyControlException) ex).reason())
                        .isEqualTo(DisbursementConcurrencyViolationReason.STALE_FENCING_TOKEN));

        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(auditStore.findOutboxEvents(TENANT_A)).hasSize(1);
        assertThat(service.findOutboxEvents(TENANT_A)).hasSize(1);

        DisbursementConcurrencyVerificationReport report =
                service.verifyConcurrentReconciliation(TENANT_A, loanId);
        assertThat(report.concurrencySafe()).isTrue();
        assertThat(report.primaryExecutions()).isEqualTo(1);
        assertThat(report.rejectedConflicts()).isEqualTo(3);
        assertThat(report.activeLeaseHeld()).isFalse();
        assertThat(report.ledgerReconciliation().chainIntact()).isTrue();
        assertThat(report.ledgerReconciliation().reconciled()).isTrue();
        assertThat(report.ledgerReconciliation().auditedDisbursedPrincipal()).isEqualByComparingTo("26000.00");
        assertThat(report.ledgerReconciliation().variance()).isEqualByComparingTo("0.00");
    }

    private void seedLoan(BigDecimal principal) {
        auditStore.seedLoan(new DisbursementAuditLedgerState(
                TENANT_A,
                loanId,
                principal,
                "AED",
                false,
                0L,
                0L,
                DisbursementAuditEntry.GENESIS_HASH
        ));
    }
}
