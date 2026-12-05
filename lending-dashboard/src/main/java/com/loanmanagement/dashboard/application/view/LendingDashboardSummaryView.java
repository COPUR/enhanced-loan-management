package com.loanmanagement.dashboard.application.view;

import java.time.Instant;
import java.util.List;

public record LendingDashboardSummaryView(
        Instant asOfUtc,
        String currency,
        boolean dryRun,
        boolean externalPublishingEnabled,
        double walletTopUpsTotalAed,
        double walletCheckoutTotalAed,
        double walletRefundsTotalAed,
        double walletRefundRatioPct,
        int walletTopUpCount,
        int loanApplicationsCount,
        int approvedLoansCount,
        int underReviewLoansCount,
        int declinedLoansCount,
        double approvalRatePct,
        double kfsDisclosureCoveragePct,
        double humanOfferAcceptanceCompliancePct,
        int autonomousBindingsCount,
        int pendingHitlOffersCount,
        int acceptedHitlOffersCount,
        double instalmentOnTimeRatePct,
        double par30RatePct,
        int collectionsOpenCount,
        int dueInstalmentsCount,
        int paidOnTimeCount,
        double bnplLimitUtilizationPct,
        double bnplGrantedLimitTotalAed,
        double bnplOutstandingTotalAed,
        double cashbackEarnedTotalAed,
        double cashbackClawbackRatePct,
        List<BusinessKpiCardView> kpis
) {
}
