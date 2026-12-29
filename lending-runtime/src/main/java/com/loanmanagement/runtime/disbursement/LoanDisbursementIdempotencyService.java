package com.loanmanagement.runtime.disbursement;

import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Single-domain BIAN loan disbursement service enforcing idempotency guards,
 * balanced double-entry ledger postings, optimistic locking, transactional outbox emission,
 * and post-disbursement ledger reconciliation.
 */
public class LoanDisbursementIdempotencyService {

    private static final int MONEY_SCALE = 2;

    private final LoanDisbursementStore store;
    private final Clock clock;

    public LoanDisbursementIdempotencyService(LoanDisbursementStore store, Clock clock) {
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional
    public DisbursementReceipt disburse(DisbursementRequest request) {
        Objects.requireNonNull(request, "request must not be null");

        String fingerprint = payloadFingerprint(request);
        Optional<IdempotencyRecord> existingIdem =
                store.findIdempotencyRecord(request.tenantId(), request.idempotencyKey());
        if (existingIdem.isPresent()) {
            IdempotencyRecord record = existingIdem.get();
            if (!record.payloadFingerprint().equals(fingerprint)) {
                throw new IdempotencyConflictException(
                        "Idempotency key reused with different payload: " + request.idempotencyKey()
                );
            }
            return record.receipt().asReplayed();
        }

        DisbursementLoanRecord loan = loadTenantLoanOrFail(request.tenantId(), request.loanId());

        if (loan.status() != DisbursementStatus.APPROVED) {
            throw new IllegalStateException(
                    "Loan must be in APPROVED status to disburse, found: " + loan.status()
            );
        }

        BigDecimal normalizedAmount = request.principalAmount().setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);
        BigDecimal approvedAmount = loan.approvedPrincipal().setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);
        if (normalizedAmount.compareTo(approvedAmount) != 0) {
            throw new IllegalArgumentException(
                    "Requested principal " + normalizedAmount + " does not match approved principal " + approvedAmount
            );
        }
        if (!loan.currency().equals(request.currency())) {
            throw new IllegalArgumentException(
                    "Requested currency " + request.currency() + " does not match loan currency " + loan.currency()
            );
        }

        Instant now = Instant.now(clock);
        UUID disbursementId = UUID.randomUUID();
        long nextVersion = loan.version() + 1L;

        LedgerJournalEntry debitEntry = new LedgerJournalEntry(
                UUID.randomUUID(),
                request.tenantId(),
                request.loanId(),
                LedgerEntrySide.DEBIT,
                request.sourceTreasuryAccountId(),
                normalizedAmount,
                request.currency(),
                now
        );
        LedgerJournalEntry creditEntry = new LedgerJournalEntry(
                UUID.randomUUID(),
                request.tenantId(),
                request.loanId(),
                LedgerEntrySide.CREDIT,
                request.borrowerAccountId(),
                normalizedAmount,
                request.currency(),
                now
        );
        List<LedgerJournalEntry> entries = List.of(debitEntry, creditEntry);

        String payloadJson = String.format(
                "{\"disbursementId\":\"%s\",\"tenantId\":\"%s\",\"loanId\":\"%s\",\"idempotencyKey\":\"%s\",\"principalAmount\":\"%s\",\"currency\":\"%s\",\"version\":%d}",
                disbursementId,
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                normalizedAmount.toPlainString(),
                request.currency(),
                nextVersion
        );

        DisbursementOutboxEvent outboxEvent = new DisbursementOutboxEvent(
                UUID.randomUUID(),
                request.tenantId(),
                request.loanId(),
                DisbursementOutboxEvent.EVENT_TYPE,
                payloadJson,
                now
        );

        DisbursementLoanRecord updatedLoan = new DisbursementLoanRecord(
                loan.tenantId(),
                loan.loanId(),
                DisbursementStatus.DISBURSED,
                approvedAmount,
                loan.currency(),
                nextVersion
        );

        DisbursementReceipt receipt = new DisbursementReceipt(
                disbursementId,
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                normalizedAmount,
                request.currency(),
                nextVersion,
                false,
                entries,
                outboxEvent
        );

        IdempotencyRecord idempotencyRecord = new IdempotencyRecord(
                request.idempotencyKey(),
                fingerprint,
                receipt
        );

        store.commitDisbursementAtomically(
                updatedLoan,
                request.expectedVersion(),
                idempotencyRecord,
                entries,
                outboxEvent
        );

        return receipt;
    }

    @Transactional(readOnly = true)
    public LedgerReconciliationReport reconcileDisbursementLedger(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");

        DisbursementLoanRecord loan = loadTenantLoanOrFail(tenantId, loanId);
        List<LedgerJournalEntry> entries = store.findJournalEntries(tenantId, loanId);

        BigDecimal totalDebits = BigDecimal.ZERO.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);
        BigDecimal totalCredits = BigDecimal.ZERO.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);
        for (LedgerJournalEntry entry : entries) {
            BigDecimal scaled = entry.amount().setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);
            if (entry.side() == LedgerEntrySide.DEBIT) {
                totalDebits = totalDebits.add(scaled);
            } else {
                totalCredits = totalCredits.add(scaled);
            }
        }

        BigDecimal expectedPrincipal = loan.approvedPrincipal().setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);
        BigDecimal variance = totalDebits.subtract(totalCredits).abs().setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);
        boolean balanced = variance.compareTo(BigDecimal.ZERO) == 0;
        boolean matchesPrincipal = totalDebits.compareTo(expectedPrincipal) == 0
                && totalCredits.compareTo(expectedPrincipal) == 0;
        boolean reconciled = loan.status() == DisbursementStatus.DISBURSED
                && balanced
                && matchesPrincipal
                && entries.size() >= 2;

        return new LedgerReconciliationReport(
                tenantId,
                loanId,
                expectedPrincipal,
                totalDebits,
                totalCredits,
                variance,
                entries.size(),
                balanced,
                reconciled
        );
    }

    private DisbursementLoanRecord loadTenantLoanOrFail(UUID tenantId, UUID loanId) {
        Optional<DisbursementLoanRecord> optionalLoan = store.findLoan(tenantId, loanId);
        if (optionalLoan.isEmpty()) {
            if (store.existsLoanInAnyTenant(loanId)) {
                throw new SecurityException("Cross-tenant access denied for loan " + loanId);
            }
            throw new IllegalArgumentException("Loan not found: " + loanId);
        }
        return optionalLoan.get();
    }

    private static String payloadFingerprint(DisbursementRequest request) {
        String canonical = String.join(
                "|",
                request.tenantId().toString(),
                request.loanId().toString(),
                request.principalAmount().setScale(MONEY_SCALE, RoundingMode.HALF_EVEN).toPlainString(),
                request.currency(),
                request.borrowerAccountId(),
                request.sourceTreasuryAccountId()
        );
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }
}
