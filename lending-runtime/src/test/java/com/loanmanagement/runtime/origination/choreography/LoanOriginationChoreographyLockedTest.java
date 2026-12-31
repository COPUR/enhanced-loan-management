package com.loanmanagement.runtime.origination.choreography;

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
 * Locked red-first acceptance and unit test suite for ELMS-142:
 * LEND BA MVP Iteration - Enhanced loan management MVP domain increments
 * (origination, underwriting, disbursement, and servicing choreography).
 */
class LoanOriginationChoreographyLockedTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-31T05:00:00Z"), ZoneOffset.UTC);

    @Test
    void executesFullOriginationUnderwritingDisbursementAndServicingChoreographyAtomicallyWithAuditTrail() {
        InMemoryLoanChoreographyStore store = new InMemoryLoanChoreographyStore();
        LoanOriginationChoreographyService service = new LoanOriginationChoreographyService(
                store, OriginationChoreographyPolicy.defaults(), FIXED_CLOCK
        );
        UUID customerId = UUID.randomUUID();

        LoanChoreographyReceipt initiated = service.initiateOrigination(new LoanOriginationCommand(
                TENANT_A,
                customerId,
                "idem-elms-142-init-001",
                new BigDecimal("50000.00"),
                "AED",
                24,
                740,
                new BigDecimal("20000.00"),
                new BigDecimal("4000.00"),
                "owner",
                "corr-elms-142-001"
        ));
        assertThat(initiated.replayed()).isFalse();
        assertThat(initiated.record().status()).isEqualTo(LoanChoreographyStatus.INITIATED);
        assertThat(initiated.record().version()).isEqualTo(0L);
        assertThat(initiated.record().debtToIncomeRatio()).isEqualByComparingTo("0.2000");
        assertThat(initiated.transitionEntry().sequenceNumber()).isEqualTo(1L);
        assertThat(initiated.transitionEntry().previousHash()).isEqualTo(LoanChoreographyTransitionEntry.GENESIS_HASH);
        assertThat(initiated.outboxEvent().eventType()).isEqualTo(LoanChoreographyOutboxEvent.EVENT_TYPE);

        UUID choreographyId = initiated.record().choreographyId();

        LoanChoreographyReceipt approved = service.evaluateUnderwriting(new ChoreographyTransitionCommand(
                TENANT_A,
                choreographyId,
                "idem-elms-142-uw-001",
                0L,
                "uw-decision-auto-approve",
                "underwriter",
                "corr-elms-142-002"
        ));
        assertThat(approved.replayed()).isFalse();
        assertThat(approved.record().status()).isEqualTo(LoanChoreographyStatus.UNDERWRITING_APPROVED);
        assertThat(approved.record().version()).isEqualTo(1L);
        assertThat(approved.transitionEntry().sequenceNumber()).isEqualTo(2L);
        assertThat(approved.transitionEntry().previousHash()).isEqualTo(initiated.transitionEntry().entryHash());

        LoanChoreographyReceipt disbursed = service.executeDisbursement(new ChoreographyTransitionCommand(
                TENANT_A,
                choreographyId,
                "idem-elms-142-disb-001",
                1L,
                "disb-rail-ref-142-001",
                "treasury-operator",
                "corr-elms-142-003"
        ));
        assertThat(disbursed.replayed()).isFalse();
        assertThat(disbursed.record().status()).isEqualTo(LoanChoreographyStatus.DISBURSED);
        assertThat(disbursed.record().version()).isEqualTo(2L);
        assertThat(disbursed.record().disbursementReference()).isEqualTo("disb-rail-ref-142-001");
        assertThat(disbursed.transitionEntry().sequenceNumber()).isEqualTo(3L);
        assertThat(disbursed.transitionEntry().previousHash()).isEqualTo(approved.transitionEntry().entryHash());

        LoanChoreographyReceipt servicing = service.activateServicing(new ChoreographyTransitionCommand(
                TENANT_A,
                choreographyId,
                "idem-elms-142-serv-001",
                2L,
                "sched-ref-142-001",
                "servicing-operator",
                "corr-elms-142-004"
        ));
        assertThat(servicing.replayed()).isFalse();
        assertThat(servicing.record().status()).isEqualTo(LoanChoreographyStatus.SERVICING_ACTIVE);
        assertThat(servicing.record().version()).isEqualTo(3L);
        assertThat(servicing.record().totalScheduledRepayment()).isGreaterThan(new BigDecimal("50000.00"));
        assertThat(servicing.transitionEntry().sequenceNumber()).isEqualTo(4L);
        assertThat(servicing.transitionEntry().previousHash()).isEqualTo(disbursed.transitionEntry().entryHash());

        assertThat(store.findTransitions(TENANT_A, choreographyId)).hasSize(4);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(4);

        LoanChoreographyVerificationReport report = service.verifyChoreographyAuditTrail(TENANT_A, choreographyId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.principalConserved()).isTrue();
        assertThat(report.transitionCount()).isEqualTo(4);
        assertThat(report.currentStatus()).isEqualTo(LoanChoreographyStatus.SERVICING_ACTIVE);
        assertThat(report.variance()).isEqualByComparingTo("0.00");
    }

    @Test
    void rejectsInvalidOrIncompleteInputsFailClosedWithZeroStateMutation() {
        InMemoryLoanChoreographyStore store = new InMemoryLoanChoreographyStore();
        LoanOriginationChoreographyService service = new LoanOriginationChoreographyService(
                store, OriginationChoreographyPolicy.defaults(), FIXED_CLOCK
        );
        UUID customerId = UUID.randomUUID();

        // Principal below minimum policy bound ($1,000)
        assertThatThrownBy(() -> service.initiateOrigination(new LoanOriginationCommand(
                TENANT_A, customerId, "idem-bad-principal", new BigDecimal("500.00"), "AED",
                12, 720, new BigDecimal("15000.00"), new BigDecimal("2000.00"), "owner", "corr-bad-1"
        )))
                .isInstanceOf(OriginationValidationException.class)
                .hasMessageContaining("principal");

        // Unsupported term (18 months not in allowed schedule)
        assertThatThrownBy(() -> service.initiateOrigination(new LoanOriginationCommand(
                TENANT_A, customerId, "idem-bad-term", new BigDecimal("10000.00"), "AED",
                18, 720, new BigDecimal("15000.00"), new BigDecimal("2000.00"), "owner", "corr-bad-2"
        )))
                .isInstanceOf(OriginationValidationException.class)
                .hasMessageContaining("term");

        // Unsupported currency
        assertThatThrownBy(() -> service.initiateOrigination(new LoanOriginationCommand(
                TENANT_A, customerId, "idem-bad-ccy", new BigDecimal("10000.00"), "XYZ",
                12, 720, new BigDecimal("15000.00"), new BigDecimal("2000.00"), "owner", "corr-bad-3"
        )))
                .isInstanceOf(OriginationValidationException.class)
                .hasMessageContaining("currency");

        // Non-positive monthly income
        assertThatThrownBy(() -> service.initiateOrigination(new LoanOriginationCommand(
                TENANT_A, customerId, "idem-bad-income", new BigDecimal("10000.00"), "AED",
                12, 720, BigDecimal.ZERO, new BigDecimal("1000.00"), "owner", "corr-bad-4"
        )))
                .isInstanceOf(OriginationValidationException.class)
                .hasMessageContaining("income");

        assertThat(store.findOutboxEvents(TENANT_A)).isEmpty();
    }

    @Test
    void declinesOutOfPolicyUnderwritingAndBlocksIllegalStateTransitions() {
        InMemoryLoanChoreographyStore store = new InMemoryLoanChoreographyStore();
        LoanOriginationChoreographyService service = new LoanOriginationChoreographyService(
                store, OriginationChoreographyPolicy.defaults(), FIXED_CLOCK
        );

        // Credit score below 640 and DTI above 0.45 -> underwriting must decline fail-closed
        LoanChoreographyReceipt initiated = service.initiateOrigination(new LoanOriginationCommand(
                TENANT_A,
                UUID.randomUUID(),
                "idem-elms-142-decline-init",
                new BigDecimal("25000.00"),
                "AED",
                12,
                580,
                new BigDecimal("10000.00"),
                new BigDecimal("6000.00"),
                "owner",
                "corr-decline-1"
        ));
        UUID choreographyId = initiated.record().choreographyId();

        // Illegal jump: attempting to disburse before underwriting approval must fail closed
        assertThatThrownBy(() -> service.executeDisbursement(new ChoreographyTransitionCommand(
                TENANT_A, choreographyId, "idem-elms-142-illegal-jump", 0L,
                "disb-illegal", "treasury-operator", "corr-illegal-jump"
        )))
                .isInstanceOf(IllegalChoreographyTransitionException.class)
                .hasMessageContaining("INITIATED");

        LoanChoreographyReceipt declined = service.evaluateUnderwriting(new ChoreographyTransitionCommand(
                TENANT_A, choreographyId, "idem-elms-142-decline-uw", 0L,
                "uw-auto-check", "underwriter", "corr-decline-2"
        ));
        assertThat(declined.record().status()).isEqualTo(LoanChoreographyStatus.UNDERWRITING_DECLINED);
        assertThat(declined.record().declineOrCompensationReason()).contains("CREDIT_SCORE_BELOW_THRESHOLD");
        assertThat(declined.record().declineOrCompensationReason()).contains("DTI_EXCEEDS_POLICY_LIMIT");

        // Terminal declined record cannot be disbursed or activated for servicing
        assertThatThrownBy(() -> service.executeDisbursement(new ChoreographyTransitionCommand(
                TENANT_A, choreographyId, "idem-elms-142-after-decline", 1L,
                "disb-ref-blocked", "treasury-operator", "corr-decline-3"
        )))
                .isInstanceOf(IllegalChoreographyTransitionException.class)
                .hasMessageContaining("UNDERWRITING_DECLINED");

        assertThat(store.findTransitions(TENANT_A, choreographyId)).hasSize(2);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(2);
    }

    @Test
    void replaysIdempotentCommandsWithoutDuplicatesAndRejectsTamperedPayloadUnderReusedKey() {
        InMemoryLoanChoreographyStore store = new InMemoryLoanChoreographyStore();
        LoanOriginationChoreographyService service = new LoanOriginationChoreographyService(
                store, OriginationChoreographyPolicy.defaults(), FIXED_CLOCK
        );
        UUID customerId = UUID.randomUUID();

        LoanOriginationCommand initCmd = new LoanOriginationCommand(
                TENANT_A, customerId, "idem-elms-142-replay-init", new BigDecimal("20000.00"),
                "AED", 12, 710, new BigDecimal("18000.00"), new BigDecimal("3000.00"),
                "owner", "corr-replay-1"
        );
        LoanChoreographyReceipt first = service.initiateOrigination(initCmd);
        LoanChoreographyReceipt replay = service.initiateOrigination(initCmd);

        assertThat(first.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.record().choreographyId()).isEqualTo(first.record().choreographyId());
        assertThat(store.findTransitions(TENANT_A, first.record().choreographyId())).hasSize(1);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);

        // Tampered principal under the same idempotency key must fail closed
        LoanOriginationCommand tamperedCmd = new LoanOriginationCommand(
                TENANT_A, customerId, "idem-elms-142-replay-init", new BigDecimal("25000.00"),
                "AED", 12, 710, new BigDecimal("18000.00"), new BigDecimal("3000.00"),
                "owner", "corr-replay-tampered"
        );
        assertThatThrownBy(() -> service.initiateOrigination(tamperedCmd))
                .isInstanceOf(OriginationChoreographyConflictException.class)
                .hasMessageContaining("idem-elms-142-replay-init");

        // Idempotent transition replay
        ChoreographyTransitionCommand uwCmd = new ChoreographyTransitionCommand(
                TENANT_A, first.record().choreographyId(), "idem-elms-142-replay-uw", 0L,
                "uw-ref-1", "underwriter", "corr-replay-2"
        );
        LoanChoreographyReceipt uwFirst = service.evaluateUnderwriting(uwCmd);
        LoanChoreographyReceipt uwReplay = service.evaluateUnderwriting(uwCmd);
        assertThat(uwFirst.replayed()).isFalse();
        assertThat(uwReplay.replayed()).isTrue();
        assertThat(store.findTransitions(TENANT_A, first.record().choreographyId())).hasSize(2);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(2);
    }

    @Test
    void enforcesOptimisticLockingTenantIsolationAndIdempotentCompensation() {
        InMemoryLoanChoreographyStore store = new InMemoryLoanChoreographyStore();
        LoanOriginationChoreographyService service = new LoanOriginationChoreographyService(
                store, OriginationChoreographyPolicy.defaults(), FIXED_CLOCK
        );

        LoanChoreographyReceipt initiated = service.initiateOrigination(new LoanOriginationCommand(
                TENANT_A, UUID.randomUUID(), "idem-elms-142-comp-init", new BigDecimal("35000.00"),
                "AED", 24, 730, new BigDecimal("22000.00"), new BigDecimal("3000.00"),
                "owner", "corr-comp-1"
        ));
        UUID choreographyId = initiated.record().choreographyId();

        // Cross-tenant access must fail closed
        assertThatThrownBy(() -> service.evaluateUnderwriting(new ChoreographyTransitionCommand(
                TENANT_B, choreographyId, "idem-elms-142-xtenant", 0L,
                "uw-xtenant", "underwriter", "corr-xtenant"
        )))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not found");

        // Stale expectedVersion must fail closed with OptimisticLockingFailureException
        assertThatThrownBy(() -> service.evaluateUnderwriting(new ChoreographyTransitionCommand(
                TENANT_A, choreographyId, "idem-elms-142-stale", 99L,
                "uw-stale", "underwriter", "corr-stale"
        )))
                .isInstanceOf(OptimisticLockingFailureException.class);

        service.evaluateUnderwriting(new ChoreographyTransitionCommand(
                TENANT_A, choreographyId, "idem-elms-142-comp-uw", 0L,
                "uw-ok", "underwriter", "corr-comp-2"
        ));
        service.executeDisbursement(new ChoreographyTransitionCommand(
                TENANT_A, choreographyId, "idem-elms-142-comp-disb", 1L,
                "disb-ref-comp", "treasury-operator", "corr-comp-3"
        ));

        // Compensate from DISBURSED and verify idempotent replay
        ChoreographyTransitionCommand compCmd = new ChoreographyTransitionCommand(
                TENANT_A, choreographyId, "idem-elms-142-comp-exec", 2L,
                "wallet-credit-failed-compensation", "saga-coordinator", "corr-comp-4"
        );
        LoanChoreographyReceipt compFirst = service.compensateChoreography(compCmd);
        LoanChoreographyReceipt compReplay = service.compensateChoreography(compCmd);

        assertThat(compFirst.replayed()).isFalse();
        assertThat(compFirst.record().status()).isEqualTo(LoanChoreographyStatus.COMPENSATED);
        assertThat(compReplay.replayed()).isTrue();
        assertThat(compReplay.record().status()).isEqualTo(LoanChoreographyStatus.COMPENSATED);
        assertThat(store.findTransitions(TENANT_A, choreographyId)).hasSize(4);

        LoanChoreographyVerificationReport report = service.verifyChoreographyAuditTrail(TENANT_A, choreographyId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.currentStatus()).isEqualTo(LoanChoreographyStatus.COMPENSATED);
    }

    @Test
    void migrationV142EnforcesCompositeTenantKeysForceRlsAndAppendOnlyTransitionTrigger() throws IOException {
        Path migrationPath = resolveMigrationPath();
        assertThat(migrationPath).exists();
        String sql = Files.readString(migrationPath);

        assertThat(sql).contains("loan_choreography_records");
        assertThat(sql).contains("loan_choreography_transitions");
        assertThat(sql).contains("loan_choreography_outbox");
        assertThat(sql).contains("PRIMARY KEY (tenant_id, id)");
        assertThat(sql).contains("UNIQUE (tenant_id, origination_idempotency_key)");
        assertThat(sql).contains("UNIQUE (tenant_id, choreography_id, sequence_number)");
        assertThat(sql).contains("ENABLE ROW LEVEL SECURITY");
        assertThat(sql).contains("FORCE ROW LEVEL SECURITY");
        assertThat(sql).contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid");
        assertThat(sql).contains("trg_loan_choreography_transitions_append_only");
    }

    private static Path resolveMigrationPath() {
        for (Path root : List.of(Path.of("."), Path.of(".."))) {
            Path candidate = root.resolve(
                    "lending-runtime/src/main/resources/db/migration/V142__lend_origination_choreography_rls.sql"
            ).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
            Path moduleLocal = root.resolve(
                    "src/main/resources/db/migration/V142__lend_origination_choreography_rls.sql"
            ).normalize();
            if (Files.exists(moduleLocal)) {
                return moduleLocal;
            }
        }
        return Path.of("src/main/resources/db/migration/V142__lend_origination_choreography_rls.sql");
    }
}
