package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.disbursement.audit.AuditChainVerificationReport;
import com.loanmanagement.runtime.disbursement.audit.AuditOutcomeStatus;
import com.loanmanagement.runtime.disbursement.audit.AuditTransitionType;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditConflictException;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditEntry;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditLedgerState;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditOutboxEvent;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditReceipt;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditRequest;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditTrailService;
import com.loanmanagement.runtime.disbursement.audit.InMemoryDisbursementAuditStore;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Executable Cucumber step definitions for ELMS-182:
 * Loan disbursement idempotency guard and ledger reconciliation: audit trail (follow-up 3).
 */
public class Elms182DisbursementAuditTrailSteps {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T14:00:00Z"), ZoneOffset.UTC);

    private final Elms70DdhMultiWalletScenarioHandler elms70Handler =
            new Elms70DdhMultiWalletScenarioHandler();
    private final Elms71DdhDirhamSymbolScenarioHandler elms71Handler =
            new Elms71DdhDirhamSymbolScenarioHandler();
    private final Elms185RepaymentAuditScenarioHandler elms185Handler = new Elms185RepaymentAuditScenarioHandler();
    private final Elms186DisbursementValidationScenarioHandler elms186Handler =
            new Elms186DisbursementValidationScenarioHandler();
    private final Elms188DisbursementConcurrencyScenarioHandler elms188Handler =
            new Elms188DisbursementConcurrencyScenarioHandler();
    private final Elms190DisbursementRecoveryScenarioHandler elms190Handler =
            new Elms190DisbursementRecoveryScenarioHandler();
    private final Elms191RepaymentRecoveryScenarioHandler elms191Handler =
            new Elms191RepaymentRecoveryScenarioHandler();
    private final Elms198RepaymentIdempotencyScenarioHandler elms198Handler =
            new Elms198RepaymentIdempotencyScenarioHandler();
    private final Elms200RepaymentAuditTrailScenarioHandler elms200Handler =
            new Elms200RepaymentAuditTrailScenarioHandler();
    private final Elms203DisbursementConcurrencyControlScenarioHandler elms203Handler =
            new Elms203DisbursementConcurrencyControlScenarioHandler();
    private final Elms204RepaymentConcurrencyScenarioHandler elms204Handler =
            new Elms204RepaymentConcurrencyScenarioHandler();
    private String activeCardId;
    private InMemoryDisbursementAuditStore store;
    private DisbursementAuditTrailService service;
    private UUID loanId;
    private DisbursementAuditReceipt firstReceipt;
    private DisbursementAuditReceipt replayReceipt;
    private DisbursementAuditRequest conflictingRequest;
    private Exception capturedException;

    @Given("the LEND service domain follows choreography reference {string}")
    public void theLendServiceDomainFollowsChoreographyReference(String choreographyPath) {
        Path resolved = resolveRepoPath(choreographyPath);
        assertThat(resolved).exists();

        activeCardId = null;
        store = new InMemoryDisbursementAuditStore();
        service = new DisbursementAuditTrailService(store, FIXED_CLOCK);
        loanId = UUID.randomUUID();
        firstReceipt = null;
        replayReceipt = null;
        capturedException = null;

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
        elms70Handler.initValidScenario();
        elms71Handler.initValidScenario();
        elms185Handler.initValidScenario();
        elms186Handler.initValidScenario();
        elms188Handler.initValidScenario();
        elms190Handler.initValidScenario();
        elms191Handler.initValidScenario();
        elms198Handler.initValidScenario();
        elms200Handler.initValidScenario();
        elms203Handler.initValidScenario();
        elms204Handler.initValidScenario();
    }

