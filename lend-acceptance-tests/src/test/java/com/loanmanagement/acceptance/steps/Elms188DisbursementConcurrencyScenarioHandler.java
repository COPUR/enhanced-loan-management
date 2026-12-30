package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditEntry;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditLedgerState;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditOutboxEvent;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditRequest;
import com.loanmanagement.runtime.disbursement.audit.InMemoryDisbursementAuditStore;
import com.loanmanagement.runtime.disbursement.concurrency.ConcurrencyConflictReason;
import com.loanmanagement.runtime.disbursement.concurrency.DisbursementConcurrencyException;
import com.loanmanagement.runtime.disbursement.concurrency.DisbursementConcurrencyGuardService;
import com.loanmanagement.runtime.disbursement.concurrency.DisbursementConcurrencyOutcome;
import com.loanmanagement.runtime.disbursement.concurrency.DisbursementConcurrencyPolicy;
import com.loanmanagement.runtime.disbursement.concurrency.DisbursementConcurrencyReceipt;
import com.loanmanagement.runtime.disbursement.concurrency.DisbursementConcurrencyReport;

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
 * Executable Cucumber scenario handler for ELMS-188:
 * Loan disbursement idempotency guard and ledger reconciliation: concurrency (follow-up 7).
 */
final class Elms188DisbursementConcurrencyScenarioHandler {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T18:00:00Z"), ZoneOffset.UTC);

    private InMemoryDisbursementAuditStore store;
    private DisbursementConcurrencyGuardService service;
    private UUID loanId;
    private List<DisbursementConcurrencyReceipt> herdReceipts;
    private DisbursementAuditRequest conflictingDifferentKeyRequest;
    private DisbursementAuditRequest conflictingPayloadRequest;
    private Exception capturedDifferentKeyException;
    private Exception capturedPayloadConflictException;

    void initValidScenario() {
        store = new InMemoryDisbursementAuditStore();
        service = new DisbursementConcurrencyGuardService(
                store,
                DisbursementConcurrencyPolicy.defaultPolicy(),
                FIXED_CLOCK
        );
        loanId = UUID.randomUUID();
        herdReceipts = new ArrayList<>();
        capturedDifferentKeyException = null;
        capturedPayloadConflictException = null;
        seedLoan(new BigDecimal("35000.00"));
    }

    void processValidRequest() {
        int workers = 6;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<DisbursementConcurrencyReceipt>> futures = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Start latch timed out");
                    }
                    return service.executeDisbursementConcurrently(new DisbursementAuditRequest(
                            TENANT_A,
                            loanId,
                            "idem-cucumber-elms-188-001",
                            new BigDecimal("35000.00"),
                            "AED",
                            "owner",
                            "corr-cucumber-elms-188-" + idx,
                            0L
                    ));
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<DisbursementConcurrencyReceipt> future : futures) {
                herdReceipts.add(future.get(10, TimeUnit.SECONDS));
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Concurrent Cucumber disbursement execution failed", ex);
        } finally {
            pool.shutdownNow();
        }
    }

    void assertAtomicAuditableOutcome() {
        assertThat(herdReceipts).hasSize(6);
        long primaryCount = herdReceipts.stream()
                .filter(r -> r.outcome() == DisbursementConcurrencyOutcome.EXECUTED_PRIMARY)
                .count();
        long replayCount = herdReceipts.stream()
                .filter(DisbursementConcurrencyReceipt::replayed)
                .count();
        Set<UUID> disbursementIds = herdReceipts.stream()
                .map(r -> r.auditReceipt().disbursementId())
                .collect(Collectors.toSet());

        assertThat(primaryCount).isEqualTo(1L);
        assertThat(replayCount).isEqualTo(5L);
        assertThat(disbursementIds).hasSize(1);
        assertThat(herdReceipts).allSatisfy(r ->
                assertThat(r.auditReceipt().outboxEvent().eventType())
                        .isEqualTo(DisbursementAuditOutboxEvent.EVENT_TYPE)
        );

        DisbursementConcurrencyReport report = service.verifyConcurrencyAndReconcile(TENANT_A, loanId);
        assertThat(report.concurrencySafe()).isTrue();
        assertThat(report.primaryExecutions()).isEqualTo(1);
        assertThat(report.idempotentReplays()).isEqualTo(5);
        assertThat(report.rejectedConflicts()).isZero();
        assertThat(report.highestFencingToken()).isEqualTo(6L);
        assertThat(report.ledgerReconciliation().chainIntact()).isTrue();
        assertThat(report.ledgerReconciliation().reconciled()).isTrue();
        assertThat(report.ledgerReconciliation().auditedDisbursedPrincipal()).isEqualByComparingTo("35000.00");
        assertThat(report.ledgerReconciliation().variance()).isEqualByComparingTo("0.00");
    }

    void initMalformedScenario() {
        store = new InMemoryDisbursementAuditStore();
        service = new DisbursementConcurrencyGuardService(
                store,
                DisbursementConcurrencyPolicy.defaultPolicy(),
                FIXED_CLOCK
        );
        loanId = UUID.randomUUID();
        capturedDifferentKeyException = null;
        capturedPayloadConflictException = null;
        seedLoan(new BigDecimal("20000.00"));

        service.executeDisbursementConcurrently(new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-188-guard",
                new BigDecimal("20000.00"),
                "AED",
                "owner",
                "corr-elms-188-base",
                0L
        ));

        conflictingDifferentKeyRequest = new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-188-other-key",
                new BigDecimal("20000.00"),
                "AED",
                "owner",
                "corr-elms-188-other",
                0L
        );

        conflictingPayloadRequest = new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-188-guard",
                new BigDecimal("21000.00"),
                "AED",
                "owner",
                "corr-elms-188-tampered",
                0L
        );
    }

    void validateMalformedRequest() {
        try {
            service.executeDisbursementConcurrently(conflictingDifferentKeyRequest);
        } catch (Exception ex) {
            capturedDifferentKeyException = ex;
        }
        try {
            service.executeDisbursementConcurrently(conflictingPayloadRequest);
        } catch (Exception ex) {
            capturedPayloadConflictException = ex;
        }
    }

    void assertFailClosedZeroStateCorruption() {
        assertThat(capturedDifferentKeyException)
                .isInstanceOf(DisbursementConcurrencyException.class)
                .satisfies(ex -> assertThat(((DisbursementConcurrencyException) ex).reason())
                        .isEqualTo(ConcurrencyConflictReason.ALREADY_DISBURSED_DIFFERENT_KEY));

        assertThat(capturedPayloadConflictException)
                .isInstanceOf(DisbursementConcurrencyException.class)
                .satisfies(ex -> assertThat(((DisbursementConcurrencyException) ex).reason())
                        .isEqualTo(ConcurrencyConflictReason.IDEMPOTENCY_PAYLOAD_CONFLICT));

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);

        DisbursementConcurrencyReport report = service.verifyConcurrencyAndReconcile(TENANT_A, loanId);
        assertThat(report.concurrencySafe()).isTrue();
        assertThat(report.primaryExecutions()).isEqualTo(1);
        assertThat(report.rejectedConflicts()).isEqualTo(2);
        assertThat(report.ledgerReconciliation().chainIntact()).isTrue();
        assertThat(report.ledgerReconciliation().reconciled()).isTrue();
        assertThat(report.ledgerReconciliation().auditedDisbursedPrincipal()).isEqualByComparingTo("20000.00");
        assertThat(report.ledgerReconciliation().variance()).isEqualByComparingTo("0.00");
    }

    private void seedLoan(BigDecimal principal) {
        store.seedLoan(new DisbursementAuditLedgerState(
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
