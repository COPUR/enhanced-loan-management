package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.ddh.multiwallet.DdhMultiWalletAccessService;
import com.loanmanagement.runtime.ddh.multiwallet.DdhMultiWalletPolicy;
import com.loanmanagement.runtime.ddh.multiwallet.DdhWalletCreditCommand;
import com.loanmanagement.runtime.ddh.multiwallet.DdhWalletOpenCommand;
import com.loanmanagement.runtime.ddh.multiwallet.DdhWalletReceipt;
import com.loanmanagement.runtime.ddh.multiwallet.InMemoryDdhMultiWalletStore;
import com.loanmanagement.runtime.ddh.symbol.ClientSymbolSupport;
import com.loanmanagement.runtime.ddh.symbol.DdhDirhamSymbolPolicy;
import com.loanmanagement.runtime.ddh.symbol.DdhDirhamSymbolService;
import com.loanmanagement.runtime.ddh.symbol.DdhIssueStatementCommand;
import com.loanmanagement.runtime.ddh.symbol.DdhStatementControlStatus;
import com.loanmanagement.runtime.ddh.symbol.DdhStatementLineInput;
import com.loanmanagement.runtime.ddh.symbol.DdhStatementReceipt;
import com.loanmanagement.runtime.ddh.symbol.DdhStatementRecord;
import com.loanmanagement.runtime.ddh.symbol.DdhSymbolAuditVerificationReport;
import com.loanmanagement.runtime.ddh.symbol.DdhSymbolOutboxEvent;
import com.loanmanagement.runtime.ddh.symbol.DdhSymbolValidationException;
import com.loanmanagement.runtime.ddh.symbol.DdhWalletDisplayView;
import com.loanmanagement.runtime.ddh.symbol.DirhamForm;
import com.loanmanagement.runtime.ddh.symbol.DirhamSymbolConstants;
import com.loanmanagement.runtime.ddh.symbol.InMemoryDdhDirhamSymbolStore;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Executable Cucumber scenario handler for ELMS-71:
 * [DDH] Official Dirham symbol support in wallets, statements and APIs.
 */
final class Elms71DdhDirhamSymbolScenarioHandler {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-31T18:30:00Z"), ZoneOffset.UTC);

    private InMemoryDdhMultiWalletStore walletStore;
    private DdhMultiWalletAccessService walletService;
    private InMemoryDdhDirhamSymbolStore symbolStore;
    private DdhDirhamSymbolService symbolService;
    private UUID holderId;
    private UUID walletId;

    private DdhWalletDisplayView supportedWalletDisplay;
    private DdhWalletDisplayView fallbackWalletDisplay;
    private DdhStatementReceipt issuedStatement;
    private DdhStatementRecord fallbackStatement;
    private DdhStatementReceipt replayedStatement;

    private Exception capturedSymbolCurrencyError;
    private Exception capturedUnbalancedError;
    private DdhIssueStatementCommand badCurrencyStatementCmd;
    private DdhIssueStatementCommand unbalancedStatementCmd;

    void initValidScenario() {
        walletStore = new InMemoryDdhMultiWalletStore();
        walletService = new DdhMultiWalletAccessService(walletStore, DdhMultiWalletPolicy.defaults(), FIXED_CLOCK);
        symbolStore = new InMemoryDdhDirhamSymbolStore();
        symbolService = new DdhDirhamSymbolService(symbolStore, walletStore, DdhDirhamSymbolPolicy.defaults(), FIXED_CLOCK);
        holderId = UUID.randomUUID();
        DdhWalletReceipt opened = walletService.openWallet(new DdhWalletOpenCommand(
                TENANT_A, holderId, "RESIDENT_INDIVIDUAL", true, "LFI-FAB-001",
                "DDH Official Symbol Wallet", "AED", "idem-cuc-71-open", "owner", "corr-cuc-71-1"
        ));
        walletId = opened.wallet().walletId();
        walletService.creditWallet(new DdhWalletCreditCommand(
                TENANT_A, holderId, walletId, new BigDecimal("2500.75"),
                "AED", 0L, "idem-cuc-71-credit", "owner", "corr-cuc-71-2"
        ));
        supportedWalletDisplay = null;
        fallbackWalletDisplay = null;
        issuedStatement = null;
        fallbackStatement = null;
    }

