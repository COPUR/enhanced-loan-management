package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.ddh.multiwallet.DdhAuditVerificationReport;
import com.loanmanagement.runtime.ddh.multiwallet.DdhCollectiveLimitCheckResult;
import com.loanmanagement.runtime.ddh.multiwallet.DdhCollectiveLimitExceededException;
import com.loanmanagement.runtime.ddh.multiwallet.DdhHolderAccessRestrictedException;
import com.loanmanagement.runtime.ddh.multiwallet.DdhMultiWalletAccessService;
import com.loanmanagement.runtime.ddh.multiwallet.DdhMultiWalletOutboxEvent;
import com.loanmanagement.runtime.ddh.multiwallet.DdhMultiWalletPolicy;
import com.loanmanagement.runtime.ddh.multiwallet.DdhWalletControlStatus;
import com.loanmanagement.runtime.ddh.multiwallet.DdhWalletCreditCommand;
import com.loanmanagement.runtime.ddh.multiwallet.DdhWalletOpenCommand;
import com.loanmanagement.runtime.ddh.multiwallet.DdhWalletReceipt;
import com.loanmanagement.runtime.ddh.multiwallet.InMemoryDdhMultiWalletStore;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Executable Cucumber scenario handler for ELMS-70:
 * [DDH] Multiple wallets per user and holder access restrictions.
 */
final class Elms70DdhMultiWalletScenarioHandler {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-31T15:30:00Z"), ZoneOffset.UTC);

    private InMemoryDdhMultiWalletStore store;
    private DdhMultiWalletAccessService service;
    private UUID holderId;
    private DdhWalletReceipt firstWalletReceipt;
    private DdhWalletReceipt secondWalletReceipt;
    private DdhWalletReceipt firstCreditReceipt;
    private DdhWalletReceipt secondCreditReceipt;
    private DdhWalletReceipt replayedOpenReceipt;
    private DdhWalletReceipt replayedCreditReceipt;
    private DdhCollectiveLimitCheckResult collectiveLimitCheck;

    private UUID disallowedHolderId;
    private DdhWalletOpenCommand disallowedOpenCommand;
    private DdhWalletCreditCommand overLimitCreditCommand;
    private Exception capturedDisallowedException;
    private Exception capturedOverLimitException;

    void initValidScenario() {
        store = new InMemoryDdhMultiWalletStore();
        service = new DdhMultiWalletAccessService(store, DdhMultiWalletPolicy.defaults(), FIXED_CLOCK);
        holderId = UUID.randomUUID();
        firstWalletReceipt = null;
        secondWalletReceipt = null;
        firstCreditReceipt = null;
        secondCreditReceipt = null;
        collectiveLimitCheck = null;
    }

    void processValidRequest() {
        firstWalletReceipt = service.openWallet(new DdhWalletOpenCommand(
                TENANT_A,
                holderId,
                "RESIDENT_INDIVIDUAL",
                true,
                "LFI-FAB-001",
                "Primary Retail DDH Wallet",
                "AED",
                "idem-cucumber-elms-70-open-1",
                "owner",
                "corr-cucumber-elms-70-1"
        ));
        secondWalletReceipt = service.openWallet(new DdhWalletOpenCommand(
                TENANT_A,
                holderId,
                "RESIDENT_INDIVIDUAL",
                true,
                "SVF-FINTECH-002",
                "Secondary Sub-Wallet",
                "AED",
                "idem-cucumber-elms-70-open-2",
                "owner",
                "corr-cucumber-elms-70-2"
        ));
        firstCreditReceipt = service.creditWallet(new DdhWalletCreditCommand(
                TENANT_A,
                holderId,
                firstWalletReceipt.wallet().walletId(),
                new BigDecimal("14000.00"),
                "AED",
                0L,
                "idem-cucumber-elms-70-credit-1",
                "owner",
                "corr-cucumber-elms-70-3"
        ));
        secondCreditReceipt = service.creditWallet(new DdhWalletCreditCommand(
                TENANT_A,
                holderId,
                secondWalletReceipt.wallet().walletId(),
                new BigDecimal("9000.00"),
                "AED",
                0L,
                "idem-cucumber-elms-70-credit-2",
                "owner",
                "corr-cucumber-elms-70-4"
        ));
        collectiveLimitCheck = service.checkCollectiveHoldingLimit(
                TENANT_A, holderId, new BigDecimal("2000.00"));
    }

    void assertAtomicAuditableOutcome() {
        assertThat(firstWalletReceipt).isNotNull();
        assertThat(secondWalletReceipt).isNotNull();
        assertThat(firstCreditReceipt).isNotNull();
        assertThat(secondCreditReceipt).isNotNull();
        assertThat(firstCreditReceipt.wallet().status()).isEqualTo(DdhWalletControlStatus.SETTLED);
        assertThat(secondCreditReceipt.wallet().status()).isEqualTo(DdhWalletControlStatus.SETTLED);
        assertThat(secondCreditReceipt.collectiveSummary().activeWalletCount()).isEqualTo(2);
        assertThat(secondCreditReceipt.collectiveSummary().collectiveBalance()).isEqualByComparingTo("23000.00");
        assertThat(secondCreditReceipt.collectiveSummary().collectiveHoldingLimit()).isEqualByComparingTo("25000.00");
        assertThat(secondCreditReceipt.collectiveSummary().remainingHeadroom()).isEqualByComparingTo("2000.00");
        assertThat(secondCreditReceipt.outboxEvent().eventType()).isEqualTo(DdhMultiWalletOutboxEvent.EVENT_TYPE);

        assertThat(collectiveLimitCheck.withinCollectiveLimit()).isTrue();
        assertThat(collectiveLimitCheck.projectedBalance()).isEqualByComparingTo("25000.00");

        DdhAuditVerificationReport report = service.verifyHolderAuditTrail(TENANT_A, holderId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.auditEntryCount()).isEqualTo(4);
        assertThat(report.variance()).isEqualByComparingTo("0.00");
    }

