package com.loanmanagement.acceptance.application;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

public final class LendContracts {

    private LendContracts() {
    }

    public record KycStatusRequest(boolean kycPassed) {
    }

    public record OpenWalletRequest(
            @NotBlank String walletId,
            @NotBlank String customerRef,
            @NotBlank @Pattern(regexp = "^[A-Z]{3}$") String currency
    ) {
    }

    public record WalletStateRequest(@NotBlank String status) {
    }

    public record TopUpWalletRequest(
            @Min(1) long amountMinorUnits,
            @NotBlank @Pattern(regexp = "^[A-Z]{3}$") String currency,
            @NotBlank String rail,
            @NotBlank String railReference
    ) {
    }

    public record CheckoutPaymentRequest(
            @NotBlank String orderId,
            @Min(1) long orderTotalMinorUnits,
            @NotBlank @Pattern(regexp = "^[A-Z]{3}$") String currency
    ) {
    }

    public record RefundWalletRequest(
            @NotBlank String originalOrderId,
            long refundAmountMinorUnits,
            @NotBlank @Pattern(regexp = "^[A-Z]{3}$") String currency,
            @NotBlank String reason
    ) {
    }

    public record WalletResponse(
            String walletId,
            String customerRef,
            String status,
            long balanceMinorUnits,
            String currency,
            int entryCount,
            Instant updatedAtUtc
    ) {
    }

    public record WalletTransactionResponse(
            String walletId,
            String transactionId,
            String entryType,
            long amountMinorUnits,
            long balanceAfterMinorUnits,
            String currency,
            String outboxEventId,
            Instant occurredAtUtc
    ) {
    }

    public record CreateDisclosureRequest(
            @NotBlank String customerRef,
            String offerRef,
            @Min(1) long principalMinor,
            @Min(1) int nominalMonthlyRateBps,
            @Min(1) int termMonths,
            @NotBlank String currency
    ) {
    }

    public record PreContractDisclosureResponse(
            String disclosureId,
            String offerRef,
            String customerRef,
            String currency,
            long principalMinor,
            int termMonths,
            int nominalMonthlyRateBps,
            int effectiveAnnualPercentageRateBps,
            long bsmvMinor,
            long kkdfMinor,
            long totalInterestMinor,
            long totalRepaymentMinor,
            Instant issuedAtUtc
    ) {
    }

    public record DisburseLoanRequest(
            @NotBlank String loanId,
            @NotBlank String customerRef,
            @Min(1) long principalMinor,
            @Min(1) int monthlyRateBps,
            @Min(1) int termMonths,
            @NotBlank String currency
    ) {
    }

    public record LoanPaymentRequest(
            @Min(1) long amountMinor,
            @NotBlank String currency
    ) {
    }

    public record LoanInstallmentView(
            int installmentNumber,
            LocalDate dueDate,
            long amountMinor,
            String status
    ) {
    }

    public record LoanSummaryView(
            String loanId,
            String customerRef,
            String currency,
            long principalMinor,
            int termMonths,
            long totalRepaymentMinor,
            long outstandingMinor,
            String status,
            List<LoanInstallmentView> installments
    ) {
    }

    public record StandaloneAcceptOfferRequest(
            @NotBlank String customerRef,
            boolean humanApproved,
            @NotBlank String approverRef
    ) {
    }
}