    void processValidRequest() {
        supportedWalletDisplay = symbolService.renderWalletDisplay(
                TENANT_A, holderId, walletId, DirhamForm.DIGITAL, ClientSymbolSupport.UNICODE_U20C3
        );
        fallbackWalletDisplay = symbolService.renderWalletDisplay(
                TENANT_A, holderId, walletId, DirhamForm.PHYSICAL, ClientSymbolSupport.LEGACY_FALLBACK
        );
        issuedStatement = symbolService.issueStatement(new DdhIssueStatementCommand(
                TENANT_A,
                holderId,
                walletId,
                "2026-12",
                "AED",
                new BigDecimal("0.00"),
                new BigDecimal("2500.75"),
                List.of(
                        new DdhStatementLineInput("TXN-CUC-1", "Payroll DDH funding", new BigDecimal("3000.00"),
                                "AED", Instant.parse("2026-12-05T08:00:00Z")),
                        new DdhStatementLineInput("TXN-CUC-2", "Utility bill payment", new BigDecimal("-499.25"),
                                "AED", Instant.parse("2026-12-08T14:00:00Z"))
                ),
                "DIGITAL",
                "UNICODE_U20C3",
                "idem-cuc-71-stmt-1",
                "owner",
                "corr-cuc-71-3"
        ));
        fallbackStatement = symbolService.getStatement(
                TENANT_A, holderId, issuedStatement.statement().statementId(), ClientSymbolSupport.LEGACY_FALLBACK
        );
    }

    void assertAtomicAuditableOutcome() {
        assertThat(supportedWalletDisplay.currency()).isEqualTo("AED");
        assertThat(supportedWalletDisplay.balanceDisplay().officialSymbolUsed()).isTrue();
        assertThat(supportedWalletDisplay.balanceDisplay().formattedAmount())
                .isEqualTo(DirhamSymbolConstants.OFFICIAL_UNICODE_SYMBOL + DirhamSymbolConstants.NON_BREAKING_SPACE + "2,500.75");
        assertThat(supportedWalletDisplay.balanceDisplay().formattedAmount()).doesNotContain("AED");

        assertThat(fallbackWalletDisplay.currency()).isEqualTo("AED");
        assertThat(fallbackWalletDisplay.balanceDisplay().fallbackApplied()).isTrue();
        assertThat(fallbackWalletDisplay.balanceDisplay().formattedAmount())
                .isEqualTo("AED" + DirhamSymbolConstants.NON_BREAKING_SPACE + "2,500.75");

        assertThat(issuedStatement.statement().status()).isEqualTo(DdhStatementControlStatus.SETTLED);
        assertThat(issuedStatement.statement().currency()).isEqualTo("AED");
        assertThat(issuedStatement.statement().closingBalanceDisplay().formattedAmount())
                .isEqualTo("\u20C3\u00A02,500.75");
        assertThat(issuedStatement.outboxEvent().eventType()).isEqualTo(DdhSymbolOutboxEvent.EVENT_TYPE);
        assertThat(issuedStatement.outboxEvent().payloadJson()).contains("\"currency\":\"AED\"");

        assertThat(fallbackStatement.currency()).isEqualTo("AED");
        assertThat(fallbackStatement.closingBalanceDisplay().formattedAmount()).isEqualTo("AED\u00A02,500.75");
        assertThat(fallbackStatement.lines().get(1).display().formattedAmount()).isEqualTo("-AED\u00A0499.25");

        DdhSymbolAuditVerificationReport report = symbolService.verifyStatementAuditTrail(TENANT_A, holderId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.isoAedPreserved()).isTrue();
        assertThat(report.auditEntryCount()).isEqualTo(1);
    }