    void initMalformedScenario() {
        store = new InMemoryDdhMultiWalletStore();
        service = new DdhMultiWalletAccessService(store, DdhMultiWalletPolicy.defaults(), FIXED_CLOCK);
        holderId = UUID.randomUUID();
        disallowedHolderId = UUID.randomUUID();
        capturedDisallowedException = null;
        capturedOverLimitException = null;

        DdhWalletReceipt w1 = service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, holderId, "TOURIST_VISITOR", true, "LFI-ENBD-001",
                "Tourist Wallet A", "AED", "idem-cuc-70-mal-w1", "owner", "corr-cuc-70-mal-1"
        ));
        DdhWalletReceipt w2 = service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, holderId, "TOURIST_VISITOR", true, "SVF-FINTECH-01",
                "Tourist Wallet B", "AED", "idem-cuc-70-mal-w2", "owner", "corr-cuc-70-mal-2"
        ));
        service.creditWallet(new DdhWalletCreditCommand(
                TENANT_A, holderId, w1.wallet().walletId(), new BigDecimal("7500.00"),
                "AED", 0L, "idem-cuc-70-mal-c1", "owner", "corr-cuc-70-mal-3"
        ));

        disallowedOpenCommand = new DdhWalletOpenCommand(
                TENANT_A, disallowedHolderId, "SANCTIONED_ENTITY", true, "LFI-ENBD-001",
                "Prohibited Wallet", "AED", "idem-cuc-70-disallowed", "owner", "corr-cuc-70-mal-4"
        );
        // Tourist collective cap is 10,000.00 AED; 7,500.00 + 3,000.00 = 10,500.00 -> refused
        overLimitCreditCommand = new DdhWalletCreditCommand(
                TENANT_A, holderId, w2.wallet().walletId(), new BigDecimal("3000.00"),
                "AED", 0L, "idem-cuc-70-overlimit", "owner", "corr-cuc-70-mal-5"
        );
    }

    void validateMalformedRequest() {
        try {
            service.openWallet(disallowedOpenCommand);
        } catch (Exception ex) {
            capturedDisallowedException = ex;
        }
        try {
            service.creditWallet(overLimitCreditCommand);
        } catch (Exception ex) {
            capturedOverLimitException = ex;
        }
    }

    void assertFailClosedZeroStateCorruption() {
        assertThat(capturedDisallowedException)
                .isInstanceOf(DdhHolderAccessRestrictedException.class)
                .satisfies(ex -> assertThat(((DdhHolderAccessRestrictedException) ex).reasonCode())
                        .isEqualTo("HOLDER_TYPE_NOT_ALLOWED"));
        assertThat(store.findWalletsByHolder(TENANT_A, disallowedHolderId)).isEmpty();

        assertThat(capturedOverLimitException)
                .isInstanceOf(DdhCollectiveLimitExceededException.class)
                .satisfies(ex -> assertThat(((DdhCollectiveLimitExceededException) ex).excessAmount())
                        .isEqualByComparingTo("500.00"));

        DdhAuditVerificationReport report = service.verifyHolderAuditTrail(TENANT_A, holderId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.activeCollectiveBalance()).isEqualByComparingTo("7500.00");
        assertThat(report.variance()).isEqualByComparingTo("0.00");
    }

    void initIdempotencyScenario() {
        store = new InMemoryDdhMultiWalletStore();
        service = new DdhMultiWalletAccessService(store, DdhMultiWalletPolicy.defaults(), FIXED_CLOCK);
        holderId = UUID.randomUUID();

        firstWalletReceipt = service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, holderId, "UAE_CORPORATE", true, "LFI-ADCB-001",
                "Corporate Settlement Wallet", "AED", "idem-cuc-70-idem-open",
                "treasury-officer", "corr-cuc-70-idem-1"
        ));
        firstCreditReceipt = service.creditWallet(new DdhWalletCreditCommand(
                TENANT_A, holderId, firstWalletReceipt.wallet().walletId(),
                new BigDecimal("85000.00"), "AED", 0L, "idem-cuc-70-idem-credit",
                "treasury-officer", "corr-cuc-70-idem-2"
        ));
    }

    void replayIdempotentOperations() {
        replayedOpenReceipt = service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, holderId, "UAE_CORPORATE", true, "LFI-ADCB-001",
                "Corporate Settlement Wallet", "AED", "idem-cuc-70-idem-open",
                "treasury-officer", "corr-cuc-70-idem-1"
        ));
        replayedCreditReceipt = service.creditWallet(new DdhWalletCreditCommand(
                TENANT_A, holderId, firstWalletReceipt.wallet().walletId(),
                new BigDecimal("85000.00"), "AED", 0L, "idem-cuc-70-idem-credit",
                "treasury-officer", "corr-cuc-70-idem-2"
        ));
    }

    void assertIdempotentNoDuplicates() {
        assertThat(replayedOpenReceipt.replayed()).isTrue();
        assertThat(replayedOpenReceipt.wallet().walletId()).isEqualTo(firstWalletReceipt.wallet().walletId());
        assertThat(replayedCreditReceipt.replayed()).isTrue();
        assertThat(replayedCreditReceipt.wallet().balance()).isEqualByComparingTo("85000.00");

        assertThat(store.findWalletsByHolder(TENANT_A, holderId)).hasSize(1);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(2);
        DdhAuditVerificationReport report = service.verifyHolderAuditTrail(TENANT_A, holderId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.auditEntryCount()).isEqualTo(2);
    }
}
