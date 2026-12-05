package com.loanmanagement.dashboard.application;

import com.loanmanagement.dashboard.application.command.HitlOfferDecisionCommand;
import com.loanmanagement.dashboard.application.exception.DashboardIdempotencyConflictException;
import com.loanmanagement.dashboard.application.exception.HitlApprovalNotFoundException;
import com.loanmanagement.dashboard.application.exception.HumanConfirmationRequiredException;
import com.loanmanagement.dashboard.application.exception.OfferAlreadyDecidedException;
import com.loanmanagement.dashboard.application.service.LendingDashboardService;
import com.loanmanagement.dashboard.application.view.HitlApprovalListResponse;
import com.loanmanagement.dashboard.application.view.HitlOfferApprovalView;
import com.loanmanagement.dashboard.application.view.LendingDashboardSummaryView;
import com.loanmanagement.dashboard.application.view.LendingMetricsView;
import com.loanmanagement.dashboard.application.view.LoanListResponse;
import com.loanmanagement.dashboard.application.view.WalletListResponse;
import com.loanmanagement.dashboard.domain.model.EnvironmentMode;
import com.loanmanagement.dashboard.domain.model.HealthStatus;
import com.loanmanagement.dashboard.domain.model.HitlApprovalStatus;
import com.loanmanagement.dashboard.domain.model.HitlDecisionAction;
import com.loanmanagement.dashboard.domain.model.InstalmentScheduleItem;
import com.loanmanagement.dashboard.domain.model.LoanStatus;
import com.loanmanagement.dashboard.domain.model.WalletSnapshot;
import com.loanmanagement.dashboard.domain.model.WalletStatus;
import com.loanmanagement.dashboard.infrastructure.adapter.persistence.InMemoryDashboardIdempotencyStore;
import com.loanmanagement.dashboard.infrastructure.adapter.persistence.SeededDryRunLendingDashboardRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LendingDashboardServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-05T08:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    private LendingDashboardService service;

    @BeforeEach
    void setUp() {
        SeededDryRunLendingDashboardRepository repo = new SeededDryRunLendingDashboardRepository(FIXED_CLOCK);
        InMemoryDashboardIdempotencyStore idempotencyStore = new InMemoryDashboardIdempotencyStore();
        service = new LendingDashboardService(repo, idempotencyStore, FIXED_CLOCK);
    }

    @Test
    void returnsOperationalMetricsWithAllFiveHealthStripSignals() {
        LendingMetricsView metrics = service.getOperationalMetrics();

        assertThat(metrics.serviceName()).isEqualTo("svc-ln-enhanced-loan-management");
        assertThat(metrics.environmentMode()).isEqualTo(EnvironmentMode.DRY_RUN);
        assertThat(metrics.dryRun()).isTrue();
        assertThat(metrics.status()).isEqualTo(HealthStatus.HEALTHY);
        assertThat(metrics.availabilityPct()).isGreaterThanOrEqualTo(99.9);
        assertThat(metrics.latencyP95Ms()).isGreaterThan(0.0);
        assertThat(metrics.errorRatePct()).isLessThan(1.0);
        assertThat(metrics.outboxDepth()).isGreaterThanOrEqualTo(0);
        assertThat(metrics.deadLetterCount()).isEqualTo(0);
        assertThat(metrics.jobOutcomes().completedCount()).isGreaterThan(0);
    }

    @Test
    void computesAllFiveBusinessKpisFromSeededDryRunReadModel() {
        LendingDashboardSummaryView summary = service.getDashboardSummary();

        assertThat(summary.dryRun()).isTrue();
        assertThat(summary.externalPublishingEnabled()).isFalse();
        assertThat(summary.currency()).isEqualTo("AED");
        assertThat(summary.walletTopUpsTotalAed()).isEqualTo(428500.0);
        assertThat(summary.humanOfferAcceptanceCompliancePct()).isEqualTo(100.0);
        assertThat(summary.autonomousBindingsCount()).isEqualTo(0);
        assertThat(summary.pendingHitlOffersCount()).isEqualTo(2);
        assertThat(summary.acceptedHitlOffersCount()).isEqualTo(1);
        assertThat(summary.kpis()).hasSize(5);
        assertThat(summary.kpis())
                .extracting("kpiId")
                .containsExactly("LEND-KPI-01", "LEND-KPI-02", "LEND-KPI-03", "LEND-KPI-04", "LEND-KPI-05");
        assertThat(summary.kpis())
                .allSatisfy(kpi -> {
                    assertThat(kpi.definition()).isNotBlank();
                    assertThat(kpi.dataSource()).contains("/api/v1/");
                    assertThat(kpi.owner()).isEqualTo("business-architect");
                });
    }

    @Test
    void filtersWalletsLoansAndHitlOffersByStatus() {
        WalletListResponse allWallets = service.listWallets(null);
        WalletListResponse activeWallets = service.listWallets(WalletStatus.ACTIVE);
        LoanListResponse allLoans = service.listLoans(null);
        LoanListResponse delinquentLoans = service.listLoans(LoanStatus.DELINQUENT);
        HitlApprovalListResponse pendingOffers = service.listHitlOffers(HitlApprovalStatus.AWAIT_HUMAN);

        assertThat(allWallets.totalCount()).isEqualTo(3);
        assertThat(activeWallets.totalCount()).isEqualTo(2);
        assertThat(allLoans.totalCount()).isEqualTo(6);
        assertThat(delinquentLoans.totalCount()).isEqualTo(1);
        assertThat(pendingOffers.totalCount()).isEqualTo(2);
    }

    @Test
    void acceptsOfferWithExplicitHumanConfirmationAndUpdatesSummaryIdempotently() {
        HitlOfferDecisionCommand cmd = new HitlOfferDecisionCommand(
                HitlDecisionAction.APPROVE,
                "ACCEPT OFFER",
                "borrower-cust_77",
                true,
                "Borrower reviewed APR 5.9% and full schedule");

        HitlOfferApprovalView decided = service.decideHitlOffer("apr_501", cmd, "idem-elms40-accept-001");
        HitlOfferApprovalView replay = service.decideHitlOffer("apr_501", cmd, "idem-elms40-accept-001");

        assertThat(decided.status()).isEqualTo(HitlApprovalStatus.APPROVED);
        assertThat(decided.decidedBy()).isEqualTo("borrower-cust_77");
        assertThat(decided.decidedAtUtc()).isEqualTo(FIXED_NOW);
        assertThat(replay).isEqualTo(decided);

        LendingDashboardSummaryView updatedSummary = service.getDashboardSummary();
        assertThat(updatedSummary.pendingHitlOffersCount()).isEqualTo(1);
        assertThat(updatedSummary.acceptedHitlOffersCount()).isEqualTo(2);
    }

    @Test
    void rejectsOfferWithExplicitRejectPhrase() {
        HitlOfferDecisionCommand rejectCmd = new HitlOfferDecisionCommand(
                HitlDecisionAction.REJECT,
                "REJECT OFFER",
                "risk-operator-01",
                false,
                "Customer declined terms after reviewing total repayable amount");

        HitlOfferApprovalView rejected = service.decideHitlOffer("apr_502", rejectCmd, "idem-elms40-reject-001");
        assertThat(rejected.status()).isEqualTo(HitlApprovalStatus.REJECTED);
    }

    @Test
    void enforcesHumanConfirmationIdempotencyConflictAndTerminalStateGuards() {
        HitlOfferDecisionCommand missingKfs = new HitlOfferDecisionCommand(
                HitlDecisionAction.APPROVE, "ACCEPT OFFER", "borrower-cust_77", false, "Missing KFS ack");
        assertThatThrownBy(() -> service.decideHitlOffer("apr_501", missingKfs, "idem-elms40-guard-001"))
                .isInstanceOf(HumanConfirmationRequiredException.class);

        HitlOfferDecisionCommand wrongPhrase = new HitlOfferDecisionCommand(
                HitlDecisionAction.APPROVE, "YES PLEASE", "borrower-cust_77", true, "Wrong confirmation");
        assertThatThrownBy(() -> service.decideHitlOffer("apr_501", wrongPhrase, "idem-elms40-guard-002"))
                .isInstanceOf(HumanConfirmationRequiredException.class);

        HitlOfferDecisionCommand wrongRejectPhrase = new HitlOfferDecisionCommand(
                HitlDecisionAction.REJECT, "NO THANKS", "borrower-cust_77", false, "Wrong reject phrase");
        assertThatThrownBy(() -> service.decideHitlOffer("apr_501", wrongRejectPhrase, "idem-elms40-guard-003"))
                .isInstanceOf(HumanConfirmationRequiredException.class);

        HitlOfferDecisionCommand validApprove = new HitlOfferDecisionCommand(
                HitlDecisionAction.APPROVE, "ACCEPT OFFER", "borrower-cust_77", true, "Valid approval");
        assertThatThrownBy(() -> service.decideHitlOffer("apr_unknown", validApprove, "idem-elms40-guard-004"))
                .isInstanceOf(HitlApprovalNotFoundException.class);
        assertThatThrownBy(() -> service.decideHitlOffer("apr_500", validApprove, "idem-elms40-guard-005"))
                .isInstanceOf(OfferAlreadyDecidedException.class);
        assertThatThrownBy(() -> service.decideHitlOffer("apr_501", validApprove, "short-key"))
                .isInstanceOf(IllegalArgumentException.class);

        service.decideHitlOffer("apr_501", validApprove, "idem-elms40-conflict-001");
        HitlOfferDecisionCommand differentPayload = new HitlOfferDecisionCommand(
                HitlDecisionAction.REJECT, "REJECT OFFER", "borrower-cust_77", false, "Changed payload");
        assertThatThrownBy(() -> service.decideHitlOffer("apr_501", differentPayload, "idem-elms40-conflict-001"))
                .isInstanceOf(DashboardIdempotencyConflictException.class);
    }

    @Test
    void validatesDomainModelInvariants() {
        assertThatThrownBy(() -> new InstalmentScheduleItem(0, LocalDate.of(2027, 1, 1), 100.0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new InstalmentScheduleItem(1, LocalDate.of(2027, 1, 1), 0.0))
                .isInstanceOf(IllegalArgumentException.class);

        WalletSnapshot zeroLimitWallet = new WalletSnapshot(
                "w_zero", "cust_0", "AED", 10.0, 10.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
                LocalDate.of(2027, 1, 1), WalletStatus.ACTIVE);
        assertThat(zeroLimitWallet.bnplUtilizationPct()).isEqualTo(0.0);
    }
}