    void initMalformedScenario() {
        symbolStore = new InMemoryDdhDirhamSymbolStore();
        symbolService = new DdhDirhamSymbolService(symbolStore, DdhDirhamSymbolPolicy.defaults(), FIXED_CLOCK);
        holderId = UUID.randomUUID();
        walletId = UUID.randomUUID();
        capturedSymbolCurrencyError = null;
        capturedUnbalancedError = null;

        badCurrencyStatementCmd = new DdhIssueStatementCommand(
                TENANT_A, holderId, walletId, "2026-12", DirhamSymbolConstants.OFFICIAL_UNICODE_SYMBOL,
                new BigDecimal("0.00"), new BigDecimal("100.00"),
                List.of(new DdhStatementLineInput("TXN-BAD-1", "Bad currency payload", new BigDecimal("100.00"),
                        "AED", Instant.parse("2026-12-10T10:00:00Z"))),
                "DIGITAL", "UNICODE_U20C3", "idem-cuc-71-bad-ccy", "owner", "corr-cuc-71-mal-1"
        );
        unbalancedStatementCmd = new DdhIssueStatementCommand(
                TENANT_A, holderId, walletId, "2026-12", "AED",
                new BigDecimal("500.00"), new BigDecimal("999.00"),
                List.of(new DdhStatementLineInput("TXN-BAD-2", "Mismatched total", new BigDecimal("100.00"),
                        "AED", Instant.parse("2026-12-11T10:00:00Z"))),
                "PHYSICAL", "LEGACY_FALLBACK", "idem-cuc-71-unbal", "owner", "corr-cuc-71-mal-2"
        );
    }

    void validateMalformedRequest() {
        try {
            symbolService.issueStatement(badCurrencyStatementCmd);
        } catch (Exception ex) {
            capturedSymbolCurrencyError = ex;
        }
        try {
            symbolService.issueStatement(unbalancedStatementCmd);
        } catch (Exception ex) {
            capturedUnbalancedError = ex;
        }
    }

    void assertFailClosedZeroStateCorruption() {
        assertThat(capturedSymbolCurrencyError)
                .isInstanceOf(DdhSymbolValidationException.class)
                .satisfies(ex -> assertThat(((DdhSymbolValidationException) ex).violationCode())
                        .isEqualTo("CURRENCY_CODE_NOT_ISO_AED"));
        assertThat(capturedUnbalancedError)
                .isInstanceOf(DdhSymbolValidationException.class)
                .satisfies(ex -> assertThat(((DdhSymbolValidationException) ex).violationCode())
                        .isEqualTo("STATEMENT_BALANCE_RECONCILIATION_MISMATCH"));

        assertThat(symbolStore.findStatementsByHolder(TENANT_A, holderId)).isEmpty();
        assertThat(symbolStore.findOutboxEvents(TENANT_A)).isEmpty();
    }

    void initIdempotencyScenario() {
        symbolStore = new InMemoryDdhDirhamSymbolStore();
        symbolService = new DdhDirhamSymbolService(symbolStore, DdhDirhamSymbolPolicy.defaults(), FIXED_CLOCK);
        holderId = UUID.randomUUID();
        walletId = UUID.randomUUID();

        issuedStatement = symbolService.issueStatement(new DdhIssueStatementCommand(
                TENANT_A, holderId, walletId, "2026-12", "AED",
                new BigDecimal("1000.00"), new BigDecimal("1500.00"),
                List.of(new DdhStatementLineInput("TXN-IDEM-71", "Corporate DDH settlement", new BigDecimal("500.00"),
                        "AED", Instant.parse("2026-12-20T09:00:00Z"))),
                "DIGITAL", "VECTOR_SVG_BADGE", "idem-cuc-71-replay", "treasury-officer", "corr-cuc-71-idem"
        ));
    }

    void replayIdempotentOperations() {
        replayedStatement = symbolService.issueStatement(new DdhIssueStatementCommand(
                TENANT_A, holderId, walletId, "2026-12", "AED",
                new BigDecimal("1000.00"), new BigDecimal("1500.00"),
                List.of(new DdhStatementLineInput("TXN-IDEM-71", "Corporate DDH settlement", new BigDecimal("500.00"),
                        "AED", Instant.parse("2026-12-20T09:00:00Z"))),
                "DIGITAL", "VECTOR_SVG_BADGE", "idem-cuc-71-replay", "treasury-officer", "corr-cuc-71-idem"
        ));
    }

    void assertIdempotentNoDuplicates() {
        assertThat(replayedStatement.replayed()).isTrue();
        assertThat(replayedStatement.statement().statementId()).isEqualTo(issuedStatement.statement().statementId());
        assertThat(replayedStatement.statement().currency()).isEqualTo("AED");
        assertThat(symbolStore.findStatementsByHolder(TENANT_A, holderId)).hasSize(1);
        assertThat(symbolStore.findOutboxEvents(TENANT_A)).hasSize(1);

        DdhSymbolAuditVerificationReport report = symbolService.verifyStatementAuditTrail(TENANT_A, holderId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.isoAedPreserved()).isTrue();
        assertThat(report.auditEntryCount()).isEqualTo(1);
    }
}
