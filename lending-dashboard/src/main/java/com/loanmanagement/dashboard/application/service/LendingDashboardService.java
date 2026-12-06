package com.loanmanagement.dashboard.application.service;

import com.loanmanagement.dashboard.application.command.HitlOfferDecisionCommand;
import com.loanmanagement.dashboard.application.exception.DashboardIdempotencyConflictException;
import com.loanmanagement.dashboard.application.exception.HitlApprovalNotFoundException;
import com.loanmanagement.dashboard.application.exception.HumanConfirmationRequiredException;
import com.loanmanagement.dashboard.application.exception.OfferAlreadyDecidedException;
import com.loanmanagement.dashboard.application.exception.ReviewerPrincipalMismatchException;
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
import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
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
import com.loanmanagement.dashboard.domain.port.DashboardOutboxPort;
import com.loanmanagement.dashboard.domain.port.LendingDashboardRepository;
import org.springframework.transaction.annotation.Transactional;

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
import java.util.UUID;
import java.util.regex.Pattern;

public class LendingDashboardService {

    public static final String APPROVE_CONFIRMATION_PHRASE = "ACCEPT OFFER";
    public static final String REJECT_CONFIRMATION_PHRASE = "REJECT OFFER";
    public static final String EVENT_SOURCE = "urn:copur:lend:lending-dashboard";
    public static final String EVT_HITL_APPROVED = "evt.lend.hitl.offer.approved.v1";
    public static final String EVT_HITL_REJECTED = "evt.lend.hitl.offer.rejected.v1";
    public static final String EVT_HITL_DENIED = "evt.lend.hitl.offer.denied.v1";

    private static final Pattern IDEMPOTENCY_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{16,64}$");
    private static final Pattern TRACEPARENT_PATTERN =
            Pattern.compile("^00-(?!0{32})[0-9a-f]{32}-(?!0{16})[0-9a-f]{16}-[0-9a-f]{2}$");

    private final LendingDashboardRepository repository;
    private final DashboardIdempotencyPort idempotencyPort;
    private final DashboardOutboxPort outboxPort;
    private final Clock clock;

    public LendingDashboardService(
            LendingDashboardRepository repository,
            DashboardIdempotencyPort idempotencyPort,
            DashboardOutboxPort outboxPort,
            Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.idempotencyPort = Objects.requireNonNull(idempotencyPort, "idempotencyPort must not be null");
        this.outboxPort = Objects.requireNonNull(outboxPort, "outboxPort must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public LendingMetricsView getOperationalMetrics(AuthenticatedCaller caller) {
        Objects.requireNonNull(caller, "caller must not be null");
        OperationalMetricsSnapshot m = repository.loadOperationalMetrics(caller.tenantId());
        int liveOutboxDepth = outboxPort.countPending(caller.tenantId());
        int liveDeadLetterCount = outboxPort.countDeadLettered(caller.tenantId());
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
                liveOutboxDepth,
                liveDeadLetterCount,
                new JobOutcomesView(m.completedJobsCount(), m.failedJobsCount(), m.dryRunJobsCount()),
                m.measuredAtUtc());
    }

