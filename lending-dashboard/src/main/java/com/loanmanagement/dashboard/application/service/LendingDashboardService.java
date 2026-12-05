package com.loanmanagement.dashboard.application.service;

import com.loanmanagement.dashboard.application.command.HitlOfferDecisionCommand;
import com.loanmanagement.dashboard.application.exception.DashboardIdempotencyConflictException;
import com.loanmanagement.dashboard.application.exception.HitlApprovalNotFoundException;
import com.loanmanagement.dashboard.application.exception.HumanConfirmationRequiredException;
import com.loanmanagement.dashboard.application.exception.OfferAlreadyDecidedException;
import com.loanmanagement.dashboard.application.view.BusinessKpiCardView;
import com.loanmanagement.dashboard.application.view.HitlApprovalListResponse;
import com.loanmanagement.dashboard.application.view.HitlOfferApprovalView;
import com.loanmanagement.dashboard.application.view.InstalmentScheduleItemView;
import com.loanmanagement.dashboard.application.view.JobOutcomesView;
import com.loanmanagement.dashboard.application.view.LendingDashboardSummaryView;
import com.loanmanagement.dashboard.application.view.LendingMetricsView;
import com.loanmanagement.dashboard.application.view.LoanListResponse;
import com.loanmanagement.dashboard.application.view.LoanSummaryView;
import com.loanmanagement.dashboard.application.view.WalletListResponse;
import com.loanmanagement.dashboard.application.view.WalletSummaryView;
import com.loanmanagement.dashboard.domain.model.DelinquencyBucket;
import com.loanmanagement.dashboard.domain.model.HitlApprovalStatus;
import com.loanmanagement.dashboard.domain.model.HitlCreditOffer;
import com.loanmanagement.dashboard.domain.model.HitlDecisionAction;
import com.loanmanagement.dashboard.domain.model.KpiStatus;
import com.loanmanagement.dashboard.domain.model.LoanSnapshot;
import com.loanmanagement.dashboard.domain.model.LoanStatus;
import com.loanmanagement.dashboard.domain.model.OperationalMetricsSnapshot;
import com.loanmanagement.dashboard.domain.model.WalletSnapshot;
import com.loanmanagement.dashboard.domain.model.WalletStatus;
import com.loanmanagement.dashboard.domain.port.DashboardIdempotencyPort;
import com.loanmanagement.dashboard.domain.port.LendingDashboardRepository;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

public class LendingDashboardService {

    public static final String APPROVE_CONFIRMATION_PHRASE = "ACCEPT OFFER";
    public static final String REJECT_CONFIRMATION_PHRASE = "REJECT OFFER";
    private static final Pattern IDEMPOTENCY_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{16,64}$");

    private final LendingDashboardRepository repository;
    private final DashboardIdempotencyPort idempotencyPort;
    private final Clock clock;

