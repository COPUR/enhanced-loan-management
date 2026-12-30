package com.loanmanagement.runtime.disbursement;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;

/**
 * Single-domain BIAN loan disbursement idempotency guard and double-entry ledger reconciler.
 */
public class LoanDisbursementIdempotencyService {

    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_EVEN);
    private static final String LOAN_RECEIVABLE_GL = "GL-LOAN-RECEIVABLE";

    private final LoanDisbursementStore store;
    private final Clock clock;

    public LoanDisbursementIdempotencyService(LoanDisbursementStore store) {
        this(store, Clock.systemUTC());
    }

    public LoanDisbursementIdempotencyService(LoanDisbursementStore store, Clock clock) {
        this.store = Objects.requireNonNull(store, "store is required");
        this.clock = Objects.requireNonNull(clock, "clock is required");
    }

    @Transactional
    public DisbursementReceipt disburse(DisbursementRequest request) {
        Objects.requireNonNull(request, "request is required");

        Optional<DisbursementIdempotencyRecord> existingIdem =
                store.findIdempotency(request.tenantId(), request.idempotencyKey());
        if (existingIdem.isPresent()) {
            DisbursementIdempotencyRecord record = existingIdem.get();
            if (!record.requestFingerprint().equals(request.canonicalFingerprint())) {
                throw new DisbursementGuardException(
                        "IDEMPOTENCY_PAYLOAD_CONFLICT",
                        "Idempotency key already bound to a different disbursement payload");
            }
            return record.receipt().asReplay();
        }

        LoanDisbursementAccountRecord loan = store.findLoan(request.tenantId(), request.loanId())
                .orElseThrow(() -> new IllegalArgumentException("Loan not found: " + request.loanId()));

        if (!loan.currency().equalsIgnoreCase(request.currency())) {
            throw new IllegalArgumentException(
                    "Currency mismatch: expected " + loan.currency() + " but got " + request.currency());
        }

        if (loan.status() == LoanDisbursementStatus.DISBURSED) {
            throw new DisbursementGuardException(
                    "LOAN_ALREADY_DISBURSED",
                    "Loan has already been disbursed; duplicate payout refused");
        }

        if (loan.status() != LoanDisbursementStatus.APPROVED) {
            throw new DisbursementGuardException(
                    "LOAN_NOT_APPROVED",
                    "Loan status " + loan.status() + " is not eligible for disbursement");
        }

        if (request.amount().compareTo(loan.approvedPrincipal()) != 0) {
            throw new DisbursementGuardException(
                    "PRINCIPAL_AMOUNT_MISMATCH",
                    "Disbursement amount " + request.amount()
                            + " does not match approved principal " + loan.approvedPrincipal());
        }

        if (!loan.borrowerAccountRef().equals(request.borrowerAccountRef())) {
            throw new DisbursementGuardException(
                    "BORROWER_ACCOUNT_MISMATCH",
                    "Borrower account reference does not match approved loan record");
        }

        Instant now = clock.instant();
        List<DoubleEntryLedgerPosting> postings = List.of(
                new DoubleEntryLedgerPosting(
                        UUID.randomUUID(),
                        loan.tenantId(),
                        loan.loanId(),
                        request.idempotencyKey(),
                        LOAN_RECEIVABLE_GL,
                        LedgerEntrySide.DEBIT,
                        request.amount(),
                        loan.currency(),
                        now),
                new DoubleEntryLedgerPosting(
                        UUID.randomUUID(),
                        loan.tenantId(),
                        loan.loanId(),
                        request.idempotencyKey(),
                        loan.borrowerAccountRef(),
                        LedgerEntrySide.CREDIT,
                        request.amount(),
                        loan.currency(),
                        now));

        DisbursementReconciliationReport report =
                reconcileLedger(loan.tenantId(), loan.loanId(), loan.approvedPrincipal(), postings);
        if (!report.balanced()) {
            throw new DisbursementGuardException("LEDGER_IMBALANCE", report.diagnosticMessage());
        }

        LoanDisbursementAccountRecord updatedLoan = new LoanDisbursementAccountRecord(
                loan.tenantId(),
                loan.loanId(),
                loan.borrowerAccountRef(),
                loan.currency(),
                loan.approvedPrincipal(),
                request.amount(),
                LoanDisbursementStatus.DISBURSED,
                loan.version() + 1L,
                now);

        store.saveLoanWithOptimisticLock(updatedLoan, request.expectedVersion());
        store.appendLedgerPostings(loan.tenantId(), loan.loanId(), postings);

        UUID outboxEventId = UUID.randomUUID();
        DisbursementOutboxEvent outboxEvent = new DisbursementOutboxEvent(
                outboxEventId,
                updatedLoan.tenantId(),
                updatedLoan.loanId(),
                DisbursementOutboxEvent.EVENT_TYPE_DISBURSEMENT_RECONCILED,
                request.idempotencyKey(),
                buildOutboxPayload(request, updatedLoan),
                now);
        store.appendOutbox(outboxEvent);

        DisbursementReceipt receipt = new DisbursementReceipt(
                updatedLoan.tenantId(),
                updatedLoan.loanId(),
                request.idempotencyKey(),
                updatedLoan.disbursedAmount(),
                updatedLoan.currency(),
                updatedLoan.borrowerAccountRef(),
                updatedLoan.status(),
                updatedLoan.version(),
                false,
                outboxEventId,
                postings,
                report);

        store.saveIdempotency(new DisbursementIdempotencyRecord(
                request.tenantId(),
                request.idempotencyKey(),
                request.canonicalFingerprint(),
                receipt,
                now));

        return receipt;
    }

    public DisbursementReconciliationReport reconcileLedger(
            UUID tenantId,
            UUID loanId,
            BigDecimal expectedPrincipal,
            List<DoubleEntryLedgerPosting> postings) {
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(loanId, "loanId is required");
        Objects.requireNonNull(expectedPrincipal, "expectedPrincipal is required");
        Objects.requireNonNull(postings, "postings is required");

        BigDecimal normalizedExpected = expectedPrincipal.setScale(2, RoundingMode.HALF_EVEN);
        BigDecimal totalDebits = postings.stream()
                .filter(p -> p.side() == LedgerEntrySide.DEBIT)
                .map(DoubleEntryLedgerPosting::amount)
                .reduce(ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_EVEN);
        BigDecimal totalCredits = postings.stream()
                .filter(p -> p.side() == LedgerEntrySide.CREDIT)
                .map(DoubleEntryLedgerPosting::amount)
                .reduce(ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_EVEN);

        BigDecimal doubleEntryDrift = totalDebits.subtract(totalCredits).setScale(2, RoundingMode.HALF_EVEN);
        if (doubleEntryDrift.signum() != 0) {
            return new DisbursementReconciliationReport(
                    tenantId,
                    loanId,
                    totalDebits,
                    totalCredits,
                    doubleEntryDrift,
                    normalizedExpected,
                    false,
                    "Double-entry imbalance: debits " + totalDebits + " != credits " + totalCredits);
        }

        BigDecimal principalDrift = totalDebits.subtract(normalizedExpected).setScale(2, RoundingMode.HALF_EVEN);
        if (principalDrift.signum() != 0) {
            return new DisbursementReconciliationReport(
                    tenantId,
                    loanId,
                    totalDebits,
                    totalCredits,
                    principalDrift,
                    normalizedExpected,
                    false,
                    "Posted disbursement " + totalDebits + " does not match approved principal " + normalizedExpected);
        }

        return new DisbursementReconciliationReport(
                tenantId,
                loanId,
                totalDebits,
                totalCredits,
                ZERO,
                normalizedExpected,
                true,
                "BALANCED");
    }

    private static String buildOutboxPayload(
            DisbursementRequest request, LoanDisbursementAccountRecord updatedLoan) {
        return "{\"tenantId\":\"" + updatedLoan.tenantId()
                + "\",\"loanId\":\"" + updatedLoan.loanId()
                + "\",\"idempotencyKey\":\"" + request.idempotencyKey()
                + "\",\"borrowerAccountRef\":\"" + updatedLoan.borrowerAccountRef()
                + "\",\"currency\":\"" + updatedLoan.currency()
                + "\",\"disbursedAmount\":\"" + updatedLoan.disbursedAmount().toPlainString()
                + "\",\"statusAfter\":\"" + updatedLoan.status().name()
                + "\",\"versionAfter\":" + updatedLoan.version() + "}";
    }
}