    @When("a valid domain request for {string} is processed")
    public void aValidDomainRequestForIsProcessed(String cardId) {
        activeCardId = cardId;
        if ("ELMS-70".equals(cardId)) {
            elms70Handler.processValidRequest();
            return;
        }
        if ("ELMS-71".equals(cardId)) {
            elms71Handler.processValidRequest();
            return;
        }
        if ("ELMS-185".equals(cardId)) {
            elms185Handler.processValidRequest();
            return;
        }
        if ("ELMS-186".equals(cardId)) {
            elms186Handler.processValidRequest();
            return;
        }
        if ("ELMS-188".equals(cardId)) {
            elms188Handler.processValidRequest();
            return;
        }
        if ("ELMS-190".equals(cardId)) {
            elms190Handler.processValidRequest();
            return;
        }
        if ("ELMS-191".equals(cardId)) {
            elms191Handler.processValidRequest();
            return;
        }
        if ("ELMS-198".equals(cardId)) {
            elms198Handler.processValidRequest();
            return;
        }
        if ("ELMS-200".equals(cardId)) {
            elms200Handler.processValidRequest();
            return;
        }
        if ("ELMS-203".equals(cardId)) {
            elms203Handler.processValidRequest();
            return;
        }
        if ("ELMS-204".equals(cardId)) {
            elms204Handler.processValidRequest();
            return;
        }
        assertThat(cardId).isEqualTo("ELMS-182");
        DisbursementAuditRequest request = new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-182-001",
                new BigDecimal("30000.00"),
                "AED",
                "owner",
                "corr-cucumber-elms-182-001",
                0L
        );
        firstReceipt = service.recordAndExecuteDisbursement(request);
        replayReceipt = service.recordAndExecuteDisbursement(request);
    }

    @Then("the operation completes atomically and records an auditable outcome")
    public void theOperationCompletesAtomicallyAndRecordsAnAuditableOutcome() {
        if ("ELMS-70".equals(activeCardId)) {
            elms70Handler.assertAtomicAuditableOutcome();
            return;
        }
        if ("ELMS-71".equals(activeCardId)) {
            elms71Handler.assertAtomicAuditableOutcome();
            return;
        }
        if ("ELMS-185".equals(activeCardId)) {
            elms185Handler.assertAtomicAuditableOutcome();
            return;
        }
        if ("ELMS-186".equals(activeCardId)) {
            elms186Handler.assertAtomicAuditableOutcome();
            return;
        }
        if ("ELMS-188".equals(activeCardId)) {
            elms188Handler.assertAtomicAuditableOutcome();
            return;
        }
        if ("ELMS-190".equals(activeCardId)) {
            elms190Handler.assertAtomicAuditableOutcome();
            return;
        }
        if ("ELMS-191".equals(activeCardId)) {
            elms191Handler.assertAtomicAuditableOutcome();
            return;
        }
        if ("ELMS-198".equals(activeCardId)) {
            elms198Handler.assertAtomicAuditableOutcome();
            return;
        }
        if ("ELMS-200".equals(activeCardId)) {
            elms200Handler.assertAtomicAuditableOutcome();
            return;
        }
        if ("ELMS-203".equals(activeCardId)) {
            elms203Handler.assertAtomicAuditableOutcome();
            return;
        }
        if ("ELMS-204".equals(activeCardId)) {
            elms204Handler.assertAtomicAuditableOutcome();
            return;
        }
        assertThat(firstReceipt).isNotNull();
        assertThat(firstReceipt.replayed()).isFalse();
        assertThat(firstReceipt.auditEntry().sequenceNumber()).isEqualTo(1L);
        assertThat(firstReceipt.auditEntry().transitionType()).isEqualTo(AuditTransitionType.DISBURSEMENT_EXECUTED);
        assertThat(firstReceipt.auditEntry().outcome()).isEqualTo(AuditOutcomeStatus.ACCEPTED);
        assertThat(firstReceipt.outboxEvent().eventType()).isEqualTo(DisbursementAuditOutboxEvent.EVENT_TYPE);

        assertThat(replayReceipt).isNotNull();
        assertThat(replayReceipt.replayed()).isTrue();
        assertThat(replayReceipt.disbursementId()).isEqualTo(firstReceipt.disbursementId());
        assertThat(replayReceipt.auditEntry().sequenceNumber()).isEqualTo(2L);
        assertThat(replayReceipt.auditEntry().transitionType()).isEqualTo(AuditTransitionType.DISBURSEMENT_REPLAYED);
        assertThat(replayReceipt.auditEntry().previousHash()).isEqualTo(firstReceipt.auditEntry().entryHash());

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(2);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(2);

        AuditChainVerificationReport report = service.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.variance()).isEqualByComparingTo("0.00");
    }

    @Given("a malformed or out-of-policy request for {string}")
    public void aMalformedOrOutOfPolicyRequestFor(String cardId) {
        activeCardId = cardId;
        if ("ELMS-70".equals(cardId)) {
            elms70Handler.initMalformedScenario();
            return;
        }
        if ("ELMS-71".equals(cardId)) {
            elms71Handler.initMalformedScenario();
            return;
        }
        if ("ELMS-185".equals(cardId)) {
            elms185Handler.initMalformedOverpaymentScenario();
            return;
        }
        if ("ELMS-186".equals(cardId)) {
            elms186Handler.initMalformedScenario();
            return;
        }
        if ("ELMS-188".equals(cardId)) {
            elms188Handler.initMalformedScenario();
            return;
        }
        if ("ELMS-190".equals(cardId)) {
            elms190Handler.initMalformedScenario();
            return;
        }
        if ("ELMS-191".equals(cardId)) {
            elms191Handler.initMalformedOverpaymentScenario();
            return;
        }
        if ("ELMS-198".equals(cardId)) {
            elms198Handler.initMalformedOverpaymentScenario();
            return;
        }
        if ("ELMS-200".equals(cardId)) {
            elms200Handler.initMalformedOverpaymentScenario();
            return;
        }
        if ("ELMS-203".equals(cardId)) {
            elms203Handler.initMalformedScenario();
            return;
        }
        if ("ELMS-204".equals(cardId)) {
            elms204Handler.initMalformedOverpaymentScenario();
            return;
        }
        assertThat(cardId).isEqualTo("ELMS-182");
        store = new InMemoryDisbursementAuditStore();
        service = new DisbursementAuditTrailService(store, FIXED_CLOCK);
        loanId = UUID.randomUUID();
        capturedException = null;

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

        service.recordAndExecuteDisbursement(new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-182-guard",
                new BigDecimal("12000.00"),
                "AED",
                "owner",
                "corr-legit",
                0L
        ));

        conflictingRequest = new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-182-guard",
                new BigDecimal("12500.00"),
                "AED",
                "owner",
                "corr-tampered",
                0L
        );
    }

    @When("the LEND domain validates the request")
    public void theLendDomainValidatesTheRequest() {
        if ("ELMS-70".equals(activeCardId)) {
            elms70Handler.validateMalformedRequest();
            return;
        }
        if ("ELMS-71".equals(activeCardId)) {
            elms71Handler.validateMalformedRequest();
            return;
        }
        if ("ELMS-185".equals(activeCardId)) {
            elms185Handler.validateMalformedRequest();
            return;
        }
        if ("ELMS-186".equals(activeCardId)) {
            elms186Handler.validateMalformedRequest();
            return;
        }
        if ("ELMS-188".equals(activeCardId)) {
            elms188Handler.validateMalformedRequest();
            return;
        }
        if ("ELMS-190".equals(activeCardId)) {
            elms190Handler.validateMalformedRequest();
            return;
        }
        if ("ELMS-191".equals(activeCardId)) {
            elms191Handler.validateMalformedRequest();
            return;
        }
        if ("ELMS-198".equals(activeCardId)) {
            elms198Handler.validateMalformedRequest();
            return;
        }
        if ("ELMS-200".equals(activeCardId)) {
            elms200Handler.validateMalformedRequest();
            return;
        }
        if ("ELMS-203".equals(activeCardId)) {
            elms203Handler.validateMalformedRequest();
            return;
        }
        if ("ELMS-204".equals(activeCardId)) {
            elms204Handler.validateMalformedRequest();
            return;
        }
        try {
            service.recordAndExecuteDisbursement(conflictingRequest);
        } catch (Exception ex) {
            capturedException = ex;
        }
    }

    @Then("it fails closed with an explicit error and zero state corruption")
    public void itFailsClosedWithAnExplicitErrorAndZeroStateCorruption() {
        if ("ELMS-70".equals(activeCardId)) {
            elms70Handler.assertFailClosedZeroStateCorruption();
            return;
        }
        if ("ELMS-71".equals(activeCardId)) {
            elms71Handler.assertFailClosedZeroStateCorruption();
            return;
        }
        if ("ELMS-185".equals(activeCardId)) {
            elms185Handler.assertFailClosedZeroStateCorruption();
            return;
        }
        if ("ELMS-186".equals(activeCardId)) {
            elms186Handler.assertFailClosedZeroStateCorruption();
            return;
        }
        if ("ELMS-188".equals(activeCardId)) {
            elms188Handler.assertFailClosedZeroStateCorruption();
            return;
        }
        if ("ELMS-190".equals(activeCardId)) {
            elms190Handler.assertFailClosedZeroStateCorruption();
            return;
        }
        if ("ELMS-191".equals(activeCardId)) {
            elms191Handler.assertFailClosedZeroStateCorruption();
            return;
        }
        if ("ELMS-198".equals(activeCardId)) {
            elms198Handler.assertFailClosedZeroStateCorruption();
            return;
        }
        if ("ELMS-200".equals(activeCardId)) {
            elms200Handler.assertFailClosedZeroStateCorruption();
            return;
        }
        if ("ELMS-203".equals(activeCardId)) {
            elms203Handler.assertFailClosedZeroStateCorruption();
            return;
        }
        if ("ELMS-204".equals(activeCardId)) {
            elms204Handler.assertFailClosedZeroStateCorruption();
            return;
        }
        assertThat(capturedException)
                .isInstanceOf(DisbursementAuditConflictException.class)
                .hasMessageContaining("idem-cucumber-elms-182-guard");

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);

        AuditChainVerificationReport report = service.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.variance()).isEqualByComparingTo("0.00");
    }

    @Given("the Digital Dirham multi-wallet operation for {string} was already applied")
    public void theDigitalDirhamMultiWalletOperationForWasAlreadyApplied(String cardId) {
        activeCardId = cardId;
        assertThat(cardId).isEqualTo("ELMS-70");
        elms70Handler.initIdempotencyScenario();
    }

    @When("the same {string} multi-wallet operation runs again")
    public void theSameMultiWalletOperationRunsAgain(String cardId) {
        assertThat(cardId).isEqualTo("ELMS-70");
        elms70Handler.replayIdempotentOperations();
    }

    @Then("the Digital Dirham multi-wallet result is unchanged and no duplicate record or outbox event is created")
    public void theDigitalDirhamMultiWalletResultIsUnchangedAndNoDuplicateRecordOrOutboxEventIsCreated() {
        assertThat(activeCardId).isEqualTo("ELMS-70");
        elms70Handler.assertIdempotentNoDuplicates();
    }

    @Given("the Digital Dirham statement operation for {string} was already applied")
    public void theDigitalDirhamStatementOperationForWasAlreadyApplied(String cardId) {
        activeCardId = cardId;
        assertThat(cardId).isEqualTo("ELMS-71");
        elms71Handler.initIdempotencyScenario();
    }

    @When("the same {string} statement operation runs again")
    public void theSameStatementOperationRunsAgain(String cardId) {
        assertThat(cardId).isEqualTo("ELMS-71");
        elms71Handler.replayIdempotentOperations();
    }

    @Then("the Digital Dirham statement result is unchanged and no duplicate record or outbox event is created")
    public void theDigitalDirhamStatementResultIsUnchangedAndNoDuplicateRecordOrOutboxEventIsCreated() {
        assertThat(activeCardId).isEqualTo("ELMS-71");
        elms71Handler.assertIdempotentNoDuplicates();
    }

    private static Path resolveRepoPath(String relativePath) {
        for (Path root : List.of(Path.of("."), Path.of(".."), Path.of("../.."))) {
            Path candidate = root.resolve(relativePath).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        return Path.of(relativePath);
    }
}
