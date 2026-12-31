package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.origination.choreography.ChoreographyTransitionCommand;
import com.loanmanagement.runtime.origination.choreography.IllegalChoreographyTransitionException;
import com.loanmanagement.runtime.origination.choreography.InMemoryLoanChoreographyStore;
import com.loanmanagement.runtime.origination.choreography.LoanChoreographyOutboxEvent;
import com.loanmanagement.runtime.origination.choreography.LoanChoreographyReceipt;
import com.loanmanagement.runtime.origination.choreography.LoanChoreographyStatus;
import com.loanmanagement.runtime.origination.choreography.LoanChoreographyVerificationReport;
import com.loanmanagement.runtime.origination.choreography.LoanOriginationChoreographyService;
import com.loanmanagement.runtime.origination.choreography.LoanOriginationCommand;
import com.loanmanagement.runtime.origination.choreography.OriginationChoreographyConflictException;
import com.loanmanagement.runtime.origination.choreography.OriginationChoreographyPolicy;
import com.loanmanagement.runtime.origination.choreography.OriginationValidationException;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Executable Cucumber scenario handler for ELMS-142:
 * LEND BA MVP Iteration - Loan origination, underwriting, disbursement, and servicing choreography.
 */
final class Elms142OriginationChoreographyScenarioHandler {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-31T05:00:00Z"), ZoneOffset.UTC);

    private InMemoryLoanChoreographyStore store;
    private LoanOriginationChoreographyService service;
    private UUID choreographyId;
    private LoanOriginationCommand replayableCommand;
    private LoanChoreographyReceipt firstReceipt;
    private LoanChoreographyReceipt replayReceipt;
    private LoanChoreographyReceipt finalServicingReceipt;
    private Exception capturedValidationException;
    private Exception capturedIllegalJumpException;
    private Exception capturedConflictException;

    void initValidScenario() {
        store = new InMemoryLoanChoreographyStore();
        service = new LoanOriginationChoreographyService(
                store, OriginationChoreographyPolicy.defaults(), FIXED_CLOCK
        );
        choreographyId = null;
        firstReceipt = null;
        replayReceipt = null;
        finalServicingReceipt = null;
        capturedValidationException = null;
        capturedIllegalJumpException = null;
        capturedConflictException = null;
    }

    void processValidRequest() {
        LoanChoreographyReceipt initiated = service.initiateOrigination(new LoanOriginationCommand(
                TENANT_A,
                UUID.randomUUID(),
                "idem-cucumber-elms-142-init",
                new BigDecimal("45000.00"),
                "AED",
                24,
                745,
                new BigDecimal("21000.00"),
                new BigDecimal("3500.00"),
                "owner",
                "corr-cucumber-elms-142-1"
        ));
        choreographyId = initiated.record().choreographyId();

        service.evaluateUnderwriting(new ChoreographyTransitionCommand(
                TENANT_A, choreographyId, "idem-cucumber-elms-142-uw", 0L,
                "uw-approved-cucumber", "underwriter", "corr-cucumber-elms-142-2"
        ));
        service.executeDisbursement(new ChoreographyTransitionCommand(
                TENANT_A, choreographyId, "idem-cucumber-elms-142-disb", 1L,
                "disb-ref-cucumber-142", "treasury-operator", "corr-cucumber-elms-142-3"
        ));
        finalServicingReceipt = service.activateServicing(new ChoreographyTransitionCommand(
                TENANT_A, choreographyId, "idem-cucumber-elms-142-serv", 2L,
                "serv-ref-cucumber-142", "servicing-operator", "corr-cucumber-elms-142-4"
        ));
    }

    void assertAtomicAuditableOutcome() {
        assertThat(finalServicingReceipt).isNotNull();
        assertThat(finalServicingReceipt.replayed()).isFalse();
        assertThat(finalServicingReceipt.record().status()).isEqualTo(LoanChoreographyStatus.SERVICING_ACTIVE);
        assertThat(finalServicingReceipt.record().version()).isEqualTo(3L);
        assertThat(finalServicingReceipt.outboxEvent().eventType()).isEqualTo(LoanChoreographyOutboxEvent.EVENT_TYPE);
        assertThat(store.findTransitions(TENANT_A, choreographyId)).hasSize(4);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(4);

        LoanChoreographyVerificationReport report = service.verifyChoreographyAuditTrail(TENANT_A, choreographyId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.principalConserved()).isTrue();
        assertThat(report.variance()).isEqualByComparingTo("0.00");
        assertThat(report.transitionCount()).isEqualTo(4);
    }

