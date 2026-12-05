package com.loanmanagement.dashboard.domain.model;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

public record HitlCreditOffer(
        String tenantId,
        String approvalId,
        String offerId,
        String requestId,
        String customerRef,
        String lenderName,
        String currency,
        double offerAmountAed,
        double aprPct,
        double feeTotalAed,
        double totalRepayableAed,
        int termMonths,
        double monthlyInstalmentAed,
        boolean kfsDisclosed,
        boolean autonomousBinding,
        String mandateId,
        String traceparent,
        HitlApprovalStatus status,
        Instant expiresAtUtc,
        Instant decidedAtUtc,
        String decidedBy,
        String decisionReason,
        List<InstalmentScheduleItem> instalmentPreview
) {
    public HitlCreditOffer {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(approvalId, "approvalId must not be null");
        Objects.requireNonNull(offerId, "offerId must not be null");
        Objects.requireNonNull(requestId, "requestId must not be null");
        Objects.requireNonNull(customerRef, "customerRef must not be null");
        Objects.requireNonNull(lenderName, "lenderName must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(mandateId, "mandateId must not be null");
        Objects.requireNonNull(traceparent, "traceparent must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(expiresAtUtc, "expiresAtUtc must not be null");
        instalmentPreview = instalmentPreview == null ? List.of() : List.copyOf(instalmentPreview);
    }

    public HitlCreditOffer withDecision(
            HitlApprovalStatus newStatus,
            Instant decidedAt,
            String verifiedReviewerId,
            String reason,
            String requestTraceparent) {
        return new HitlCreditOffer(
                tenantId,
                approvalId,
                offerId,
                requestId,
                customerRef,
                lenderName,
                currency,
                offerAmountAed,
                aprPct,
                feeTotalAed,
                totalRepayableAed,
                termMonths,
                monthlyInstalmentAed,
                kfsDisclosed,
                false,
                mandateId,
                requestTraceparent,
                newStatus,
                expiresAtUtc,
                decidedAt,
                verifiedReviewerId,
                reason,
                instalmentPreview);
    }
}
