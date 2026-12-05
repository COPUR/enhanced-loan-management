package com.loanmanagement.dashboard.application.view;

import com.loanmanagement.dashboard.domain.model.HitlApprovalStatus;

import java.time.Instant;
import java.util.List;

public record HitlOfferApprovalView(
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
        String mandateId,
        String traceparent,
        HitlApprovalStatus status,
        Instant expiresAtUtc,
        Instant decidedAtUtc,
        String decidedBy,
        String decisionReason,
        List<InstalmentScheduleItemView> instalmentPreview
) {
}