    void initMalformedScenario() {
        initValidScenario();
        LoanChoreographyReceipt initiated = service.initiateOrigination(new LoanOriginationCommand(
                TENANT_A,
                UUID.randomUUID(),
                "idem-cucumber-elms-142-guard",
                new BigDecimal("20000.00"),
                "AED",
                12,
                720,
                new BigDecimal("18000.00"),
                new BigDecimal("2000.00"),
                "owner",
                "corr-cucumber-elms-142-guard"
        ));
        choreographyId = initiated.record().choreographyId();
    }

    void validateMalformedRequest() {
        try {
            service.initiateOrigination(new LoanOriginationCommand(
                    TENANT_A,
                    UUID.randomUUID(),
                    "idem-cucumber-elms-142-bad-principal",
                    new BigDecimal("250.00"),
                    "AED",
                    12,
                    720,
                    new BigDecimal("18000.00"),
                    new BigDecimal("2000.00"),
                    "owner",
                    "corr-cucumber-elms-142-bad"
            ));
        } catch (Exception ex) {
            capturedValidationException = ex;
        }

        try {
            service.executeDisbursement(new ChoreographyTransitionCommand(
                    TENANT_A, choreographyId, "idem-cucumber-elms-142-jump", 0L,
                    "disb-jump", "treasury-operator", "corr-cucumber-elms-142-jump"
            ));
        } catch (Exception ex) {
            capturedIllegalJumpException = ex;
        }

        try {
            service.initiateOrigination(new LoanOriginationCommand(
                    TENANT_A,
                    UUID.randomUUID(),
                    "idem-cucumber-elms-142-guard",
                    new BigDecimal("22000.00"),
                    "AED",
                    12,
                    720,
                    new BigDecimal("18000.00"),
                    new BigDecimal("2000.00"),
                    "owner",
                    "corr-cucumber-elms-142-conflict"
            ));
        } catch (Exception ex) {
            capturedConflictException = ex;
        }
    }

    void assertFailClosedZeroStateCorruption() {
        assertThat(capturedValidationException)
                .isInstanceOf(OriginationValidationException.class)
                .hasMessageContaining("principal");
        assertThat(capturedIllegalJumpException)
                .isInstanceOf(IllegalChoreographyTransitionException.class)
                .hasMessageContaining("INITIATED");
        assertThat(capturedConflictException)
                .isInstanceOf(OriginationChoreographyConflictException.class)
                .hasMessageContaining("idem-cucumber-elms-142-guard");

        assertThat(store.findTransitions(TENANT_A, choreographyId)).hasSize(1);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);

        LoanChoreographyVerificationReport report = service.verifyChoreographyAuditTrail(TENANT_A, choreographyId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.principalConserved()).isTrue();
        assertThat(report.currentStatus()).isEqualTo(LoanChoreographyStatus.INITIATED);
    }

    void initIdempotencyScenario() {
        initValidScenario();
        replayableCommand = new LoanOriginationCommand(
                TENANT_A,
                UUID.randomUUID(),
                "idem-cucumber-elms-142-replay",
                new BigDecimal("30000.00"),
                "AED",
                12,
                730,
                new BigDecimal("19000.00"),
                new BigDecimal("2500.00"),
                "owner",
                "corr-cucumber-elms-142-replay"
        );
        firstReceipt = service.initiateOrigination(replayableCommand);
        choreographyId = firstReceipt.record().choreographyId();
    }

    void replayOperation() {
        replayReceipt = service.initiateOrigination(replayableCommand);
    }

    void assertIdempotentNoDuplicates() {
        assertThat(firstReceipt).isNotNull();
        assertThat(firstReceipt.replayed()).isFalse();
        assertThat(replayReceipt).isNotNull();
        assertThat(replayReceipt.replayed()).isTrue();
        assertThat(replayReceipt.record().choreographyId()).isEqualTo(firstReceipt.record().choreographyId());
        assertThat(store.findTransitions(TENANT_A, choreographyId)).hasSize(1);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);
    }
}
