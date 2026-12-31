package com.loanmanagement.runtime.ddh.multiwallet;

import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Locked red-first acceptance and unit test suite for ELMS-70:
 * [DDH] Multiple wallets per user and holder access restrictions.
 */
class DdhMultiWalletAccessLockedTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-31T14:00:00Z"), ZoneOffset.UTC);

    @Test
    void collectiveHoldingLimitIsAppliedAcrossAllWalletsOfAnEligibleHolder() {
        InMemoryDdhMultiWalletStore store = new InMemoryDdhMultiWalletStore();
        DdhMultiWalletAccessService service = new DdhMultiWalletAccessService(
                store, DdhMultiWalletPolicy.defaults(), FIXED_CLOCK
        );
        UUID holderId = UUID.randomUUID();

        // Resident tier collective holding limit default: 25,000.00 AED, max 5 active wallets per holder
        DdhWalletReceipt firstWallet = service.openWallet(new DdhWalletOpenCommand(
                TENANT_A,
                holderId,
                "RESIDENT_INDIVIDUAL",
                true,
                "LFI-FAB-001",
                "Everyday Spending Wallet",
                "AED",
                "idem-elms-70-open-w1",
                "owner",
                "corr-elms-70-001"
        ));
        assertThat(firstWallet.replayed()).isFalse();
        assertThat(firstWallet.wallet().status()).isEqualTo(DdhWalletControlStatus.BOOKED);
        assertThat(firstWallet.wallet().balance()).isEqualByComparingTo("0.00");
        assertThat(firstWallet.collectiveSummary().activeWalletCount()).isEqualTo(1);
        assertThat(firstWallet.collectiveSummary().collectiveHoldingLimit()).isEqualByComparingTo("25000.00");
        assertThat(firstWallet.auditEntry().sequenceNumber()).isEqualTo(1L);
        assertThat(firstWallet.outboxEvent().eventType()).isEqualTo(DdhMultiWalletOutboxEvent.EVENT_TYPE);

        DdhWalletReceipt secondWallet = service.openWallet(new DdhWalletOpenCommand(
                TENANT_A,
                holderId,
                "RESIDENT_INDIVIDUAL",
                true,
                "SVF-FINTECH-002",
                "Travel & Allowances Wallet",
                "AED",
                "idem-elms-70-open-w2",
                "owner",
                "corr-elms-70-002"
        ));
        assertThat(secondWallet.replayed()).isFalse();
        assertThat(secondWallet.collectiveSummary().activeWalletCount()).isEqualTo(2);

        // Credit 15,000.00 AED to wallet 1 and 8,000.00 AED to wallet 2 -> collective 23,000.00 AED (within 25,000.00)
        DdhWalletReceipt creditW1 = service.creditWallet(new DdhWalletCreditCommand(
                TENANT_A,
                holderId,
                firstWallet.wallet().walletId(),
                new BigDecimal("15000.00"),
                "AED",
                0L,
                "idem-elms-70-credit-w1",
                "owner",
                "corr-elms-70-003"
        ));
        assertThat(creditW1.wallet().status()).isEqualTo(DdhWalletControlStatus.SETTLED);
        assertThat(creditW1.wallet().balance()).isEqualByComparingTo("15000.00");
        assertThat(creditW1.collectiveSummary().collectiveBalance()).isEqualByComparingTo("15000.00");
        assertThat(creditW1.collectiveSummary().remainingHeadroom()).isEqualByComparingTo("10000.00");

        DdhWalletReceipt creditW2 = service.creditWallet(new DdhWalletCreditCommand(
                TENANT_A,
                holderId,
                secondWallet.wallet().walletId(),
                new BigDecimal("8000.00"),
                "AED",
                0L,
                "idem-elms-70-credit-w2",
                "owner",
                "corr-elms-70-004"
        ));
        assertThat(creditW2.wallet().balance()).isEqualByComparingTo("8000.00");
        assertThat(creditW2.collectiveSummary().collectiveBalance()).isEqualByComparingTo("23000.00");
        assertThat(creditW2.collectiveSummary().remainingHeadroom()).isEqualByComparingTo("2000.00");

        // Attempting to credit 2,500.00 AED into wallet 2 breaches collective 25,000.00 AED limit even though wallet 2 only holds 8,000.00 AED
        DdhCollectiveLimitCheckResult deniedCheck = service.checkCollectiveHoldingLimit(
                TENANT_A, holderId, new BigDecimal("2500.00")
        );
        assertThat(deniedCheck.withinCollectiveLimit()).isFalse();
        assertThat(deniedCheck.collectiveBalance()).isEqualByComparingTo("23000.00");
        assertThat(deniedCheck.projectedBalance()).isEqualByComparingTo("25500.00");
        assertThat(deniedCheck.excessAmount()).isEqualByComparingTo("500.00");

        assertThatThrownBy(() -> service.creditWallet(new DdhWalletCreditCommand(
                TENANT_A,
                holderId,
                secondWallet.wallet().walletId(),
                new BigDecimal("2500.00"),
                "AED",
                1L,
                "idem-elms-70-credit-breach",
                "owner",
                "corr-elms-70-005"
        )))
                .isInstanceOf(DdhCollectiveLimitExceededException.class)
                .satisfies(ex -> {
                    DdhCollectiveLimitExceededException lex = (DdhCollectiveLimitExceededException) ex;
                    assertThat(lex.collectiveBalance()).isEqualByComparingTo("23000.00");
                    assertThat(lex.collectiveLimit()).isEqualByComparingTo("25000.00");
                    assertThat(lex.excessAmount()).isEqualByComparingTo("500.00");
                });

        // Zero partial mutation after collective limit refusal
        DdhCollectiveLimitCheckResult postRefusal = service.checkCollectiveHoldingLimit(
                TENANT_A, holderId, new BigDecimal("2000.00")
        );
        assertThat(postRefusal.withinCollectiveLimit()).isTrue();
        assertThat(postRefusal.collectiveBalance()).isEqualByComparingTo("23000.00");

        DdhAuditVerificationReport auditReport = service.verifyHolderAuditTrail(TENANT_A, holderId);
        assertThat(auditReport.chainIntact()).isTrue();
        assertThat(auditReport.reconciled()).isTrue();
        assertThat(auditReport.variance()).isEqualByComparingTo("0.00");
    }

    @Test
    void disallowedHolderTypesUnverifiedKycAndMaxWalletCountFailClosedWithZeroStateMutation() {
        InMemoryDdhMultiWalletStore store = new InMemoryDdhMultiWalletStore();
        DdhMultiWalletPolicy tightCountPolicy = new DdhMultiWalletPolicy(
                true,
                2,
                new BigDecimal("25000.00"),
                new BigDecimal("250000.00"),
                new BigDecimal("10000.00"),
                new BigDecimal("10000000.00"),
                DdhMultiWalletPolicy.DEFAULT_ALLOWED_ROLES,
                3,
                16,
                25
        );
        DdhMultiWalletAccessService service = new DdhMultiWalletAccessService(store, tightCountPolicy, FIXED_CLOCK);

        // Disallowed holder types: SANCTIONED_ENTITY, UNLICENSED_FOREIGN_FI, ANONYMOUS_BEARER
        for (String disallowedType : new String[]{"SANCTIONED_ENTITY", "UNLICENSED_FOREIGN_FI", "ANONYMOUS_BEARER"}) {
            UUID disallowedHolder = UUID.randomUUID();
            assertThatThrownBy(() -> service.openWallet(new DdhWalletOpenCommand(
                    TENANT_A,
                    disallowedHolder,
                    disallowedType,
                    true,
                    "LFI-FAB-001",
                    "Blocked Wallet",
                    "AED",
                    "idem-disallowed-" + disallowedType,
                    "owner",
                    "corr-disallowed-" + disallowedType
            )))
                    .isInstanceOf(DdhHolderAccessRestrictedException.class)
                    .satisfies(ex -> assertThat(((DdhHolderAccessRestrictedException) ex).reasonCode())
                            .isEqualTo("HOLDER_TYPE_NOT_ALLOWED"));

            assertThat(store.findWalletsByHolder(TENANT_A, disallowedHolder)).isEmpty();
        }

        // Allowed holder type without KYC fails closed
        UUID unverifiedHolder = UUID.randomUUID();
        assertThatThrownBy(() -> service.openWallet(new DdhWalletOpenCommand(
                TENANT_A,
                unverifiedHolder,
                "TOURIST_VISITOR",
                false,
                "LFI-ENBD-001",
                "Tourist Wallet",
                "AED",
                "idem-no-kyc-001",
                "owner",
                "corr-no-kyc-001"
        )))
                .isInstanceOf(DdhHolderAccessRestrictedException.class)
                .satisfies(ex -> assertThat(((DdhHolderAccessRestrictedException) ex).reasonCode())
                        .isEqualTo("KYC_VERIFICATION_REQUIRED"));
        assertThat(store.findWalletsByHolder(TENANT_A, unverifiedHolder)).isEmpty();

        // Max wallets per holder (2 in custom policy) enforced
        UUID touristHolder = UUID.randomUUID();
        service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, touristHolder, "TOURIST_VISITOR", true, "LFI-ENBD-001",
                "Tourist Wallet 1", "AED", "idem-tourist-w1", "owner", "corr-t1"
        ));
        service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, touristHolder, "TOURIST_VISITOR", true, "LFI-ENBD-001",
                "Tourist Wallet 2", "AED", "idem-tourist-w2", "owner", "corr-t2"
        ));
        assertThatThrownBy(() -> service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, touristHolder, "TOURIST_VISITOR", true, "LFI-ENBD-001",
                "Tourist Wallet 3", "AED", "idem-tourist-w3", "owner", "corr-t3"
        )))
                .isInstanceOf(DdhHolderAccessRestrictedException.class)
                .satisfies(ex -> assertThat(((DdhHolderAccessRestrictedException) ex).reasonCode())
                        .isEqualTo("MAX_WALLETS_PER_HOLDER_EXCEEDED"));
        assertThat(store.findWalletsByHolder(TENANT_A, touristHolder)).hasSize(2);
    }

    @Test
    void idempotentReplayReturnsOriginalReceiptWhileTamperedPayloadFailsClosed() {
        InMemoryDdhMultiWalletStore store = new InMemoryDdhMultiWalletStore();
        DdhMultiWalletAccessService service = new DdhMultiWalletAccessService(
                store, DdhMultiWalletPolicy.defaults(), FIXED_CLOCK
        );
        UUID holderId = UUID.randomUUID();

        DdhWalletOpenCommand openCmd = new DdhWalletOpenCommand(
                TENANT_A,
                holderId,
                "UAE_CORPORATE",
                true,
                "LFI-ADCB-001",
                "Corporate Treasury Wallet",
                "AED",
                "idem-elms-70-corp-open",
                "treasury-officer",
                "corr-elms-70-corp-01"
        );

        DdhWalletReceipt firstOpen = service.openWallet(openCmd);
        DdhWalletReceipt replayedOpen = service.openWallet(openCmd);

        assertThat(firstOpen.replayed()).isFalse();
        assertThat(replayedOpen.replayed()).isTrue();
        assertThat(replayedOpen.wallet().walletId()).isEqualTo(firstOpen.wallet().walletId());
        assertThat(store.findWalletsByHolder(TENANT_A, holderId)).hasSize(1);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);

        DdhWalletCreditCommand creditCmd = new DdhWalletCreditCommand(
                TENANT_A,
                holderId,
                firstOpen.wallet().walletId(),
                new BigDecimal("120000.00"),
                "AED",
                0L,
                "idem-elms-70-corp-credit",
                "treasury-officer",
                "corr-elms-70-corp-02"
        );

        DdhWalletReceipt firstCredit = service.creditWallet(creditCmd);
        DdhWalletReceipt replayedCredit = service.creditWallet(creditCmd);

        assertThat(firstCredit.replayed()).isFalse();
        assertThat(replayedCredit.replayed()).isTrue();
        assertThat(replayedCredit.wallet().balance()).isEqualByComparingTo("120000.00");
        assertThat(replayedCredit.collectiveSummary().collectiveBalance()).isEqualByComparingTo("120000.00");
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(2);

        // Tampered amount under same idempotency key fails closed
        assertThatThrownBy(() -> service.creditWallet(new DdhWalletCreditCommand(
                TENANT_A,
                holderId,
                firstOpen.wallet().walletId(),
                new BigDecimal("125000.00"),
                "AED",
                0L,
                "idem-elms-70-corp-credit",
                "treasury-officer",
                "corr-elms-70-corp-tampered"
        )))
                .isInstanceOf(DdhIdempotencyConflictException.class)
                .hasMessageContaining("idem-elms-70-corp-credit");

        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(2);
    }

    @Test
    void reversalRestoresCollectiveHeadroomIdempotentlyAndEnforcesOptimisticLocking() {
        InMemoryDdhMultiWalletStore store = new InMemoryDdhMultiWalletStore();
        DdhMultiWalletAccessService service = new DdhMultiWalletAccessService(
                store, DdhMultiWalletPolicy.defaults(), FIXED_CLOCK
        );
        UUID holderId = UUID.randomUUID();

        DdhWalletReceipt opened = service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, holderId, "TOURIST_VISITOR", true, "LFI-FAB-001",
                "Tourist Spend", "AED", "idem-rev-open-01", "owner", "corr-rev-01"
        ));
        // Tourist limit is 10,000.00 AED
        DdhWalletReceipt funded = service.creditWallet(new DdhWalletCreditCommand(
                TENANT_A, holderId, opened.wallet().walletId(), new BigDecimal("9000.00"),
                "AED", 0L, "idem-rev-credit-01", "owner", "corr-rev-02"
        ));
        assertThat(funded.wallet().version()).isEqualTo(1L);

        // Stale optimistic lock version rejected
        assertThatThrownBy(() -> service.reverseOrCloseWallet(new DdhWalletReverseCommand(
                TENANT_A, holderId, opened.wallet().walletId(), 0L,
                "TOURIST_DEPARTURE_REDEMPTION", "idem-rev-stale", "owner", "corr-rev-stale"
        ))).isInstanceOf(OptimisticLockingFailureException.class);

        DdhWalletReverseCommand reverseCmd = new DdhWalletReverseCommand(
                TENANT_A, holderId, opened.wallet().walletId(), 1L,
                "TOURIST_DEPARTURE_REDEMPTION", "idem-rev-exec-01", "owner", "corr-rev-03"
        );
        DdhWalletReceipt reversed = service.reverseOrCloseWallet(reverseCmd);
        DdhWalletReceipt replayedReverse = service.reverseOrCloseWallet(reverseCmd);

        assertThat(reversed.replayed()).isFalse();
        assertThat(reversed.wallet().status()).isEqualTo(DdhWalletControlStatus.REVERSED);
        assertThat(reversed.wallet().balance()).isEqualByComparingTo("0.00");
        assertThat(reversed.collectiveSummary().activeWalletCount()).isZero();
        assertThat(reversed.collectiveSummary().collectiveBalance()).isEqualByComparingTo("0.00");
        assertThat(reversed.collectiveSummary().remainingHeadroom()).isEqualByComparingTo("10000.00");
        assertThat(replayedReverse.replayed()).isTrue();

        DdhAuditVerificationReport report = service.verifyHolderAuditTrail(TENANT_A, holderId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
    }

    @Test
    void enforcesCrossTenantIsolationNonAedCurrencyRejectionAndFeatureFlagKillSwitch() {
        InMemoryDdhMultiWalletStore store = new InMemoryDdhMultiWalletStore();
        DdhMultiWalletAccessService service = new DdhMultiWalletAccessService(
                store, DdhMultiWalletPolicy.defaults(), FIXED_CLOCK
        );
        UUID holderId = UUID.randomUUID();

        DdhWalletReceipt opened = service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, holderId, "RESIDENT_INDIVIDUAL", true, "LFI-FAB-001",
                "Primary DDH", "AED", "idem-tenant-a-open", "owner", "corr-ta-01"
        ));

        // Cross-tenant credit attempt fails closed
        assertThatThrownBy(() -> service.creditWallet(new DdhWalletCreditCommand(
                TENANT_B, holderId, opened.wallet().walletId(), new BigDecimal("500.00"),
                "AED", 0L, "idem-xtenant-credit", "owner", "corr-tb-01"
        ))).isInstanceOf(SecurityException.class);

        // Non-AED currency rejected for Digital Dirham wallet
        assertThatThrownBy(() -> service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, UUID.randomUUID(), "RESIDENT_INDIVIDUAL", true, "LFI-FAB-001",
                "USD Attempt", "USD", "idem-non-aed", "owner", "corr-usd-01"
        ))).isInstanceOf(DdhValidationException.class);

        // Feature flag kill switch fails closed
        DdhMultiWalletPolicy disabledPolicy = DdhMultiWalletPolicy.defaults().withEnabled(false);
        DdhMultiWalletAccessService disabledService = new DdhMultiWalletAccessService(store, disabledPolicy, FIXED_CLOCK);
        assertThatThrownBy(() -> disabledService.openWallet(new DdhWalletOpenCommand(
                TENANT_A, UUID.randomUUID(), "RESIDENT_INDIVIDUAL", true, "LFI-FAB-001",
                "Disabled Feature Wallet", "AED", "idem-disabled-01", "owner", "corr-dis-01"
        )))
                .isInstanceOf(DdhHolderAccessRestrictedException.class)
                .satisfies(ex -> assertThat(((DdhHolderAccessRestrictedException) ex).reasonCode())
                        .isEqualTo("DDH_MULTI_WALLET_FEATURE_DISABLED"));
    }

    @Test
    void flywayMigrationGherkinSpecsAndIoBudgetPolicyArePresentAndCompliant() throws IOException {
        Path migration = resolvePath("lending-runtime/src/main/resources/db/migration/V70__ddh_multi_wallet_holder_access_rls.sql",
                "src/main/resources/db/migration/V70__ddh_multi_wallet_holder_access_rls.sql");
        assertThat(migration).exists();
        String sql = Files.readString(migration);
        assertThat(sql).contains("PRIMARY KEY (tenant_id, id)");
        assertThat(sql).contains("UNIQUE (tenant_id, idempotency_key)");
        assertThat(sql).contains("ENABLE ROW LEVEL SECURITY");
        assertThat(sql).contains("FORCE ROW LEVEL SECURITY");
        assertThat(sql).contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid");
        assertThat(sql).contains("trg_ddh_wallet_audit_entries_append_only");

        Path lendFeature = resolvePath("src/test/resources/features/lend/elms_70_ddh_multi_wallet_holder_access.feature",
                "../src/test/resources/features/lend/elms_70_ddh_multi_wallet_holder_access.feature");
        assertThat(lendFeature).exists();
        assertThat(Files.readString(lendFeature)).contains("@ELMS-70");

        Path backlogFeature = resolvePath("features/backlog/elms_70.feature",
                "../features/backlog/elms_70.feature");
        assertThat(backlogFeature).exists();
        assertThat(Files.readString(backlogFeature)).contains("@ELMS-70");

        DdhMultiWalletPolicy defaults = DdhMultiWalletPolicy.defaults();
        assertThat(defaults.maxQueriesPerRequest()).isBetween(1, 5);
        assertThat(defaults.maxLatencyBudgetMs()).isBetween(1, 50);
    }

    private static Path resolvePath(String primary, String fallback) {
        Path p = Path.of(primary);
        return Files.exists(p) ? p : Path.of(fallback);
    }
}
