package com.loanmanagement.runtime.ddh.symbol;

import com.loanmanagement.runtime.ddh.multiwallet.DdhMultiWalletAccessService;
import com.loanmanagement.runtime.ddh.multiwallet.DdhMultiWalletPolicy;
import com.loanmanagement.runtime.ddh.multiwallet.DdhWalletCreditCommand;
import com.loanmanagement.runtime.ddh.multiwallet.DdhWalletOpenCommand;
import com.loanmanagement.runtime.ddh.multiwallet.DdhWalletReceipt;
import com.loanmanagement.runtime.ddh.multiwallet.InMemoryDdhMultiWalletStore;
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
 * Locked red-first acceptance and unit test suite for ELMS-71:
 * [DDH] Official Dirham symbol support in wallets, statements and APIs.
 */
class DdhDirhamSymbolLockedTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-31T18:00:00Z"), ZoneOffset.UTC);

    @Test
    void rendersOfficialDirhamSymbolInWalletsAndStatementsWithAedFallbackWhilePreservingIso4217InApiPayloads() {
        InMemoryDdhMultiWalletStore walletStore = new InMemoryDdhMultiWalletStore();
        DdhMultiWalletAccessService walletService = new DdhMultiWalletAccessService(
                walletStore, DdhMultiWalletPolicy.defaults(), FIXED_CLOCK
        );
        InMemoryDdhDirhamSymbolStore symbolStore = new InMemoryDdhDirhamSymbolStore();
        DdhDirhamSymbolService symbolService = new DdhDirhamSymbolService(
                symbolStore, walletStore, DdhDirhamSymbolPolicy.defaults(), FIXED_CLOCK
        );

        UUID holderId = UUID.randomUUID();
        DdhWalletReceipt opened = walletService.openWallet(new DdhWalletOpenCommand(
                TENANT_A, holderId, "RESIDENT_INDIVIDUAL", true, "LFI-FAB-001",
                "Primary Digital Dirham Wallet", "AED", "idem-elms-71-open-w1", "owner", "corr-elms-71-001"
        ));
        walletService.creditWallet(new DdhWalletCreditCommand(
                TENANT_A, holderId, opened.wallet().walletId(), new BigDecimal("1450.50"),
                "AED", 0L, "idem-elms-71-cred-w1", "owner", "corr-elms-71-002"
        ));

        // 1. Wallet display with Unicode 18.0 U+20C3 support (Digital Dirham form)
        DdhWalletDisplayView supportedWallet = symbolService.renderWalletDisplay(
                TENANT_A, holderId, opened.wallet().walletId(),
                DirhamForm.DIGITAL, ClientSymbolSupport.UNICODE_U20C3
        );
        assertThat(supportedWallet.currency()).isEqualTo("AED");
        assertThat(supportedWallet.balance()).isEqualByComparingTo("1450.50");
        assertThat(supportedWallet.balanceDisplay().currency()).isEqualTo("AED");
        assertThat(supportedWallet.balanceDisplay().officialSymbolUsed()).isTrue();
        assertThat(supportedWallet.balanceDisplay().fallbackApplied()).isFalse();
        assertThat(supportedWallet.balanceDisplay().displaySymbol()).isEqualTo(DirhamSymbolConstants.OFFICIAL_UNICODE_SYMBOL);
        assertThat(supportedWallet.balanceDisplay().symbolCodePoint()).isEqualTo("U+20C3");
        assertThat(supportedWallet.balanceDisplay().dirhamForm()).isEqualTo(DirhamForm.DIGITAL);
        assertThat(supportedWallet.balanceDisplay().assetId()).isEqualTo("cbuae-dirham-digital-v1");
        assertThat(supportedWallet.balanceDisplay().formattedAmount()).isEqualTo("\u20C3\u00A01,450.50");
        assertThat(supportedWallet.balanceDisplay().formattedAmount()).doesNotContain("AED");
        assertThat(supportedWallet.balanceDisplay().minDigitalSizePx()).isEqualTo(12);
        assertThat(supportedWallet.balanceDisplay().minPrintSizePt()).isEqualTo(5);
        assertThat(supportedWallet.balanceDisplay().clearspaceRatio()).isEqualTo("1/3");

        // 2. Wallet display with legacy client fallback -> AED prefix while API currency remains ISO 4217 AED
        DdhWalletDisplayView fallbackWallet = symbolService.renderWalletDisplay(
                TENANT_A, holderId, opened.wallet().walletId(),
                DirhamForm.PHYSICAL, ClientSymbolSupport.LEGACY_FALLBACK
        );
        assertThat(fallbackWallet.currency()).isEqualTo("AED");
        assertThat(fallbackWallet.balanceDisplay().currency()).isEqualTo("AED");
        assertThat(fallbackWallet.balanceDisplay().officialSymbolUsed()).isFalse();
        assertThat(fallbackWallet.balanceDisplay().fallbackApplied()).isTrue();
        assertThat(fallbackWallet.balanceDisplay().displaySymbol()).isEqualTo("AED");
        assertThat(fallbackWallet.balanceDisplay().dirhamForm()).isEqualTo(DirhamForm.PHYSICAL);
        assertThat(fallbackWallet.balanceDisplay().assetId()).isEqualTo("cbuae-dirham-physical-v1");
        assertThat(fallbackWallet.balanceDisplay().formattedAmount()).isEqualTo("AED\u00A01,450.50");
        assertThat(fallbackWallet.balanceDisplay().formattedAmount()).doesNotContain("\u20C3");

        // 3. Statement issuance renders lines and balances with official Dirham symbol & keeps ISO 4217 AED
        List<DdhStatementLineInput> lines = List.of(
                new DdhStatementLineInput("TXN-0001", "Salary DDH credit", new BigDecimal("2000.00"), "AED",
                        Instant.parse("2026-12-10T09:00:00Z")),
                new DdhStatementLineInput("TXN-0002", "Merchant POS settlement", new BigDecimal("-549.50"), "AED",
                        Instant.parse("2026-12-12T11:30:00Z"))
        );
        DdhStatementReceipt receipt = symbolService.issueStatement(new DdhIssueStatementCommand(
                TENANT_A,
                holderId,
                opened.wallet().walletId(),
                "2026-12",
                "AED",
                new BigDecimal("0.00"),
                new BigDecimal("1450.50"),
                lines,
                "DIGITAL",
                "UNICODE_U20C3",
                "idem-elms-71-stmt-001",
                "owner",
                "corr-elms-71-003"
        ));
        assertThat(receipt.replayed()).isFalse();
        assertThat(receipt.statement().status()).isEqualTo(DdhStatementControlStatus.SETTLED);
        assertThat(receipt.statement().currency()).isEqualTo("AED");
        assertThat(receipt.statement().closingBalanceDisplay().formattedAmount()).isEqualTo("\u20C3\u00A01,450.50");
        assertThat(receipt.statement().lines()).hasSize(2);
        assertThat(receipt.statement().lines().get(0).currency()).isEqualTo("AED");
        assertThat(receipt.statement().lines().get(0).display().formattedAmount()).isEqualTo("\u20C3\u00A02,000.00");
        assertThat(receipt.statement().lines().get(1).currency()).isEqualTo("AED");
        assertThat(receipt.statement().lines().get(1).display().formattedAmount()).isEqualTo("-\u20C3\u00A0549.50");
        assertThat(receipt.auditEntry().sequenceNumber()).isEqualTo(1L);
        assertThat(receipt.outboxEvent().eventType()).isEqualTo(DdhSymbolOutboxEvent.EVENT_TYPE);
        assertThat(receipt.outboxEvent().payloadJson()).contains("\"currency\":\"AED\"");

        // 4. Re-fetching same statement for an unsupported legacy client falls back to AED cleanly
        DdhStatementRecord legacyView = symbolService.getStatement(
                TENANT_A, holderId, receipt.statement().statementId(), ClientSymbolSupport.LEGACY_FALLBACK
        );
        assertThat(legacyView.currency()).isEqualTo("AED");
        assertThat(legacyView.closingBalanceDisplay().fallbackApplied()).isTrue();
        assertThat(legacyView.closingBalanceDisplay().formattedAmount()).isEqualTo("AED\u00A01,450.50");
        assertThat(legacyView.lines().get(1).display().formattedAmount()).isEqualTo("-AED\u00A0549.50");
    }

    @Test
    void rejectsSymbolGlyphsInApiCurrencyFieldsNonAedCodesAndUnbalancedStatementsFailClosed() {
        InMemoryDdhDirhamSymbolStore symbolStore = new InMemoryDdhDirhamSymbolStore();
        DdhDirhamSymbolService service = new DdhDirhamSymbolService(
                symbolStore, DdhDirhamSymbolPolicy.defaults(), FIXED_CLOCK
        );

        // API currency payload MUST stay ISO 4217 "AED"; passing symbol glyphs or foreign codes fails closed
        for (String invalidCurrency : List.of("\u20C3", "\u062F.\u0625", "DH", "Dhs", "USD", "EUR", "", "   ")) {
            assertThatThrownBy(() -> service.formatAmount(
                    new BigDecimal("100.00"), invalidCurrency, DirhamForm.DIGITAL, ClientSymbolSupport.UNICODE_U20C3
            ))
                    .isInstanceOf(DdhSymbolValidationException.class)
                    .satisfies(ex -> assertThat(((DdhSymbolValidationException) ex).violationCode())
                            .isEqualTo("CURRENCY_CODE_NOT_ISO_AED"));
        }

        UUID holderId = UUID.randomUUID();
        UUID walletId = UUID.randomUUID();

        // Statement with symbol glyph in line currency fails closed with zero state persisted
        assertThatThrownBy(() -> service.issueStatement(new DdhIssueStatementCommand(
                TENANT_A,
                holderId,
                walletId,
                "2026-12",
                "AED",
                new BigDecimal("100.00"),
                new BigDecimal("250.00"),
                List.of(new DdhStatementLineInput(
                        "TXN-BAD-CCY", "Invalid symbol as currency", new BigDecimal("150.00"),
                        DirhamSymbolConstants.OFFICIAL_UNICODE_SYMBOL, Instant.parse("2026-12-15T10:00:00Z")
                )),
                "DIGITAL",
                "UNICODE_U20C3",
                "idem-elms-71-bad-line-ccy",
                "owner",
                "corr-elms-71-bad-1"
        )))
                .isInstanceOf(DdhSymbolValidationException.class)
                .satisfies(ex -> assertThat(((DdhSymbolValidationException) ex).violationCode())
                        .isEqualTo("CURRENCY_CODE_NOT_ISO_AED"));
        assertThat(symbolStore.findStatementsByHolder(TENANT_A, holderId)).isEmpty();
        assertThat(symbolStore.findOutboxEvents(TENANT_A)).isEmpty();

        // Unbalanced statement (opening 100 + line 50 != closing 200) fails closed with zero partial state
        assertThatThrownBy(() -> service.issueStatement(new DdhIssueStatementCommand(
                TENANT_A,
                holderId,
                walletId,
                "2026-12",
                "AED",
                new BigDecimal("100.00"),
                new BigDecimal("200.00"),
                List.of(new DdhStatementLineInput(
                        "TXN-DRIFT", "Partial entry", new BigDecimal("50.00"),
                        "AED", Instant.parse("2026-12-15T10:00:00Z")
                )),
                "PHYSICAL",
                "UNICODE_U20C3",
                "idem-elms-71-drift",
                "owner",
                "corr-elms-71-drift"
        )))
                .isInstanceOf(DdhSymbolValidationException.class)
                .satisfies(ex -> assertThat(((DdhSymbolValidationException) ex).violationCode())
                        .isEqualTo("STATEMENT_BALANCE_RECONCILIATION_MISMATCH"));
        assertThat(symbolStore.findStatementsByHolder(TENANT_A, holderId)).isEmpty();
    }

    @Test
    void idempotentStatementReplayReturnsOriginalReceiptWhileTamperedPayloadFailsClosed() {
        InMemoryDdhDirhamSymbolStore symbolStore = new InMemoryDdhDirhamSymbolStore();
        DdhDirhamSymbolService service = new DdhDirhamSymbolService(
                symbolStore, DdhDirhamSymbolPolicy.defaults(), FIXED_CLOCK
        );
        UUID holderId = UUID.randomUUID();
        UUID walletId = UUID.randomUUID();

        DdhIssueStatementCommand cmd = new DdhIssueStatementCommand(
                TENANT_A,
                holderId,
                walletId,
                "2026-12",
                "AED",
                new BigDecimal("500.00"),
                new BigDecimal("1250.00"),
                List.of(new DdhStatementLineInput(
                        "TXN-IDEM-01", "Top-up settlement", new BigDecimal("750.00"),
                        "AED", Instant.parse("2026-12-20T08:00:00Z")
                )),
                "DIGITAL",
                "VECTOR_SVG_BADGE",
                "idem-elms-71-replay-001",
                "treasury-officer",
                "corr-elms-71-replay-1"
        );

        DdhStatementReceipt first = service.issueStatement(cmd);
        DdhStatementReceipt replay = service.issueStatement(cmd);

        assertThat(first.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.statement().statementId()).isEqualTo(first.statement().statementId());
        assertThat(symbolStore.findStatementsByHolder(TENANT_A, holderId)).hasSize(1);
        assertThat(symbolStore.findOutboxEvents(TENANT_A)).hasSize(1);

        // Tampered closing balance under same idempotency key fails closed
        assertThatThrownBy(() -> service.issueStatement(new DdhIssueStatementCommand(
                TENANT_A,
                holderId,
                walletId,
                "2026-12",
                "AED",
                new BigDecimal("500.00"),
                new BigDecimal("1300.00"),
                List.of(new DdhStatementLineInput(
                        "TXN-IDEM-01", "Top-up settlement", new BigDecimal("800.00"),
                        "AED", Instant.parse("2026-12-20T08:00:00Z")
                )),
                "DIGITAL",
                "VECTOR_SVG_BADGE",
                "idem-elms-71-replay-001",
                "treasury-officer",
                "corr-elms-71-replay-tampered"
        )))
                .isInstanceOf(DdhSymbolIdempotencyConflictException.class)
                .hasMessageContaining("idem-elms-71-replay-001");

        assertThat(symbolStore.findOutboxEvents(TENANT_A)).hasSize(1);
    }

    @Test
    void voidStatementEnforcesOptimisticLockingIdempotencyAndHashChainedAuditIntegrity() {
        InMemoryDdhDirhamSymbolStore symbolStore = new InMemoryDdhDirhamSymbolStore();
        DdhDirhamSymbolService service = new DdhDirhamSymbolService(
                symbolStore, DdhDirhamSymbolPolicy.defaults(), FIXED_CLOCK
        );
        UUID holderId = UUID.randomUUID();
        UUID walletId = UUID.randomUUID();

        DdhStatementReceipt issued = service.issueStatement(new DdhIssueStatementCommand(
                TENANT_A, holderId, walletId, "2026-12", "AED",
                new BigDecimal("100.00"), new BigDecimal("350.00"),
                List.of(new DdhStatementLineInput(
                        "TXN-VOID-01", "DDH transfer", new BigDecimal("250.00"),
                        "AED", Instant.parse("2026-12-22T12:00:00Z")
                )),
                "PHYSICAL", "UNICODE_U20C3", "idem-elms-71-void-issue", "owner", "corr-elms-71-v1"
        ));
        assertThat(issued.statement().version()).isEqualTo(0L);

        // Stale optimistic version fails closed
        assertThatThrownBy(() -> service.voidStatement(new DdhVoidStatementCommand(
                TENANT_A, holderId, issued.statement().statementId(), 5L,
                "STATEMENT_REISSUE_REQUIRED", "idem-elms-71-void-stale", "owner", "corr-elms-71-v2"
        ))).isInstanceOf(OptimisticLockingFailureException.class);

        DdhVoidStatementCommand voidCmd = new DdhVoidStatementCommand(
                TENANT_A, holderId, issued.statement().statementId(), 0L,
                "STATEMENT_REISSUE_REQUIRED", "idem-elms-71-void-ok", "owner", "corr-elms-71-v3"
        );
        DdhStatementReceipt voided = service.voidStatement(voidCmd);
        DdhStatementReceipt replayedVoid = service.voidStatement(voidCmd);

        assertThat(voided.replayed()).isFalse();
        assertThat(voided.statement().status()).isEqualTo(DdhStatementControlStatus.REVERSED);
        assertThat(voided.statement().version()).isEqualTo(1L);
        assertThat(replayedVoid.replayed()).isTrue();

        DdhSymbolAuditVerificationReport report = service.verifyStatementAuditTrail(TENANT_A, holderId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.isoAedPreserved()).isTrue();
        assertThat(report.auditEntryCount()).isEqualTo(2);
        assertThat(report.activeStatementCount()).isZero();
    }

    @Test
    void enforcesCrossTenantIsolationFeatureFlagKillSwitchAndArabicFallback() {
        InMemoryDdhDirhamSymbolStore symbolStore = new InMemoryDdhDirhamSymbolStore();
        DdhDirhamSymbolService service = new DdhDirhamSymbolService(
                symbolStore, DdhDirhamSymbolPolicy.defaults(), FIXED_CLOCK
        );
        UUID holderId = UUID.randomUUID();
        UUID walletId = UUID.randomUUID();

        DdhStatementReceipt issued = service.issueStatement(new DdhIssueStatementCommand(
                TENANT_A, holderId, walletId, "2026-12", "AED",
                new BigDecimal("0.00"), new BigDecimal("750.00"),
                List.of(new DdhStatementLineInput(
                        "TXN-XT-01", "Credit", new BigDecimal("750.00"),
                        "AED", Instant.parse("2026-12-23T10:00:00Z")
                )),
                "DIGITAL", "ARABIC_FALLBACK", "idem-elms-71-xt-issue", "owner", "corr-elms-71-xt1"
        ));
        assertThat(issued.statement().currency()).isEqualTo("AED");
        assertThat(issued.statement().closingBalanceDisplay().displaySymbol())
                .isEqualTo(DirhamSymbolConstants.ARABIC_FALLBACK_SYMBOL);
        assertThat(issued.statement().closingBalanceDisplay().fallbackApplied()).isTrue();
        assertThat(issued.statement().closingBalanceDisplay().formattedAmount()).isEqualTo("\u062F.\u0625\u00A0750.00");

        // Cross-tenant read and void fail closed with SecurityException
        assertThatThrownBy(() -> service.getStatement(
                TENANT_B, holderId, issued.statement().statementId(), ClientSymbolSupport.UNICODE_U20C3
        )).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.voidStatement(new DdhVoidStatementCommand(
                TENANT_B, holderId, issued.statement().statementId(), 0L,
                "CROSS_TENANT_ATTEMPT", "idem-elms-71-xt-void", "owner", "corr-elms-71-xt2"
        ))).isInstanceOf(SecurityException.class);

        // Feature-flag kill switch fails closed
        DdhDirhamSymbolService disabledService = new DdhDirhamSymbolService(
                symbolStore, DdhDirhamSymbolPolicy.defaults().withEnabled(false), FIXED_CLOCK
        );
        assertThatThrownBy(() -> disabledService.formatAmount(
                new BigDecimal("100.00"), "AED", DirhamForm.DIGITAL, ClientSymbolSupport.UNICODE_U20C3
        ))
                .isInstanceOf(DdhSymbolFeatureDisabledException.class)
                .satisfies(ex -> assertThat(((DdhSymbolFeatureDisabledException) ex).reasonCode())
                        .isEqualTo("DDH_DIRHAM_SYMBOL_FEATURE_DISABLED"));
    }

    @Test
    void flywayMigrationGherkinSpecsAndIoBudgetPolicyArePresentAndCompliant() throws IOException {
        Path migration = resolvePath(
                "lending-runtime/src/main/resources/db/migration/V71__ddh_official_dirham_symbol_statements_rls.sql",
                "src/main/resources/db/migration/V71__ddh_official_dirham_symbol_statements_rls.sql");
        assertThat(migration).exists();
        String sql = Files.readString(migration);
        assertThat(sql).contains("PRIMARY KEY (tenant_id, id)");
        assertThat(sql).contains("UNIQUE (tenant_id, idempotency_key)");
        assertThat(sql).contains("CHECK (currency = 'AED')");
        assertThat(sql).contains("ENABLE ROW LEVEL SECURITY");
        assertThat(sql).contains("FORCE ROW LEVEL SECURITY");
        assertThat(sql).contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid");
        assertThat(sql).contains("trg_ddh_dirham_statement_audit_append_only");

        Path lendFeature = resolvePath(
                "src/test/resources/features/lend/elms_71_ddh_official_dirham_symbol.feature",
                "../src/test/resources/features/lend/elms_71_ddh_official_dirham_symbol.feature");
        assertThat(lendFeature).exists();
        assertThat(Files.readString(lendFeature)).contains("@ELMS-71");

        Path backlogFeature = resolvePath(
                "features/backlog/elms_71.feature",
                "../features/backlog/elms_71.feature");
        assertThat(backlogFeature).exists();
        assertThat(Files.readString(backlogFeature)).contains("@ELMS-71");

        DdhDirhamSymbolPolicy defaults = DdhDirhamSymbolPolicy.defaults();
        assertThat(defaults.maxQueriesPerRequest()).isBetween(1, 5);
        assertThat(defaults.maxLatencyBudgetMs()).isBetween(1, 50);
    }

    private static Path resolvePath(String primary, String fallback) {
        Path p = Path.of(primary);
        return Files.exists(p) ? p : Path.of(fallback);
    }
}
