package com.loanmanagement.marketplace.domain.model;

import java.time.Instant;
import java.util.Objects;

public class LoanDisbursement {

    private final String disbursementId;
    private final LoanRequestId requestId;
    private final OfferId offerId;
    private final BankCode bankCode;
    private final String walletId;
    private final long amountMinorUnits;
    private final String currency;
    private final String bankChannelRef;
    private DisbursementStatus status;
    private String compensationRef;
    private Instant occurredAt;

    private LoanDisbursement(
            String disbursementId,
            LoanRequestId requestId,
            OfferId offerId,
            BankCode bankCode,
            String walletId,
            long amountMinorUnits,
            String currency,
            String bankChannelRef,
            DisbursementStatus status,
            String compensationRef,
            Instant occurredAt) {
        this.disbursementId = Objects.requireNonNull(disbursementId, "disbursementId must not be null");
        this.requestId = Objects.requireNonNull(requestId, "requestId must not be null");
        this.offerId = Objects.requireNonNull(offerId, "offerId must not be null");
        this.bankCode = Objects.requireNonNull(bankCode, "bankCode must not be null");
        this.walletId = Objects.requireNonNull(walletId, "walletId must not be null");
        this.amountMinorUnits = amountMinorUnits;
        this.currency = Objects.requireNonNull(currency, "currency must not be null");
        this.bankChannelRef = Objects.requireNonNull(bankChannelRef, "bankChannelRef must not be null");
        this.status = Objects.requireNonNull(status, "status must not be null");
        this.compensationRef = compensationRef;
        this.occurredAt = Objects.requireNonNull(occurredAt, "occurredAt must not be null");
    }

    public static LoanDisbursement disbursed(
            String disbursementId,
            LoanRequestId requestId,
            OfferId offerId,
            BankCode bankCode,
            String walletId,
            long amountMinorUnits,
            String currency,
            String bankChannelRef,
            Instant occurredAt) {
        return new LoanDisbursement(
                disbursementId, requestId, offerId, bankCode, walletId, amountMinorUnits, currency,
                bankChannelRef, DisbursementStatus.DISBURSED_TO_WALLET, null, occurredAt);
    }

    public static LoanDisbursement rehydrate(
            String disbursementId,
            LoanRequestId requestId,
            OfferId offerId,
            BankCode bankCode,
            String walletId,
            long amountMinorUnits,
            String currency,
            String bankChannelRef,
            DisbursementStatus status,
            String compensationRef,
            Instant occurredAt) {
        return new LoanDisbursement(
                disbursementId, requestId, offerId, bankCode, walletId, amountMinorUnits, currency,
                bankChannelRef, status, compensationRef, occurredAt);
    }

    public void markCompensated(String compensationRef, Instant now) {
        this.compensationRef = Objects.requireNonNull(compensationRef, "compensationRef must not be null");
        this.status = DisbursementStatus.COMPENSATED_RETURNED_TO_LENDER;
        this.occurredAt = Objects.requireNonNull(now, "now must not be null");
    }

    public String getDisbursementId() {
        return disbursementId;
    }

    public LoanRequestId getRequestId() {
        return requestId;
    }

    public OfferId getOfferId() {
        return offerId;
    }

    public BankCode getBankCode() {
        return bankCode;
    }

    public String getWalletId() {
        return walletId;
    }

    public long getAmountMinorUnits() {
        return amountMinorUnits;
    }

    public String getCurrency() {
        return currency;
    }

    public String getBankChannelRef() {
        return bankChannelRef;
    }

    public DisbursementStatus getStatus() {
        return status;
    }

    public String getCompensationRef() {
        return compensationRef;
    }

    public Instant getOccurredAt() {
        return occurredAt;
    }
}