    public LendingDashboardSummaryView getDashboardSummary(AuthenticatedCaller caller) {
        Objects.requireNonNull(caller, "caller must not be null");
        Instant now = clock.instant();
        boolean dryRun = repository.isDryRunMode();
        List<WalletSnapshot> wallets = repository.findWallets(caller.tenantId(), null);
        List<LoanSnapshot> loans = repository.findLoans(caller.tenantId(), null);
        List<HitlCreditOffer> offers = repository.findHitlOffers(caller.tenantId(), null);

        // LEND-KPI-01: Wallet Top-Up Volume & Checkout Throughput (computed strictly from WalletSnapshot records)
        double walletTopUps = round2(wallets.stream().mapToDouble(WalletSnapshot::topUpsTotalAed).sum());
        double walletCheckouts = round2(wallets.stream().mapToDouble(WalletSnapshot::checkoutTotalAed).sum());
        double walletRefunds = round2(wallets.stream().mapToDouble(WalletSnapshot::refundsTotalAed).sum());
        double refundRatioPct = walletCheckouts > 0.0 ? round2((walletRefunds * 100.0) / walletCheckouts) : 0.0;
        int walletTopUpCount = wallets.stream().mapToInt(WalletSnapshot::topUpCount).sum();

        // LEND-KPI-02 & LEND-KPI-03: Loan Applications, Approval Rate, KFS Disclosure & HITL Compliance
        int approvedOffers = (int) offers.stream().filter(o -> o.status() == HitlApprovalStatus.APPROVED).count();
        int pendingOffers = (int) offers.stream().filter(o -> o.status() == HitlApprovalStatus.AWAIT_HUMAN).count();
        int rejectedOffers = (int) offers.stream().filter(o -> o.status() == HitlApprovalStatus.REJECTED).count();
        int kfsDisclosedOffers = (int) offers.stream().filter(HitlCreditOffer::kfsDisclosed).count();
        double kfsDisclosureCoveragePct = offers.isEmpty()
                ? 100.0
                : round1((kfsDisclosedOffers * 100.0) / offers.size());

        int autonomousBindingsCount = (int) offers.stream()
                .filter(o -> o.status() == HitlApprovalStatus.APPROVED && o.autonomousBinding())
                .count();
        double humanOfferAcceptanceCompliancePct = approvedOffers == 0
                ? 100.0
                : round1(((approvedOffers - autonomousBindingsCount) * 100.0) / approvedOffers);

        int fundedLoansCount = (int) loans.stream()
                .filter(l -> l.status() == LoanStatus.ACTIVE
                        || l.status() == LoanStatus.DISBURSED
                        || l.status() == LoanStatus.CLOSED
                        || l.status() == LoanStatus.FULLY_PAID
                        || l.status() == LoanStatus.DELINQUENT)
                .count();
        int declinedLoanRecords = (int) loans.stream()
                .filter(l -> l.status() == LoanStatus.DECLINED)
                .count();
        int underReviewLoans = pendingOffers;
        int declinedLoans = declinedLoanRecords + rejectedOffers;
        int approvedLoansCount = fundedLoansCount + approvedOffers;
        int loanApplicationsCount = approvedLoansCount + underReviewLoans + declinedLoans;
        double approvalRatePct = loanApplicationsCount > 0
                ? round1((approvedLoansCount * 100.0) / loanApplicationsCount)
                : 0.0;

        // LEND-KPI-04: Instalment Performance & Delinquency (PAR30) computed directly from due vs on-time instalments
        int dueInstalmentsCount = loans.stream().mapToInt(LoanSnapshot::dueInstalments).sum();
        int paidOnTimeCount = loans.stream().mapToInt(LoanSnapshot::onTimeInstalments).sum();
        double onTimeRatePct = dueInstalmentsCount > 0
                ? round1((paidOnTimeCount * 100.0) / dueInstalmentsCount)
                : 100.0;

        int collectionsOpen = (int) loans.stream()
                .filter(l -> l.delinquencyBucket() == DelinquencyBucket.PAR_30_PLUS || l.status() == LoanStatus.DELINQUENT)
                .count();
        double totalPortfolioPrincipal = loans.stream()
                .filter(l -> l.status() != LoanStatus.DECLINED)
                .mapToDouble(LoanSnapshot::principalAed)
                .sum();
        double par30Principal = loans.stream()
                .filter(l -> l.delinquencyBucket() == DelinquencyBucket.PAR_30_PLUS)
                .mapToDouble(LoanSnapshot::principalAed)
                .sum();
        double par30RatePct = totalPortfolioPrincipal > 0.0
                ? round1((par30Principal * 100.0) / totalPortfolioPrincipal)
                : 0.0;

        // LEND-KPI-05: Merchant BNPL Limit Utilisation & Cashback Clawback
        double bnplGranted = round2(wallets.stream().mapToDouble(WalletSnapshot::bnplGrantedLimitAed).sum());
        double bnplUtilized = round2(wallets.stream().mapToDouble(WalletSnapshot::bnplUtilizedAed).sum());
        double bnplUtilizationPct = bnplGranted > 0.0 ? round1((bnplUtilized * 100.0) / bnplGranted) : 0.0;
        double cashbackEarned = round2(wallets.stream().mapToDouble(WalletSnapshot::cashbackBalanceAed).sum());
        double cashbackClawedBack = round2(wallets.stream().mapToDouble(WalletSnapshot::cashbackClawedBackAed).sum());
        double cashbackClawbackRatePct = cashbackEarned > 0.0
                ? round1((cashbackClawedBack * 100.0) / cashbackEarned)
                : 0.0;

        KpiStatus walletStatus = refundRatioPct < 5.0 ? KpiStatus.OK : KpiStatus.WARN;
        KpiStatus approvalStatus = (approvalRatePct >= 35.0 && approvalRatePct <= 85.0 && kfsDisclosureCoveragePct == 100.0)
                ? KpiStatus.OK
                : KpiStatus.WARN;
        KpiStatus hitlStatus = autonomousBindingsCount > 0
                ? KpiStatus.DANGER
                : (pendingOffers > 0 ? KpiStatus.WARN : KpiStatus.OK);
        KpiStatus delinquencyStatus = par30RatePct <= 3.0 ? KpiStatus.OK : (par30RatePct <= 4.5 ? KpiStatus.WARN : KpiStatus.DANGER);
        KpiStatus bnplStatus = bnplUtilizationPct <= 75.0 && cashbackClawbackRatePct <= 8.0
                ? KpiStatus.OK
                : (bnplUtilizationPct <= 85.0 ? KpiStatus.WARN : KpiStatus.DANGER);

        List<BusinessKpiCardView> kpis = List.of(
                new BusinessKpiCardView(
                        "LEND-KPI-01",
                        "Wallet Top-Up Volume & Checkout",
                        formatAed(walletTopUps),
                        String.format(Locale.US, "%d top-ups · Refund ratio %.2f%% (target < 5%%)", walletTopUpCount, refundRatioPct),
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
                        String.format(Locale.US, "%.1f%% APR/KFS pre-disbursement disclosure", kfsDisclosureCoveragePct),
                        "Submitted loan applications and approval conversion rate with mandatory Key Facts Statement (KFS) disclosure coverage.",
                        "GET /api/v1/lend/dashboard/summary & GET /api/v1/loans",
                        "business-architect",
                        "Approval band 35%–65% (+ dry-run showcase), 100% KFS coverage",
                        approvalStatus,
                        now),
                new BusinessKpiCardView(
                        "LEND-KPI-03",
                        "Human Credit Offer Acceptance (LN-J1..J4)",
                        String.format(Locale.US, "%.1f%% · %d pending", humanOfferAcceptanceCompliancePct, pendingOffers),
                        String.format(Locale.US, "%d autonomous credit bindings", autonomousBindingsCount),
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
                        String.format(Locale.US, "%d/%d due on-time · %d collections open", paidOnTimeCount, dueInstalmentsCount, collectionsOpen),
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
                kfsDisclosureCoveragePct,
                humanOfferAcceptanceCompliancePct,
                autonomousBindingsCount,
                pendingOffers,
                approvedOffers,
                onTimeRatePct,
                par30RatePct,
                collectionsOpen,
                dueInstalmentsCount,
                paidOnTimeCount,
                bnplUtilizationPct,
                bnplGranted,
                bnplUtilized,
                cashbackEarned,
                cashbackClawbackRatePct,
                kpis);
    }

    public WalletListResponse listWallets(AuthenticatedCaller caller, WalletStatus statusFilter) {
        Objects.requireNonNull(caller, "caller must not be null");
        List<WalletSummaryView> items = repository.findWallets(caller.tenantId(), statusFilter).stream()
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

    public LoanListResponse listLoans(AuthenticatedCaller caller, LoanStatus statusFilter) {
        return listLoans(caller, statusFilter, null);
    }

    public LoanListResponse listLoans(AuthenticatedCaller caller, LoanStatus statusFilter, String customerRef) {
        Objects.requireNonNull(caller, "caller must not be null");
        List<LoanSummaryView> items = repository.findLoans(caller.tenantId(), statusFilter, customerRef).stream()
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

    public HitlApprovalListResponse listHitlOffers(AuthenticatedCaller caller, HitlApprovalStatus statusFilter) {
        Objects.requireNonNull(caller, "caller must not be null");
        List<HitlOfferApprovalView> items = repository.findHitlOffers(caller.tenantId(), statusFilter).stream()
                .map(LendingDashboardService::toHitlView)
                .toList();
        return new HitlApprovalListResponse(items, items.size(), repository.isDryRunMode());
    }

    @Transactional(noRollbackFor = {
            HitlApprovalNotFoundException.class,
            OfferAlreadyDecidedException.class,
            HumanConfirmationRequiredException.class,
            ReviewerPrincipalMismatchException.class,
            DashboardIdempotencyConflictException.class
    })
    public synchronized HitlOfferApprovalView decideHitlOffer(
            String approvalId,
            HitlOfferDecisionCommand command,
            String idempotencyKey,
            String traceparent,
            AuthenticatedCaller caller) {
        Objects.requireNonNull(command, "command must not be null");
        Objects.requireNonNull(caller, "caller must not be null");
        if (approvalId == null || approvalId.isBlank()) {
            throw new IllegalArgumentException("approvalId must not be blank");
        }
        if (idempotencyKey == null || !IDEMPOTENCY_PATTERN.matcher(idempotencyKey.trim()).matches()) {
            throw new IllegalArgumentException("Idempotency-Key header must be 16-64 alphanumeric, underscore, or hyphen characters");
        }
        if (traceparent == null || !TRACEPARENT_PATTERN.matcher(traceparent.trim()).matches()) {
            throw new IllegalArgumentException("Valid non-zero W3C traceparent header is required");
        }

        Instant now = clock.instant();
        String trimmedApprovalId = approvalId.trim();
        String trimmedKey = idempotencyKey.trim();
        String trimmedTraceparent = traceparent.trim();

        // Scope idempotency key strictly to (tenant, verified principal, approvalId, idempotencyKey)
        String scopedKey = encodeLengthPrefixed(
                caller.tenantId(), caller.subject(), trimmedApprovalId, trimmedKey);
        String payloadHash = computePayloadHash(caller.tenantId(), caller.subject(), trimmedApprovalId, command);

        Optional<DashboardIdempotencyPort.StoredDecision> existingIdempotency =
                idempotencyPort.findValid(scopedKey, now);
        if (existingIdempotency.isPresent()) {
            DashboardIdempotencyPort.StoredDecision stored = existingIdempotency.get();
            if (!stored.payloadHash().equals(payloadHash)) {
                throw new DashboardIdempotencyConflictException(
                        "Idempotency-Key already used with a different credit-offer decision payload");
            }
            if (stored.isSuccess()) {
                return toHitlView(stored.result());
            }
            rethrowStoredFailure(stored);
        }

        // Bind reviewer identity strictly to the verified FAPI2 principal; reject spoofed reviewerId
        if (!caller.subject().equals(command.reviewerId().trim())) {
            String detail = "Request reviewerId does not match authenticated FAPI2 principal";
            recordDenialBeforeThrow(
                    scopedKey, payloadHash, trimmedApprovalId, trimmedTraceparent, caller, now,
                    403, "REVIEWER_PRINCIPAL_MISMATCH", detail);
            throw new ReviewerPrincipalMismatchException(detail);
        }

        Optional<HitlCreditOffer> offerOpt = repository.findHitlOfferById(caller.tenantId(), trimmedApprovalId);
        if (offerOpt.isEmpty()) {
            String detail = "HITL credit offer approval not found: " + trimmedApprovalId;
            recordDenialBeforeThrow(
                    scopedKey, payloadHash, trimmedApprovalId, trimmedTraceparent, caller, now,
                    404, "HITL_APPROVAL_NOT_FOUND", detail);
            throw new HitlApprovalNotFoundException(detail);
        }

        HitlCreditOffer offer = offerOpt.get();
        if (offer.status() != HitlApprovalStatus.AWAIT_HUMAN) {
            String detail = "Credit offer approval " + trimmedApprovalId + " is already in terminal state " + offer.status();
            recordDenialBeforeThrow(
                    scopedKey, payloadHash, trimmedApprovalId, trimmedTraceparent, caller, now,
                    409, "OFFER_ALREADY_DECIDED", detail);
            throw new OfferAlreadyDecidedException(detail);
        }

        String normalizedPhrase = command.confirmationPhrase().trim().toUpperCase(Locale.ROOT);
        if (command.decision() == HitlDecisionAction.APPROVE) {
            if (!Boolean.TRUE.equals(command.kfsAcknowledged())) {
                String detail = "Explicit APR/KFS pre-disbursement acknowledgement is mandatory before accepting a credit offer (LN-J2)";
                recordDenialBeforeThrow(
                        scopedKey, payloadHash, trimmedApprovalId, trimmedTraceparent, caller, now,
                        422, "HUMAN_CONFIRMATION_REQUIRED", detail);
                throw new HumanConfirmationRequiredException(detail);
            }
            if (!APPROVE_CONFIRMATION_PHRASE.equals(normalizedPhrase)) {
                String detail = "Explicit confirmation phrase '" + APPROVE_CONFIRMATION_PHRASE + "' is required to accept a credit offer";
                recordDenialBeforeThrow(
                        scopedKey, payloadHash, trimmedApprovalId, trimmedTraceparent, caller, now,
                        422, "HUMAN_CONFIRMATION_REQUIRED", detail);
                throw new HumanConfirmationRequiredException(detail);
            }
        } else {
            if (!REJECT_CONFIRMATION_PHRASE.equals(normalizedPhrase)) {
                String detail = "Explicit confirmation phrase '" + REJECT_CONFIRMATION_PHRASE + "' is required to reject a credit offer";
                recordDenialBeforeThrow(
                        scopedKey, payloadHash, trimmedApprovalId, trimmedTraceparent, caller, now,
                        422, "HUMAN_CONFIRMATION_REQUIRED", detail);
                throw new HumanConfirmationRequiredException(detail);
            }
        }

        HitlApprovalStatus nextStatus = command.decision() == HitlDecisionAction.APPROVE
                ? HitlApprovalStatus.APPROVED
                : HitlApprovalStatus.REJECTED;
        HitlCreditOffer updated = repository.saveHitlOffer(
                offer.withDecision(nextStatus, now, caller.subject(), command.reason().trim(), trimmedTraceparent));

        String eventType = nextStatus == HitlApprovalStatus.APPROVED ? EVT_HITL_APPROVED : EVT_HITL_REJECTED;
        String eventPayload = String.format(
                Locale.US,
                "{\"approvalId\":\"%s\",\"offerId\":\"%s\",\"status\":\"%s\",\"decidedBy\":\"%s\",\"tenantId\":\"%s\"}",
                escapeJson(updated.approvalId()),
                escapeJson(updated.offerId()),
                updated.status().name(),
                escapeJson(caller.subject()),
                escapeJson(caller.tenantId()));
        outboxPort.publish(new DashboardOutboxPort.OutboxRecord(
                UUID.randomUUID().toString(),
                eventType,
                EVENT_SOURCE,
                now,
                trimmedTraceparent,
                caller.tenantId(),
                updated.approvalId(),
                eventPayload,
                false));

        idempotencyPort.saveSuccess(scopedKey, payloadHash, updated, now);
        return toHitlView(updated);
    }

    private void recordDenialBeforeThrow(
            String scopedKey,
            String payloadHash,
            String approvalId,
            String traceparent,
            AuthenticatedCaller caller,
            Instant now,
            int httpStatus,
            String errorCode,
            String detail) {
        String payload = String.format(
                Locale.US,
                "{\"approvalId\":\"%s\",\"principal\":\"%s\",\"tenantId\":\"%s\",\"httpStatus\":%d,\"code\":\"%s\"}",
                escapeJson(approvalId),
                escapeJson(caller.subject()),
                escapeJson(caller.tenantId()),
                httpStatus,
                escapeJson(errorCode));
        outboxPort.publish(new DashboardOutboxPort.OutboxRecord(
                UUID.randomUUID().toString(),
                EVT_HITL_DENIED,
                EVENT_SOURCE,
                now,
                traceparent,
                caller.tenantId(),
                approvalId,
                payload,
                false));
        idempotencyPort.saveFailure(scopedKey, payloadHash, httpStatus, errorCode, detail, now);
    }

    private static void rethrowStoredFailure(DashboardIdempotencyPort.StoredDecision stored) {
        switch (stored.httpStatus()) {
            case 403 -> throw new ReviewerPrincipalMismatchException(stored.errorDetail());
            case 404 -> throw new HitlApprovalNotFoundException(stored.errorDetail());
            case 409 -> throw new OfferAlreadyDecidedException(stored.errorDetail());
            case 422 -> throw new HumanConfirmationRequiredException(stored.errorDetail());
            default -> throw new IllegalStateException("Unexpected stored failure status: " + stored.httpStatus());
        }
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

    private static String computePayloadHash(
            String tenantId,
            String principal,
            String approvalId,
            HitlOfferDecisionCommand command) {
        String canonical = encodeLengthPrefixed(
                tenantId,
                principal,
                approvalId,
                command.decision().name(),
                command.confirmationPhrase().trim().toUpperCase(Locale.ROOT),
                command.reviewerId().trim(),
                String.valueOf(Boolean.TRUE.equals(command.kfsAcknowledged())),
                command.reason().trim());
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /**
     * Length-prefixed canonical encoding preventing delimiter collision attacks (e.g. embedded '|').
     */
    public static String encodeLengthPrefixed(String... fields) {
        StringBuilder sb = new StringBuilder();
        for (String field : fields) {
            String safe = field == null ? "" : field;
            byte[] utf8 = safe.getBytes(StandardCharsets.UTF_8);
            sb.append(utf8.length).append(':').append(safe).append(';');
        }
        return sb.toString();
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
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
