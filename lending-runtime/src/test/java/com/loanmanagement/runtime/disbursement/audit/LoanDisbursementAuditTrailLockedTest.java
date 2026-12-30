package com.loanmanagement.runtime.disbursement.audit;

import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Locked red-first acceptance & unit test suite for ELMS-182:
 * Loan disbursement idempotency guard and ledger reconciliation: audit trail (follow-up 3).
 */
class LoanDisbursementAuditTrailLockedTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T14:00:00Z"), ZoneOffset.UTC);

    @Test
    void recordsHashChainedAuditEntryAndOutboxEventAtomicallyOnApprovedDisbursement() {
        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new DisbursementAuditLedgerState(
                TENANT_A,
                loanId,
                new BigDecimal("30000.00"),
                "AED",
                false,
                0L,
                0L,
                DisbursementAuditEntry.GENESIS_HASH
        ));

        DisbursementAuditTrailService service = new DisbursementAuditTrailService(store, FIXED_CLOCK);

        DisbursementAuditReceipt receipt = service.recordAndExecuteDisbursement(new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-182-001",
                new BigDecimal("30000.00"),
                "AED",
                "owner",
                "corr-elms-182-001",
                0L
        ));

        assertThat(receipt.replayed()).isFalse();
        assertThat(receipt.tenantId()).isEqualTo(TENANT_A);
        assertThat(receipt.loanId()).isEqualTo(loanId);
        assertThat(receipt.principalAmount()).isEqualByComparingTo("30000.00");
        assertThat(receipt.currency()).isEqualTo("AED");
        assertThat(receipt.newVersion()).isEqualTo(1L);
        assertThat(receipt.outboxEvent().eventType()).isEqualTo(DisbursementAuditOutboxEvent.EVENT_TYPE);

        DisbursementAuditEntry entry = receipt.auditEntry();
        assertThat(entry.sequenceNumber()).isEqualTo(1L);
        assertThat(entry.transitionType()).isEqualTo(AuditTransitionType.DISBURSEMENT_EXECUTED);
        assertThat(entry.outcome()).isEqualTo(AuditOutcomeStatus.ACCEPTED);
        assertThat(entry.previousHash()).isEqualTo(DisbursementAuditEntry.GENESIS_HASH);
        assertThat(entry.entryHash()).hasSize(64);
        assertThat(entry.actorRole()).isEqualTo("owner");
        assertThat(entry.correlationId()).isEqualTo("corr-elms-182-001");

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);

        AuditChainVerificationReport report = service.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.totalEntries()).isEqualTo(1);
        assertThat(report.expectedPrincipal()).isEqualByComparingTo("30000.00");
        assertThat(report.auditedDisbursedPrincipal()).isEqualByComparingTo("30000.00");
        assertThat(report.variance()).isEqualByComparingTo("0.00");
        assertThat(report.brokenReason()).isEmpty();
    }

    @Test
    void duplicateIdempotencyKeyReturnsOriginalReceiptAndAppendsChainedReplayAuditEntryWithoutDoublePayout() {
        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new DisbursementAuditLedgerState(
                TENANT_A,
                loanId,
                new BigDecimal("17500.50"),
                "AED",
                false,
                0L,
                0L,
                DisbursementAuditEntry.GENESIS_HASH
        ));

        DisbursementAuditTrailService service = new DisbursementAuditTrailService(store, FIXED_CLOCK);
        DisbursementAuditRequest request = new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-182-replay",
                new BigDecimal("17500.50"),
                "AED",
                "disbursement-service",
                "corr-elms-182-replay",
                0L
        );

        DisbursementAuditReceipt first = service.recordAndExecuteDisbursement(request);
        DisbursementAuditReceipt replay = service.recordAndExecuteDisbursement(request);

        assertThat(first.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.disbursementId()).isEqualTo(first.disbursementId());
        assertThat(replay.principalAmount()).isEqualByComparingTo("17500.50");
        assertThat(replay.auditEntry().sequenceNumber()).isEqualTo(2L);
        assertThat(replay.auditEntry().transitionType()).isEqualTo(AuditTransitionType.DISBURSEMENT_REPLAYED);
        assertThat(replay.auditEntry().outcome()).isEqualTo(AuditOutcomeStatus.REPLAYED);
        assertThat(replay.auditEntry().previousHash()).isEqualTo(first.auditEntry().entryHash());

        List<DisbursementAuditEntry> trail = store.findAuditTrail(TENANT_A, loanId);
        assertThat(trail).hasSize(2);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(2);

        AuditChainVerificationReport report = service.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.totalEntries()).isEqualTo(2);
        assertThat(report.auditedDisbursedPrincipal()).isEqualByComparingTo("17500.50");
        assertThat(report.variance()).isEqualByComparingTo("0.00");
    }

    @Test
    void rejectsIdempotencyKeyConflictWithTamperedPayloadFailClosedAndZeroStateCorruption() {
        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new DisbursementAuditLedgerState(
                TENANT_A,
                loanId,
                new BigDecimal("12000.00"),
                "AED",
                false,
                0L,
                0L,
                DisbursementAuditEntry.GENESIS_HASH
        ));

        DisbursementAuditTrailService service = new DisbursementAuditTrailService(store, FIXED_CLOCK);
        service.recordAndExecuteDisbursement(new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-182-conflict",
                new BigDecimal("12000.00"),
                "AED",
                "owner",
                "corr-1",
                0L
        ));

        assertThatThrownBy(() -> service.recordAndExecuteDisbursement(new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-182-conflict",
                new BigDecimal("12500.00"),
                "AED",
                "owner",
                "corr-2",
                0L
        )))
                .isInstanceOf(DisbursementAuditConflictException.class)
                .hasMessageContaining("idem-elms-182-conflict");

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);
        AuditChainVerificationReport report = service.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
    }

    @Test
    void rejectsMalformedRequestsPolicyViolationsStaleVersionAndCrossTenantAccessFailClosed() {
        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new DisbursementAuditLedgerState(
                TENANT_A,
                loanId,
                new BigDecimal("8500.00"),
                "AED",
                false,
                0L,
                0L,
                DisbursementAuditEntry.GENESIS_HASH
        ));

        DisbursementAuditTrailService service = new DisbursementAuditTrailService(store, FIXED_CLOCK);

        // Malformed request fields
        assertThatThrownBy(() -> new DisbursementAuditRequest(
                TENANT_A, loanId, " ", new BigDecimal("8500.00"), "AED", "owner", "corr", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-0", BigDecimal.ZERO, "AED", "owner", "corr", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-ccy", new BigDecimal("8500.00"), "AE", "owner", "corr", 0L))
                .isInstanceOf(IllegalArgumentException.class);

        // Principal and currency mismatch
        assertThatThrownBy(() -> service.recordAndExecuteDisbursement(new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-amt", new BigDecimal("9000.00"), "AED", "owner", "corr", 0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("principal");
        assertThatThrownBy(() -> service.recordAndExecuteDisbursement(new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-usd", new BigDecimal("8500.00"), "USD", "owner", "corr", 0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("currency");

        // Stale optimistic lock version
        assertThatThrownBy(() -> service.recordAndExecuteDisbursement(new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-stale", new BigDecimal("8500.00"), "AED", "owner", "corr", 7L)))
                .isInstanceOf(OptimisticLockingFailureException.class);

        // Cross-tenant isolation
        assertThatThrownBy(() -> service.recordAndExecuteDisbursement(new DisbursementAuditRequest(
                TENANT_B, loanId, "idem-xtenant", new BigDecimal("8500.00"), "AED", "owner", "corr", 0L)))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("tenant");
        assertThatThrownBy(() -> service.verifyAuditTrailAndReconcile(TENANT_B, loanId))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("tenant");

        assertThat(store.findAuditTrail(TENANT_A, loanId)).isEmpty();
        assertThat(store.findOutboxEvents(TENANT_A)).isEmpty();
        assertThat(store.findOutboxEvents(TENANT_B)).isEmpty();
    }

    @Test
    void detectsTamperedAuditEntryHashInChainVerification() {
        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new DisbursementAuditLedgerState(
                TENANT_A,
                loanId,
                new BigDecimal("5000.00"),
                "AED",
                true,
                1L,
                1L,
                "0".repeat(64)
        ));
        store.seedAuditEntry(new DisbursementAuditEntry(
                UUID.randomUUID(),
                TENANT_A,
                loanId,
                1L,
                AuditTransitionType.DISBURSEMENT_EXECUTED,
                AuditOutcomeStatus.ACCEPTED,
                "idem-tampered",
                "a".repeat(64),
                new BigDecimal("5000.00"),
                "AED",
                "owner",
                "corr-tampered",
                DisbursementAuditEntry.GENESIS_HASH,
                "0".repeat(64),
                Instant.now(FIXED_CLOCK)
        ));

        DisbursementAuditTrailService service = new DisbursementAuditTrailService(store, FIXED_CLOCK);
        AuditChainVerificationReport report = service.verifyAuditTrailAndReconcile(TENANT_A, loanId);

        assertThat(report.chainIntact()).isFalse();
        assertThat(report.reconciled()).isFalse();
        assertThat(report.brokenReason()).contains("hash mismatch");
    }

    @Test
    void flywayAuditMigrationGherkinAndChoreographyRefAreCompliant() throws IOException {
        Path migration = Path.of("lending-runtime/src/main/resources/db/migration/V182__lend_disbursement_audit_trail_rls.sql");
        if (!Files.exists(migration)) {
            migration = Path.of("src/main/resources/db/migration/V182__lend_disbursement_audit_trail_rls.sql");
        }
        assertThat(migration).exists();
        String sql = Files.readString(migration);
        assertThat(sql).contains("PRIMARY KEY (tenant_id, id)");
        assertThat(sql).contains("UNIQUE (tenant_id, idempotency_key)");
        assertThat(sql).contains("UNIQUE (tenant_id, loan_id, sequence_number)");
        assertThat(sql).contains("ENABLE ROW LEVEL SECURITY");
        assertThat(sql).contains("FORCE ROW LEVEL SECURITY");
        assertThat(sql).contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid");
        assertThat(sql).contains("evt.ln.loan.disbursement-audit-recorded.v1");

        Path feature = Path.of("src/test/resources/features/lend/loan_disbursement_idempotency_guard_followup_3.feature");
        if (!Files.exists(feature)) {
            feature = Path.of("../src/test/resources/features/lend/loan_disbursement_idempotency_guard_followup_3.feature");
        }
        assertThat(feature).exists();
        assertThat(Files.readString(feature)).contains("@ELMS-182");

        Path choreography = Path.of("docs/architecture/README.md");
        if (!Files.exists(choreography)) {
            choreography = Path.of("../docs/architecture/README.md");
        }
        assertThat(choreography).exists();
    }
}
