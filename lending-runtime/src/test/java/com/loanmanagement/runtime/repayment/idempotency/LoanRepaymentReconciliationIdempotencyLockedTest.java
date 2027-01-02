package com.loanmanagement.runtime.repayment.idempotency;

import com.loanmanagement.runtime.repayment.audit.InMemoryRepaymentAuditStore;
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

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Locked red-first acceptance and unit test suite for ELMS-198:
 * Loan repayment schedule reconciliation and principal-interest balance check: idempotency (follow-up 14).
 */
class LoanRepaymentReconciliationIdempotencyLockedTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Instant BASE_TIME = Instant.parse("2027-01-02T03:00:00Z");

    private static RepaymentAuditLedgerState sampleThreeInstallmentLoan(UUID tenantId, UUID loanId) {
        List<RepaymentScheduleInstallment> installments = List.of(
                new RepaymentScheduleInstallment(1, new BigDecimal("4000.00"), new BigDecimal("300.00"),
                        new BigDecimal("0.00"), new BigDecimal("0.00")),
                new RepaymentScheduleInstallment(2, new BigDecimal("4000.00"), new BigDecimal("200.00"),
                        new BigDecimal("0.00"), new BigDecimal("0.00")),
                new RepaymentScheduleInstallment(3, new BigDecimal("4000.00"), new BigDecimal("100.00"),
                        new BigDecimal("0.00"), new BigDecimal("0.00"))
        );
        return new RepaymentAuditLedgerState(
                tenantId,
                loanId,
                "AED",
                new BigDecimal("12000.00"),
                new BigDecimal("12000.00"),
                new BigDecimal("600.00"),
                new BigDecimal("0.00"),
                new BigDecimal("0.00"),
                RepaymentLedgerStatus.ACTIVE,
                0L,
                0L,
                RepaymentAuditEntry.GENESIS_HASH,
                installments
        );
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        private MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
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

    @Test
    void executesRepaymentOnceAndReplaysIdempotentlyWithZeroDuplicateLedgerMutationAndIntactHashChain() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentIdempotencyStore idempotencyStore = new InMemoryRepaymentIdempotencyStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, clock);
        RepaymentReconciliationIdempotencyService service = new RepaymentReconciliationIdempotencyService(
                auditService, auditStore, idempotencyStore, RepaymentIdempotencyPolicy.defaults(), clock
        );

        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        RepaymentAuditRequest firstRequest = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-198-happy-001",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-elms-198-001",
                0L
        );

        RepaymentIdempotencyOutcome first = service.executeIdempotently(firstRequest);

        assertThat(first.replayed()).isFalse();
        assertThat(first.status()).isEqualTo(RepaymentIdempotencyStatus.COMPLETED);
        assertThat(first.replayCount()).isEqualTo(0);
        assertThat(first.outboxEvent().eventType()).isEqualTo(RepaymentIdempotencyOutboxEvent.EVENT_TYPE);
        assertThat(first.latestEvent().eventType()).isEqualTo(RepaymentIdempotencyEventType.REPAYMENT_COMMITTED);
        assertThat(first.repaymentReceipt().interestApplied()).isEqualByComparingTo("300.00");
        assertThat(first.repaymentReceipt().principalApplied()).isEqualByComparingTo("4000.00");
        assertThat(first.repaymentReceipt().remainingPrincipalAfter()).isEqualByComparingTo("8000.00");
        assertThat(first.repaymentReceipt().remainingInterestAfter()).isEqualByComparingTo("300.00");
        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);

        clock.advance(Duration.ofSeconds(15));
        RepaymentAuditRequest retryWithNewCorrelation = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-198-happy-001",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-elms-198-retry-002",
                0L
        );
        RepaymentIdempotencyOutcome replay1 = service.executeIdempotently(retryWithNewCorrelation);

        assertThat(replay1.replayed()).isTrue();
        assertThat(replay1.status()).isEqualTo(RepaymentIdempotencyStatus.COMPLETED);
        assertThat(replay1.replayCount()).isEqualTo(1);
        assertThat(replay1.recordId()).isEqualTo(first.recordId());
        assertThat(replay1.repaymentReceipt().repaymentId()).isEqualTo(first.repaymentReceipt().repaymentId());
        assertThat(replay1.repaymentReceipt().remainingPrincipalAfter()).isEqualByComparingTo("8000.00");
        assertThat(replay1.repaymentReceipt().remainingInterestAfter()).isEqualByComparingTo("300.00");
        assertThat(replay1.latestEvent().eventType()).isEqualTo(RepaymentIdempotencyEventType.IDEMPOTENT_REPLAY);

        // Ledger must NOT be mutated again on idempotent replay
        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(auditStore.findLoan(TENANT_A, loanId).orElseThrow().version()).isEqualTo(1L);

        clock.advance(Duration.ofSeconds(15));
        RepaymentIdempotencyOutcome replay2 = service.executeIdempotently(retryWithNewCorrelation);
        assertThat(replay2.replayed()).isTrue();
        assertThat(replay2.replayCount()).isEqualTo(2);
        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);

        RepaymentIdempotencyVerificationReport report =
                service.verifyIdempotencyAuditAndReconcile(TENANT_A, first.recordId());
        assertThat(report.eventChainIntact()).isTrue();
        assertThat(report.ledgerReconciled()).isTrue();
        assertThat(report.scheduleBalanced()).isTrue();
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
        assertThat(report.totalEvents()).isEqualTo(4);
        assertThat(report.replayCount()).isEqualTo(2);
        assertThat(report.failureReason()).isEmpty();
    }

    @Test
    void rejectsConflictingPayloadReuseOfIdempotencyKeyFailClosedWithAuditableConflictAndZeroLedgerMutation() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentIdempotencyStore idempotencyStore = new InMemoryRepaymentIdempotencyStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, clock);
        RepaymentReconciliationIdempotencyService service = new RepaymentReconciliationIdempotencyService(
                auditService, auditStore, idempotencyStore, RepaymentIdempotencyPolicy.defaults(), clock
        );

        UUID loanId = UUID.randomUUID();
        UUID otherLoanId = UUID.randomUUID();
        auditStore.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));
        auditStore.seedLoan(sampleThreeInstallmentLoan(TENANT_A, otherLoanId));

        RepaymentIdempotencyOutcome first = service.executeIdempotently(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-198-conflict-001",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-original",
                0L
        ));

        RepaymentAuditRequest tamperedAmount = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-198-conflict-001",
                new BigDecimal("4500.00"),
                "AED",
                "owner",
                "corr-tampered-amount",
                1L
        );
        assertThatThrownBy(() -> service.executeIdempotently(tamperedAmount))
                .isInstanceOf(RepaymentIdempotencyConflictException.class)
                .hasMessageContaining("idem-elms-198-conflict-001");

        RepaymentAuditRequest tamperedLoan = new RepaymentAuditRequest(
                TENANT_A,
                otherLoanId,
                "idem-elms-198-conflict-001",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-tampered-loan",
                0L
        );
        assertThatThrownBy(() -> service.executeIdempotently(tamperedLoan))
                .isInstanceOf(RepaymentIdempotencyConflictException.class)
                .hasMessageContaining("idem-elms-198-conflict-001");

        // Zero ledger corruption on either loan
        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(auditStore.findAuditTrail(TENANT_A, otherLoanId)).isEmpty();

        RepaymentAuditVerificationReport ledgerReport = auditService.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(ledgerReport.reconciled()).isTrue();
        assertThat(ledgerReport.remainingPrincipal()).isEqualByComparingTo("8000.00");
        assertThat(ledgerReport.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(ledgerReport.interestVariance()).isEqualByComparingTo("0.00");

        // Conflict rejections are durably appended in the hash-chained idempotency journal
        List<RepaymentIdempotencyEvent> events = idempotencyStore.findEvents(TENANT_A, first.recordId());
        assertThat(events).hasSize(4);
        assertThat(events.get(2).eventType()).isEqualTo(RepaymentIdempotencyEventType.CONFLICT_REJECTED);
        assertThat(events.get(3).eventType()).isEqualTo(RepaymentIdempotencyEventType.CONFLICT_REJECTED);

        RepaymentIdempotencyVerificationReport report =
                service.verifyIdempotencyAuditAndReconcile(TENANT_A, first.recordId());
        assertThat(report.eventChainIntact()).isTrue();
        assertThat(report.ledgerReconciled()).isTrue();
        assertThat(report.replayCount()).isEqualTo(0);
    }

    @Test
    void rejectsOverpaymentNegativeBalanceDriftAndStaleVersionPreFlightWithZeroStateMutation() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentIdempotencyStore idempotencyStore = new InMemoryRepaymentIdempotencyStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, clock);
        RepaymentReconciliationIdempotencyService service = new RepaymentReconciliationIdempotencyService(
                auditService, auditStore, idempotencyStore, RepaymentIdempotencyPolicy.defaults(), clock
        );

        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        service.executeIdempotently(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-198-base-001",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-base",
                0L
        ));

        // Overpayment exceeding remaining 8300.00 payoff must fail closed pre-flight
        RepaymentAuditRequest overpayment = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-198-overpay-001",
                new BigDecimal("8300.01"),
                "AED",
                "owner",
                "corr-overpay",
                1L
        );
        assertThatThrownBy(() -> service.executeIdempotently(overpayment))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("OVERPAYMENT_EXCEEDS_PAYOFF");

        assertThat(idempotencyStore.findByKey(TENANT_A, "idem-elms-198-overpay-001")).isEmpty();
        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);

        // Stale optimistic lock version must fail closed pre-flight
        RepaymentAuditRequest staleVersion = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-198-stale-001",
                new BigDecimal("4200.00"),
                "AED",
                "owner",
                "corr-stale",
                0L
        );
        assertThatThrownBy(() -> service.executeIdempotently(staleVersion))
                .isInstanceOf(OptimisticLockingFailureException.class);
        assertThat(idempotencyStore.findByKey(TENANT_A, "idem-elms-198-stale-001")).isEmpty();

        // Pre-existing negative/broken principal conservation drift fails closed pre-flight
        UUID driftedLoanId = UUID.randomUUID();
        List<RepaymentScheduleInstallment> driftedInstallments = List.of(
                new RepaymentScheduleInstallment(1, new BigDecimal("5000.00"), new BigDecimal("200.00"),
                        new BigDecimal("0.00"), new BigDecimal("0.00"))
        );
        auditStore.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A,
                driftedLoanId,
                "AED",
                new BigDecimal("5000.00"),
                new BigDecimal("4900.00"),
                new BigDecimal("200.00"),
                new BigDecimal("0.00"),
                new BigDecimal("0.00"),
                RepaymentLedgerStatus.ACTIVE,
                0L,
                0L,
                RepaymentAuditEntry.GENESIS_HASH,
                driftedInstallments
        ));

        RepaymentAuditRequest driftRequest = new RepaymentAuditRequest(
                TENANT_A,
                driftedLoanId,
                "idem-elms-198-drift-001",
                new BigDecimal("1000.00"),
                "AED",
                "owner",
                "corr-drift",
                0L
        );
        assertThatThrownBy(() -> service.executeIdempotently(driftRequest))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("PRE_REPAYMENT_BALANCE_DRIFT");
        assertThat(idempotencyStore.findByKey(TENANT_A, "idem-elms-198-drift-001")).isEmpty();
        assertThat(auditStore.findAuditTrail(TENANT_A, driftedLoanId)).isEmpty();
    }

    @Test
    void blocksConcurrentInProgressDuplicateAndReclaimsExpiredStaleLeaseSafely() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentIdempotencyStore idempotencyStore = new InMemoryRepaymentIdempotencyStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, clock);
        RepaymentIdempotencyPolicy policy = new RepaymentIdempotencyPolicy(
                Duration.ofHours(24), Duration.ofSeconds(30), 10, 128
        );
        RepaymentReconciliationIdempotencyService service = new RepaymentReconciliationIdempotencyService(
                auditService, auditStore, idempotencyStore, policy, clock
        );

        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        RepaymentAuditRequest request = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-198-inflight-001",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-inflight-1",
                0L
        );
        String fingerprint = RepaymentReconciliationIdempotencyService.computePayloadFingerprint(request);
        UUID existingRecordId = UUID.randomUUID();
        String claimHash = RepaymentIdempotencyEvent.computeEntryHash(
                TENANT_A,
                existingRecordId,
                loanId,
                1L,
                RepaymentIdempotencyEventType.CLAIM_ACQUIRED,
                request.idempotencyKey(),
                fingerprint,
                "owner",
                "corr-crashed-worker",
                "IN_PROGRESS claim acquired",
                RepaymentIdempotencyEvent.GENESIS_HASH,
                BASE_TIME
        );
        RepaymentIdempotencyEvent claimEvent = new RepaymentIdempotencyEvent(
                UUID.randomUUID(),
                TENANT_A,
                existingRecordId,
                loanId,
                1L,
                RepaymentIdempotencyEventType.CLAIM_ACQUIRED,
                request.idempotencyKey(),
                fingerprint,
                "owner",
                "corr-crashed-worker",
                "IN_PROGRESS claim acquired",
                RepaymentIdempotencyEvent.GENESIS_HASH,
                claimHash,
                BASE_TIME
        );
        RepaymentIdempotencyRecord inFlight = new RepaymentIdempotencyRecord(
                existingRecordId,
                TENANT_A,
                loanId,
                request.idempotencyKey(),
                fingerprint,
                new BigDecimal("4300.00"),
                "AED",
                RepaymentIdempotencyStatus.IN_PROGRESS,
                0,
                0L,
                1L,
                claimHash,
                BASE_TIME,
                BASE_TIME,
                BASE_TIME.plus(Duration.ofHours(24)),
                BASE_TIME.plus(Duration.ofSeconds(30)),
                null
        );
        idempotencyStore.seedRecord(inFlight, List.of(claimEvent));

        // While lease is active (+5s), duplicate request fails closed with IN_PROGRESS exception
        clock.advance(Duration.ofSeconds(5));
        assertThatThrownBy(() -> service.executeIdempotently(request))
                .isInstanceOf(RepaymentIdempotencyInProgressException.class)
                .hasMessageContaining("idem-elms-198-inflight-001");
        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).isEmpty();

        // After lease expires (+31s total), stale lease is safely reclaimed and repayment completes once
        clock.advance(Duration.ofSeconds(26));
        RepaymentIdempotencyOutcome reclaimed = service.executeIdempotently(request);

        assertThat(reclaimed.replayed()).isFalse();
        assertThat(reclaimed.recordId()).isEqualTo(existingRecordId);
        assertThat(reclaimed.status()).isEqualTo(RepaymentIdempotencyStatus.COMPLETED);
        assertThat(reclaimed.repaymentReceipt().remainingPrincipalAfter()).isEqualByComparingTo("8000.00");
        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);

        List<RepaymentIdempotencyEvent> events = idempotencyStore.findEvents(TENANT_A, existingRecordId);
        assertThat(events).extracting(RepaymentIdempotencyEvent::eventType).containsExactly(
                RepaymentIdempotencyEventType.CLAIM_ACQUIRED,
                RepaymentIdempotencyEventType.IN_PROGRESS_REJECTED,
                RepaymentIdempotencyEventType.LEASE_RECLAIMED,
                RepaymentIdempotencyEventType.REPAYMENT_COMMITTED
        );

        RepaymentIdempotencyVerificationReport report =
                service.verifyIdempotencyAuditAndReconcile(TENANT_A, existingRecordId);
        assertThat(report.eventChainIntact()).isTrue();
        assertThat(report.ledgerReconciled()).isTrue();
    }

    @Test
    void enforcesRetentionTtlExpiryExplicitTransitionAndMaxReplayLimit() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentIdempotencyStore idempotencyStore = new InMemoryRepaymentIdempotencyStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, clock);
        RepaymentIdempotencyPolicy policy = new RepaymentIdempotencyPolicy(
                Duration.ofHours(1), Duration.ofSeconds(30), 2, 128
        );
        RepaymentReconciliationIdempotencyService service = new RepaymentReconciliationIdempotencyService(
                auditService, auditStore, idempotencyStore, policy, clock
        );

        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        RepaymentAuditRequest maxReplayReq = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-198-maxreplay",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-maxreplay",
                0L
        );
        service.executeIdempotently(maxReplayReq);
        assertThat(service.executeIdempotently(maxReplayReq).replayCount()).isEqualTo(1);
        assertThat(service.executeIdempotently(maxReplayReq).replayCount()).isEqualTo(2);

        assertThatThrownBy(() -> service.executeIdempotently(maxReplayReq))
                .isInstanceOf(RepaymentIdempotencyExpiredException.class)
                .hasMessageContaining("MAX_REPLAY_LIMIT_EXCEEDED");

        // Second repayment on same loan with fresh key, then advance past retention TTL
        RepaymentAuditRequest expiringReq = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-198-ttl",
                new BigDecimal("4200.00"),
                "AED",
                "owner",
                "corr-ttl",
                1L
        );
        RepaymentIdempotencyOutcome executed = service.executeIdempotently(expiringReq);
        assertThat(executed.repaymentReceipt().remainingPrincipalAfter()).isEqualByComparingTo("4000.00");

        clock.advance(Duration.ofMinutes(61));
        assertThatThrownBy(() -> service.executeIdempotently(expiringReq))
                .isInstanceOf(RepaymentIdempotencyExpiredException.class)
                .hasMessageContaining("IDEMPOTENCY_KEY_EXPIRED");

        RepaymentIdempotencyRecord expiredRecord =
                service.expireKey(TENANT_A, "idem-elms-198-ttl", "owner", "corr-expire-1");
        assertThat(expiredRecord.status()).isEqualTo(RepaymentIdempotencyStatus.EXPIRED);

        RepaymentIdempotencyVerificationReport report =
                service.verifyIdempotencyAuditAndReconcile(TENANT_A, executed.recordId());
        assertThat(report.eventChainIntact()).isTrue();
        assertThat(report.ledgerReconciled()).isTrue();
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
    }

    @Test
    void enforcesCrossTenantIsolationDetectsTamperedEventChainAndValidatesV198MigrationContract() throws IOException {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentIdempotencyStore idempotencyStore = new InMemoryRepaymentIdempotencyStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, clock);
        RepaymentReconciliationIdempotencyService service = new RepaymentReconciliationIdempotencyService(
                auditService, auditStore, idempotencyStore, RepaymentIdempotencyPolicy.defaults(), clock
        );

        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        RepaymentIdempotencyOutcome outcome = service.executeIdempotently(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-198-rls",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-rls",
                0L
        ));

        // Cross-tenant execution & verification fail closed with SecurityException
        RepaymentAuditRequest crossTenantRequest = new RepaymentAuditRequest(
                TENANT_B,
                loanId,
                "idem-elms-198-rls-cross",
                new BigDecimal("4200.00"),
                "AED",
                "owner",
                "corr-cross",
                1L
        );
        assertThatThrownBy(() -> service.executeIdempotently(crossTenantRequest))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.verifyIdempotencyAuditAndReconcile(TENANT_B, outcome.recordId()))
                .isInstanceOf(SecurityException.class);

        // Tampering with an event in the journal is detected immediately
        List<RepaymentIdempotencyEvent> events = idempotencyStore.findEvents(TENANT_A, outcome.recordId());
        RepaymentIdempotencyEvent original = events.get(1);
        RepaymentIdempotencyEvent tampered = new RepaymentIdempotencyEvent(
                original.eventId(),
                original.tenantId(),
                original.recordId(),
                original.loanId(),
                original.eventSequence(),
                original.eventType(),
                original.idempotencyKey(),
                original.payloadFingerprint(),
                original.actorRole(),
                original.correlationId(),
                "TAMPERED_DETAIL",
                original.previousHash(),
                original.entryHash(),
                original.recordedAt()
        );
        idempotencyStore.replaceEventForTamperTest(TENANT_A, outcome.recordId(), 1, tampered);

        RepaymentIdempotencyVerificationReport tamperedReport =
                service.verifyIdempotencyAuditAndReconcile(TENANT_A, outcome.recordId());
        assertThat(tamperedReport.eventChainIntact()).isFalse();
        assertThat(tamperedReport.failureReason()).contains("Hash mismatch");

        // Verify V198 Flyway migration contract
        Path migrationPath = resolveMigrationPath();
        assertThat(migrationPath).exists();
        String sql = Files.readString(migrationPath);
        assertThat(sql).contains("loan_repayment_idempotency_records");
        assertThat(sql).contains("loan_repayment_idempotency_events");
        assertThat(sql).contains("loan_repayment_idempotency_outbox");
        assertThat(sql).contains("UNIQUE (tenant_id, idempotency_key)");
        assertThat(sql).contains("trg_repayment_idempotency_events_append_only");
        assertThat(sql).contains("FORCE ROW LEVEL SECURITY");
        assertThat(sql).contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid");
    }

    private static Path resolveMigrationPath() {
        String rel = "lending-runtime/src/main/resources/db/migration/"
                + "V198__lend_repayment_reconciliation_idempotency_rls.sql";
        for (Path root : List.of(Path.of("."), Path.of(".."), Path.of("../.."))) {
            Path candidate = root.resolve(rel).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        return Path.of(rel);
    }
}