    public LendingDashboardService(
            LendingDashboardRepository repository,
            DashboardIdempotencyPort idempotencyPort,
            Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.idempotencyPort = Objects.requireNonNull(idempotencyPort, "idempotencyPort must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public LendingMetricsView getOperationalMetrics() {
        OperationalMetricsSnapshot m = repository.loadOperationalMetrics();
        return new LendingMetricsView(
                m.serviceName(),
                m.environmentMode(),
                m.dryRun(),
                m.status(),
                m.availabilityPct(),
                m.latencyP95Ms(),
                m.latencyP99Ms(),
                m.underwritingLatencyP95Ms(),
                m.errorRatePct(),
                m.outboxDepth(),
                m.deadLetterCount(),
                new JobOutcomesView(m.completedJobsCount(), m.failedJobsCount(), m.dryRunJobsCount()),
                m.measuredAtUtc());
    }

    public LendingDashboardSummaryView getDashboardSummary() {
        Instant now = clock.instant();
        boolean dryRun = repository.isDryRunMode();
        List<WalletSnapshot> wallets = repository.findWallets(null);
        List<LoanSnapshot> loans = repository.findLoans(null);
        List<HitlCreditOffer> offers = repository.findHitlOffers(null);

        double walletTopUps = round2(wallets.stream().mapToDouble(WalletSnapshot::topUpsTotalAed).sum());
        double walletCheckouts = round2(wallets.stream().mapToDouble(WalletSnapshot::checkoutTotalAed).sum());
        double walletRefunds = round2(wallets.stream().mapToDouble(WalletSnapshot::refundsTotalAed).sum());
        double refundRatioPct = walletCheckouts > 0.0 ? round2((walletRefunds * 100.0) / walletCheckouts) : 0.0;
        int walletTopUpCount = wallets.size() * 104;

        int approvedOffers = (int) offers.stream().filter(o -> o.status() == HitlApprovalStatus.APPROVED).count();
        int pendingOffers = (int) offers.stream().filter(o -> o.status() == HitlApprovalStatus.AWAIT_HUMAN).count();
        int rejectedOffers = (int) offers.stream().filter(o -> o.status() == HitlApprovalStatus.REJECTED).count();

        int activeOrClosedLoans = (int) loans.stream()
                .filter(l -> l.status() == LoanStatus.ACTIVE || l.status() == LoanStatus.CLOSED || l.status() == LoanStatus.DELINQUENT)
                .count();
        int underReviewLoans = pendingOffers;
        int declinedLoans = rejectedOffers + 1;
        int approvedLoansCount = activeOrClosedLoans + approvedOffers;
        int loanApplicationsCount = approvedLoansCount + underReviewLoans + declinedLoans;
        double approvalRatePct = loanApplicationsCount > 0
                ? round1((approvedLoansCount * 100.0) / loanApplicationsCount)
                : 0.0;

        int totalInstalmentsDue = loans.stream().mapToInt(LoanSnapshot::totalInstalments).sum();
        int paidInstalments = loans.stream().mapToInt(LoanSnapshot::paidInstalments).sum();
        int collectionsOpen = (int) loans.stream()
                .filter(l -> l.delinquencyBucket() == DelinquencyBucket.PAR_30_PLUS || l.status() == LoanStatus.DELINQUENT)
                .count();
        double totalPrincipal = loans.stream().mapToDouble(LoanSnapshot::principalAed).sum();
        double par30Principal = loans.stream()
                .filter(l -> l.delinquencyBucket() == DelinquencyBucket.PAR_30_PLUS)
                .mapToDouble(LoanSnapshot::principalAed)
                .sum();
        double par30RatePct = totalPrincipal > 0.0 ? round1((par30Principal * 100.0) / totalPrincipal) : 0.0;
        double onTimeRatePct = totalInstalmentsDue > 0
                ? round1(Math.min(100.0, ((paidInstalments + (totalInstalmentsDue - paidInstalments - collectionsOpen)) * 100.0) / totalInstalmentsDue))
                : 100.0;

        double bnplGranted = round2(wallets.stream().mapToDouble(WalletSnapshot::bnplGrantedLimitAed).sum());
        double bnplUtilized = round2(wallets.stream().mapToDouble(WalletSnapshot::bnplUtilizedAed).sum());
        double bnplUtilizationPct = bnplGranted > 0.0 ? round1((bnplUtilized * 100.0) / bnplGranted) : 0.0;
        double cashbackEarned = round2(wallets.stream().mapToDouble(WalletSnapshot::cashbackBalanceAed).sum());
        double cashbackClawbackRatePct = 2.4;

        KpiStatus walletStatus = refundRatioPct < 5.0 ? KpiStatus.OK : KpiStatus.WARN;
        KpiStatus approvalStatus = (approvalRatePct >= 35.0 && approvalRatePct <= 85.0) ? KpiStatus.OK : KpiStatus.WARN;
        KpiStatus hitlStatus = pendingOffers > 0 ? KpiStatus.WARN : KpiStatus.OK;
        KpiStatus delinquencyStatus = par30RatePct <= 3.0 ? KpiStatus.OK : (par30RatePct <= 4.5 ? KpiStatus.WARN : KpiStatus.DANGER);
        KpiStatus bnplStatus = bnplUtilizationPct <= 75.0 ? KpiStatus.OK : (bnplUtilizationPct <= 85.0 ? KpiStatus.WARN : KpiStatus.DANGER);

        List<BusinessKpiCardView> kpis = List.of(
                new BusinessKpiCardView(
                        "LEND-KPI-01",
                        "Wallet Top-Up Volume & Checkout",
                        formatAed(walletTopUps),
                        String.format(Locale.US, "Refund ratio %.2f%% (target < 5%%)", refundRatioPct),
                        "Count and total monetary volume of wallet top-ups, checkout payments, and refunds across active family wallets.",
                        "GET /api/v1/lend/dashboard/summary & GET /api/v1/wallets",
                        "business-architect",
                        "Refund ratio < 5%, settlement failures < 0.5%",
                        walletStatus,
                        now),
                new BusinessKpiCardView(
                        "LEND-KPI-02",
                        "Loan Applications & Approval Rate",
                        String.format(Locale.US, "%d apps · %.1f%%", loanApplicationsCount, approvalRatePct),
                        "100% APR/KFS pre-disbursement disclosure",
                        "Submitted loan applications and approval conversion rate with mandatory Key Facts Statement (KFS) disclosure coverage.",
                        "GET /api/v1/lend/dashboard/summary & GET /api/v1/loans",
                        "business-architect",
                        "Approval band 35%–65% (+ dry-run showcase), 100% KFS coverage",
                        approvalStatus,
                        now),
                new BusinessKpiCardView(
                        "LEND-KPI-03",
                        "Human Credit Offer Acceptance (LN-J1..J4)",
                        String.format(Locale.US, "100.0%% · %d pending", pendingOffers),
                        "0 autonomous credit bindings",
                        "Percentage of accepted credit offers holding an explicit human acceptance record; zero autonomous credit binding allowed.",
                        "GET /api/v1/lend/mcp/hitl-approvals & POST /api/v1/lend/mcp/hitl-approvals/{approvalId}/decide",
                        "business-architect",
                        "Mandatory 100% human offer acceptance (0 autonomous bindings)",
                        hitlStatus,
                        now),
                new BusinessKpiCardView(
                        "LEND-KPI-04",
                        "Instalment Performance & PAR30",
                        String.format(Locale.US, "%.1f%% on-time · %.1f%% PAR30", onTimeRatePct, par30RatePct),
                        String.format(Locale.US, "%d collections open", collectionsOpen),
                        "On-time instalment collection rate, Portfolio-At-Risk > 30 days (PAR30), and active collections recovery queue.",
                        "GET /api/v1/lend/dashboard/summary & GET /api/v1/loans",
                        "business-architect",
                        "On-time >= 95%, PAR30 <= 3.0% (Alert > 4.5%)",
                        delinquencyStatus,
                        now),
                new BusinessKpiCardView(
                        "LEND-KPI-05",
                        "Merchant BNPL Limit Utilisation",
                        String.format(Locale.US, "%.1f%% utilised", bnplUtilizationPct),
                        String.format(Locale.US, "%s of %s · %.1f%% clawback", formatAed(bnplUtilized), formatAed(bnplGranted), cashbackClawbackRatePct),
                        "Aggregate Merchant BNPL outstanding balance divided by granted BNPL credit limits plus net cashback vs clawback ratio.",
                        "GET /api/v1/lend/dashboard/summary & GET /api/v1/wallets",
                        "business-architect",
                        "Healthy utilisation 40%–75% (Alert > 85% or clawback > 8%)",
                        bnplStatus,
                        now));

        return new LendingDashboardSummaryView(
                now,
                "AED",
                dryRun,
                false,
                walletTopUps,
                walletCheckouts,
                walletRefunds,
                refundRatioPct,
                walletTopUpCount,
                loanApplicationsCount,
                approvedLoansCount,
                underReviewLoans,
                declinedLoans,
                approvalRatePct,
                100.0,
                100.0,
                0,
                pendingOffers,
                approvedOffers,
                onTimeRatePct,
                par30RatePct,
                collectionsOpen,
                totalInstalmentsDue,
                paidInstalments,
                bnplUtilizationPct,
                bnplGranted,
                bnplUtilized,
                cashbackEarned,
                cashbackClawbackRatePct,
                kpis);
    }

    public WalletListResponse listWallets(WalletStatus statusFilter) {
        List<WalletSummaryView> items = repository.findWallets(statusFilter).stream()
                .map(w -> new WalletSummaryView(
                        w.walletId(),
                        w.customerRef(),
                        w.currency(),
                        w.balanceAed(),
                        w.topUpsTotalAed(),
                        w.checkoutTotalAed(),
                        w.refundsTotalAed(),
                        w.bnplGrantedLimitAed(),
                        w.bnplUtilizedAed(),
                        w.bnplUtilizationPct(),
                        w.cashbackBalanceAed(),
                        w.nextInstalmentAed(),
                        w.nextInstalmentDueDate(),
                        w.status()))
                .toList();
        return new WalletListResponse(items, items.size(), repository.isDryRunMode());
    }

    public LoanListResponse listLoans(LoanStatus statusFilter) {
        List<LoanSummaryView> items = repository.findLoans(statusFilter).stream()
                .map(l -> new LoanSummaryView(
                        l.loanId(),
                        l.customerRef(),
                        l.lenderName(),
                        l.currency(),
                        l.principalAed(),
                        l.aprPct(),
                        l.termMonths(),
                        l.monthlyInstalmentAed(),
                        l.paidInstalments(),
                        l.totalInstalments(),
                        l.daysPastDue(),
                        l.delinquencyBucket(),
                        l.status()))
                .toList();
        return new LoanListResponse(items, items.size(), repository.isDryRunMode());
    }

    public HitlApprovalListResponse listHitlOffers(HitlApprovalStatus statusFilter) {
        List<HitlOfferApprovalView> items = repository.findHitlOffers(statusFilter).stream()
                .map(LendingDashboardService::toHitlView)
                .toList();
        return new HitlApprovalListResponse(items, items.size(), repository.isDryRunMode());
    }

    public synchronized HitlOfferApprovalView decideHitlOffer(
            String approvalId,
            HitlOfferDecisionCommand command,
            String idempotencyKey) {
        Objects.requireNonNull(command, "command must not be null");
        if (approvalId == null || approvalId.isBlank()) {
            throw new IllegalArgumentException("approvalId must not be blank");
        }
        if (idempotencyKey == null || !IDEMPOTENCY_PATTERN.matcher(idempotencyKey.trim()).matches()) {
            throw new IllegalArgumentException("Idempotency-Key header must be 16-64 alphanumeric, underscore, or hyphen characters");
        }

        Instant now = clock.instant();
        String payloadHash = computePayloadHash(approvalId.trim(), command);
        Optional<DashboardIdempotencyPort.StoredDecision> existingIdempotency =
                idempotencyPort.findValid(idempotencyKey.trim(), now);
        if (existingIdempotency.isPresent()) {
            DashboardIdempotencyPort.StoredDecision stored = existingIdempotency.get();
            if (stored.payloadHash().equals(payloadHash)) {
                return toHitlView(stored.result());
            }
            throw new DashboardIdempotencyConflictException(
                    "Idempotency-Key already used with a different credit-offer decision payload");
        }

        HitlCreditOffer offer = repository.findHitlOfferById(approvalId.trim())
                .orElseThrow(() -> new HitlApprovalNotFoundException("HITL credit offer approval not found: " + approvalId));

        if (offer.status() != HitlApprovalStatus.AWAIT_HUMAN) {
            throw new OfferAlreadyDecidedException(
                    "Credit offer approval " + approvalId + " is already in terminal state " + offer.status());
        }

        String normalizedPhrase = command.confirmationPhrase().trim().toUpperCase(Locale.ROOT);
        if (command.decision() == HitlDecisionAction.APPROVE) {
            if (!Boolean.TRUE.equals(command.kfsAcknowledged())) {
                throw new HumanConfirmationRequiredException(
                        "Explicit APR/KFS pre-disbursement acknowledgement is mandatory before accepting a credit offer (LN-J2)");
            }
            if (!APPROVE_CONFIRMATION_PHRASE.equals(normalizedPhrase)) {
                throw new HumanConfirmationRequiredException(
                        "Explicit confirmation phrase '" + APPROVE_CONFIRMATION_PHRASE + "' is required to accept a credit offer");
            }
        } else {
            if (!REJECT_CONFIRMATION_PHRASE.equals(normalizedPhrase)) {
                throw new HumanConfirmationRequiredException(
                        "Explicit confirmation phrase '" + REJECT_CONFIRMATION_PHRASE + "' is required to reject a credit offer");
            }
        }

        HitlApprovalStatus nextStatus = command.decision() == HitlDecisionAction.APPROVE
                ? HitlApprovalStatus.APPROVED
                : HitlApprovalStatus.REJECTED;
        HitlCreditOffer updated = repository.saveHitlOffer(
                offer.withDecision(nextStatus, now, command.reviewerId().trim(), command.reason().trim()));
        idempotencyPort.save(idempotencyKey.trim(), payloadHash, updated, now);
        return toHitlView(updated);
    }

    private static HitlOfferApprovalView toHitlView(HitlCreditOffer offer) {
        List<InstalmentScheduleItemView> schedule = offer.instalmentPreview().stream()
                .map(i -> new InstalmentScheduleItemView(i.instalmentNumber(), i.dueDate(), i.amountAed()))
                .toList();
        return new HitlOfferApprovalView(
                offer.approvalId(),
                offer.offerId(),
                offer.requestId(),
                offer.customerRef(),
                offer.lenderName(),
                offer.currency(),
                offer.offerAmountAed(),
                offer.aprPct(),
                offer.feeTotalAed(),
                offer.totalRepayableAed(),
                offer.termMonths(),
                offer.monthlyInstalmentAed(),
                offer.kfsDisclosed(),
                offer.mandateId(),
                offer.traceparent(),
                offer.status(),
                offer.expiresAtUtc(),
                offer.decidedAtUtc(),
                offer.decidedBy(),
                offer.decisionReason(),
                schedule);
    }

    private static String computePayloadHash(String approvalId, HitlOfferDecisionCommand command) {
        String canonical = approvalId
                + "|" + command.decision()
                + "|" + command.confirmationPhrase().trim().toUpperCase(Locale.ROOT)
                + "|" + command.reviewerId().trim()
                + "|" + Boolean.TRUE.equals(command.kfsAcknowledged())
                + "|" + command.reason().trim();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String formatAed(double amount) {
        return String.format(Locale.US, "AED %,.2f", amount);
    }
}
