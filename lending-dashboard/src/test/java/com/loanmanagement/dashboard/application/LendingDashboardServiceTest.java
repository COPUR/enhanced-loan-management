package com.loanmanagement.dashboard.application;

import com.loanmanagement.dashboard.application.command.HitlOfferDecisionCommand;
import com.loanmanagement.dashboard.application.exception.DashboardIdempotencyConflictException;
import com.loanmanagement.dashboard.application.exception.HitlApprovalNotFoundException;
import com.loanmanagement.dashboard.application.exception.HumanConfirmationRequiredException;
import com.loanmanagement.dashboard.application.exception.OfferAlreadyDecidedException;
import com.loanmanagement.dashboard.application.exception.ReviewerPrincipalMismatchException;
import com.loanmanagement.dashboard.application.service.LendingDashboardService;
import com.loanmanagement.dashboard.application.view.HitlApprovalListResponse;
import com.loanmanagement.dashboard.application.view.HitlOfferApprovalView;
import com.loanmanagement.dashboard.application.view.LendingDashboardSummaryView;
import com.loanmanagement.dashboard.application.view.LendingMetricsView;
import com.loanmanagement.dashboard.application.view.LoanListResponse;
import com.loanmanagement.dashboard.application.view.WalletListResponse;
import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import com.loanmanagement.dashboard.domain.model.EnvironmentMode;
import com.loanmanagement.dashboard.domain.model.HealthStatus;
import com.loanmanagement.dashboard.domain.model.HitlApprovalStatus;
import com.loanmanagement.dashboard.domain.model.HitlDecisionAction;
import com.loanmanagement.dashboard.domain.model.InstalmentScheduleItem;
import com.loanmanagement.dashboard.domain.model.LoanStatus;
import com.loanmanagement.dashboard.domain.model.WalletSnapshot;
import com.loanmanagement.dashboard.domain.model.WalletStatus;
import com.loanmanagement.dashboard.domain.port.DashboardOutboxPort;
import com.loanmanagement.dashboard.infrastructure.adapter.outbox.InMemoryDashboardOutboxAdapter;
import com.loanmanagement.dashboard.infrastructure.adapter.persistence.InMemoryDashboardIdempotencyStore;
import com.loanmanagement.dashboard.infrastructure.adapter.persistence.SeededDryRunLendingDashboardRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LendingDashboardServiceTest {

    private static final Instant START_NOW = Instant.parse("2026-12-05T08:00:00Z");
    private static final String REQ_TRACEPARENT = "00-aaabbbcccdddeeefff00112233445566-1122334455667788-01";
    private static final AuthenticatedCaller CALLER =
            new AuthenticatedCaller("borrower-cust_77", AuthenticatedCaller.DEFAULT_TENANT);
    private static final AuthenticatedCaller OTHER_TENANT_CALLER =
            new AuthenticatedCaller("ext-user-01", "tenant-other-isolated");

    private MutableClock clock;
    private InMemoryDashboardOutboxAdapter outbox;
    private LendingDashboardService service;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(START_NOW);
        SeededDryRunLendingDashboardRepository repo = new SeededDryRunLendingDashboardRepository(clock);
        InMemoryDashboardIdempotencyStore idempotencyStore = new InMemoryDashboardIdempotencyStore();
        outbox = new InMemoryDashboardOutboxAdapter();
        service = new LendingDashboardService(repo, idempotencyStore, outbox, clock);
    }

    @Test
    void returnsOperationalMetricsWithLiveOutboxDepthAndDeadLetterCount() {
        LendingMetricsView metrics = service.getOperationalMetrics(CALLER);

        assertThat(metrics.serviceName()).isEqualTo("svc-ln-enhanced-loan-management");
        assertThat(metrics.environmentMode()).isEqualTo(EnvironmentMode.DRY_RUN);
        assertThat(metrics.dryRun()).isTrue();
        assertThat(metrics.status()).isEqualTo(HealthStatus.HEALTHY);
        assertThat(metrics.availabilityPct()).isGreaterThanOrEqualTo(99.9);
        assertThat(metrics.outboxDepth()).isEqualTo(2);
        assertThat(metrics.deadLetterCount()).isEqualTo(0);
        assertThat(metrics.jobOutcomes().completedCount()).isGreaterThan(0);
    }

    @Test
    void computesAllFiveBusinessKpisDirectlyFromDomainRecordsWithoutMagicConstants() {
        LendingDashboardSummaryView summary = service.getDashboardSummary(CALLER);

        assertThat(summary.dryRun()).isTrue();
        assertThat(summary.externalPublishingEnabled()).isFalse();
        assertThat(summary.walletTopUpsTotalAed()).isEqualTo(428500.0);
        assertThat(summary.walletTopUpCount()).isEqualTo(312); // 132 + 114 + 66
        assertThat(summary.dueInstalmentsCount()).isEqualTo(45); // 6+9+12+3+11+4
        assertThat(summary.paidOnTimeCount()).isEqualTo(43); // 6+9+12+2+10+4
        assertThat(summary.instalmentOnTimeRatePct()).isEqualTo(95.6); // 43 / 45 = 95.6% (no cancellation)
        assertThat(summary.declinedLoansCount()).isEqualTo(1); // ln_407 DECLINED
        assertThat(summary.kfsDisclosureCoveragePct()).isEqualTo(100.0);
        assertThat(summary.humanOfferAcceptanceCompliancePct()).isEqualTo(100.0);
        assertThat(summary.autonomousBindingsCount()).isEqualTo(0);
        assertThat(summary.cashbackClawbackRatePct()).isEqualTo(2.4); // 31.80 / 1325.75 = 2.4%
        assertThat(summary.kpis()).hasSize(5);
        assertThat(summary.kpis())
                .extracting("kpiId")
                .containsExactly("LEND-KPI-01", "LEND-KPI-02", "LEND-KPI-03", "LEND-KPI-04", "LEND-KPI-05");
    }

    @Test
    void isolatesWalletsLoansAndOffersStrictlyByAuthenticatedTenant() {
        WalletListResponse uaeWallets = service.listWallets(CALLER, null);
        WalletListResponse otherWallets = service.listWallets(OTHER_TENANT_CALLER, null);
        LoanListResponse uaeLoans = service.listLoans(CALLER, null);
        LoanListResponse otherLoans = service.listLoans(OTHER_TENANT_CALLER, null);
        HitlApprovalListResponse otherOffers = service.listHitlOffers(OTHER_TENANT_CALLER, null);

        assertThat(uaeWallets.totalCount()).isEqualTo(3);
        assertThat(otherWallets.totalCount()).isEqualTo(1);
        assertThat(otherWallets.items().getFirst().walletId()).isEqualTo("w_other_01");
        assertThat(uaeLoans.totalCount()).isEqualTo(7);
        assertThat(otherLoans.totalCount()).isEqualTo(1);
        assertThat(otherOffers.totalCount()).isEqualTo(1);
        assertThat(otherOffers.items().getFirst().approvalId()).isEqualTo("apr_other_99");
    }

    @Test
    void acceptsOfferBindsVerifiedPrincipalPersistsRequestTraceparentAndPublishesCloudEventOutbox() {
        HitlOfferDecisionCommand cmd = new HitlOfferDecisionCommand(
                HitlDecisionAction.APPROVE,
                "ACCEPT OFFER",
                CALLER.subject(),
                true,
                "Borrower reviewed APR 5.9% and full schedule");

        HitlOfferApprovalView decided = service.decideHitlOffer(
                "apr_501", cmd, "idem-elms40-accept-001", REQ_TRACEPARENT, CALLER);
        HitlOfferApprovalView replay = service.decideHitlOffer(
                "apr_501", cmd, "idem-elms40-accept-001", REQ_TRACEPARENT, CALLER);

        assertThat(decided.status()).isEqualTo(HitlApprovalStatus.APPROVED);
        assertThat(decided.decidedBy()).isEqualTo(CALLER.subject());
        assertThat(decided.traceparent()).isEqualTo(REQ_TRACEPARENT);
        assertThat(replay).isEqualTo(decided);

        List<DashboardOutboxPort.OutboxRecord> events = outbox.findByTenant(CALLER.tenantId());
        assertThat(events).hasSize(3); // 2 seeded + 1 approved
        DashboardOutboxPort.OutboxRecord approvedEvent = events.getLast();
        assertThat(approvedEvent.eventType()).isEqualTo(LendingDashboardService.EVT_HITL_APPROVED);
        assertThat(approvedEvent.traceparent()).isEqualTo(REQ_TRACEPARENT);
        Map<String, String> ceHeaders = InMemoryDashboardOutboxAdapter.toCloudEventsHeaders(approvedEvent);
        assertThat(ceHeaders).containsKeys("ce_specversion", "ce_id", "ce_type", "ce_source", "ce_time", "traceparent");
        assertThat(service.getOperationalMetrics(CALLER).outboxDepth()).isEqualTo(3);
    }

    @Test
    void rejectsSpoofedReviewerIdAndPersistsDenialOutboxAndFailedIdempotencyBeforeThrow() {
        HitlOfferDecisionCommand spoofed = new HitlOfferDecisionCommand(
                HitlDecisionAction.APPROVE, "ACCEPT OFFER", "spoofed-other-user", true, "Spoof attempt");

        assertThatThrownBy(() -> service.decideHitlOffer(
                "apr_501", spoofed, "idem-elms40-spoof-001", REQ_TRACEPARENT, CALLER))
                .isInstanceOf(ReviewerPrincipalMismatchException.class);

        // Denial outbox event was persisted before throw
        DashboardOutboxPort.OutboxRecord denialEvt = outbox.findByTenant(CALLER.tenantId()).getLast();
        assertThat(denialEvt.eventType()).isEqualTo(LendingDashboardService.EVT_HITL_DENIED);
        assertThat(denialEvt.traceparent()).isEqualTo(REQ_TRACEPARENT);
        assertThat(denialEvt.payloadJson()).contains("REVIEWER_PRINCIPAL_MISMATCH");

        // Replaying SAME key with DIFFERENT payload after denial -> 409 IDEMPOTENCY_CONFLICT
        HitlOfferDecisionCommand validCmd = new HitlOfferDecisionCommand(
                HitlDecisionAction.APPROVE, "ACCEPT OFFER", CALLER.subject(), true, "Fixed payload");
        assertThatThrownBy(() -> service.decideHitlOffer(
                "apr_501", validCmd, "idem-elms40-spoof-001", REQ_TRACEPARENT, CALLER))
                .isInstanceOf(DashboardIdempotencyConflictException.class);

        // Replaying SAME key with SAME spoofed payload replays the stored 403 without duplicating outbox
        int countBeforeReplay = outbox.findByTenant(CALLER.tenantId()).size();
        assertThatThrownBy(() -> service.decideHitlOffer(
                "apr_501", spoofed, "idem-elms40-spoof-001", REQ_TRACEPARENT, CALLER))
                .isInstanceOf(ReviewerPrincipalMismatchException.class);
        assertThat(outbox.findByTenant(CALLER.tenantId())).hasSize(countBeforeReplay);
    }

    @Test
    void persistsDenialsFor404_409_422AndExpiresIdempotencyAfter24Hours() {
        HitlOfferDecisionCommand missingKfs = new HitlOfferDecisionCommand(
                HitlDecisionAction.APPROVE, "ACCEPT OFFER", CALLER.subject(), false, "Missing KFS");
        assertThatThrownBy(() -> service.decideHitlOffer(
                "apr_501", missingKfs, "idem-elms40-ttl-0001", REQ_TRACEPARENT, CALLER))
                .isInstanceOf(HumanConfirmationRequiredException.class);

        // Different payload within 24h -> 409 conflict
        HitlOfferDecisionCommand validApprove = new HitlOfferDecisionCommand(
                HitlDecisionAction.APPROVE, "ACCEPT OFFER", CALLER.subject(), true, "KFS checked now");
        assertThatThrownBy(() -> service.decideHitlOffer(
                "apr_501", validApprove, "idem-elms40-ttl-0001", REQ_TRACEPARENT, CALLER))
                .isInstanceOf(DashboardIdempotencyConflictException.class);

        // Advance clock past 24h TTL -> key expires and succeeds cleanly
        clock.advance(Duration.ofHours(24).plusSeconds(1));
        HitlOfferApprovalView approvedAfterExpiry = service.decideHitlOffer(
                "apr_501", validApprove, "idem-elms40-ttl-0001", REQ_TRACEPARENT, CALLER);
        assertThat(approvedAfterExpiry.status()).isEqualTo(HitlApprovalStatus.APPROVED);

        // 404 denial persisted
        assertThatThrownBy(() -> service.decideHitlOffer(
                "apr_missing", validApprove, "idem-elms40-404-0001", REQ_TRACEPARENT, CALLER))
                .isInstanceOf(HitlApprovalNotFoundException.class);
        assertThat(outbox.findByTenant(CALLER.tenantId()).getLast().payloadJson()).contains("HITL_APPROVAL_NOT_FOUND");

        // 409 already decided denial persisted
        assertThatThrownBy(() -> service.decideHitlOffer(
                "apr_500", validApprove, "idem-elms40-409-0001", REQ_TRACEPARENT, CALLER))
                .isInstanceOf(OfferAlreadyDecidedException.class);
        assertThat(outbox.findByTenant(CALLER.tenantId()).getLast().payloadJson()).contains("OFFER_ALREADY_DECIDED");
    }

    @Test
    void rejectsOfferWithExplicitRejectPhraseAndPreventsHashDelimiterAmbiguity() {
        HitlOfferDecisionCommand rejectCmd = new HitlOfferDecisionCommand(
                HitlDecisionAction.REJECT, "REJECT OFFER", CALLER.subject(), false, "Customer declined");
        HitlOfferApprovalView rejected = service.decideHitlOffer(
                "apr_502", rejectCmd, "idem-elms40-reject-001", REQ_TRACEPARENT, CALLER);
        assertThat(rejected.status()).isEqualTo(HitlApprovalStatus.REJECTED);
        assertThat(outbox.findByTenant(CALLER.tenantId()).getLast().eventType())
                .isEqualTo(LendingDashboardService.EVT_HITL_REJECTED);

        // Verify length-prefixed encoding has zero delimiter ambiguity
        String a = LendingDashboardService.encodeLengthPrefixed("a|b", "c");
        String b = LendingDashboardService.encodeLengthPrefixed("a", "b|c");
        assertThat(a).isNotEqualTo(b);
    }

    @Test
    void validatesDomainModelInvariants() {
        assertThatThrownBy(() -> new InstalmentScheduleItem(0, LocalDate.of(2027, 1, 1), 100.0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new InstalmentScheduleItem(1, LocalDate.of(2027, 1, 1), 0.0))
                .isInstanceOf(IllegalArgumentException.class);

        WalletSnapshot zeroLimitWallet = new WalletSnapshot(
                AuthenticatedCaller.DEFAULT_TENANT, "w_zero", "cust_0", "AED",
                10.0, 10.0, 1, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
                LocalDate.of(2027, 1, 1), WalletStatus.ACTIVE);
        assertThat(zeroLimitWallet.bnplUtilizationPct()).isEqualTo(0.0);
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        private MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(now -> now.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
