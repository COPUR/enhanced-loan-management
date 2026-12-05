package com.loanmanagement.dashboard.infrastructure.adapter.persistence;

import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import com.loanmanagement.dashboard.domain.model.DelinquencyBucket;
import com.loanmanagement.dashboard.domain.model.EnvironmentMode;
import com.loanmanagement.dashboard.domain.model.HealthStatus;
import com.loanmanagement.dashboard.domain.model.HitlApprovalStatus;
import com.loanmanagement.dashboard.domain.model.HitlCreditOffer;
import com.loanmanagement.dashboard.domain.model.InstalmentScheduleItem;
import com.loanmanagement.dashboard.domain.model.LoanSnapshot;
import com.loanmanagement.dashboard.domain.model.LoanStatus;
import com.loanmanagement.dashboard.domain.model.OperationalMetricsSnapshot;
import com.loanmanagement.dashboard.domain.model.WalletSnapshot;
import com.loanmanagement.dashboard.domain.model.WalletStatus;
import com.loanmanagement.dashboard.domain.port.LendingDashboardRepository;
import org.springframework.stereotype.Repository;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Repository
public class SeededDryRunLendingDashboardRepository implements LendingDashboardRepository {

    private static final String DEFAULT_TENANT = AuthenticatedCaller.DEFAULT_TENANT;
    private static final String ISOLATED_OTHER_TENANT = "tenant-other-isolated";

    private final Clock clock;
    private final List<WalletSnapshot> wallets;
    private final List<LoanSnapshot> loans;
    private final Map<String, HitlCreditOffer> hitlOffers = new LinkedHashMap<>();

    public SeededDryRunLendingDashboardRepository() {
        this(Clock.systemUTC());
    }

    public SeededDryRunLendingDashboardRepository(Clock clock) {
        this.clock = clock;
        this.wallets = List.of(
                new WalletSnapshot(
                        DEFAULT_TENANT,
                        "w_912",
                        "cust_77",
                        "AED",
                        1450.00,
                        185000.00,
                        132,
                        98400.00,
                        1850.00,
                        5000.00,
                        3075.00,
                        420.50,
                        10.10,
                        850.00,
                        LocalDate.of(2026, 12, 15),
                        WalletStatus.ACTIVE),
                new WalletSnapshot(
                        DEFAULT_TENANT,
                        "w_918",
                        "cust_84",
                        "AED",
                        4820.50,
                        152500.00,
                        114,
                        74200.00,
                        1400.00,
                        10000.00,
                        6400.00,
                        710.00,
                        17.05,
                        1120.00,
                        LocalDate.of(2026, 12, 20),
                        WalletStatus.ACTIVE),
                new WalletSnapshot(
                        DEFAULT_TENANT,
                        "w_925",
                        "cust_91",
                        "AED",
                        690.00,
                        91000.00,
                        66,
                        42200.00,
                        1000.00,
                        4000.00,
                        2210.00,
                        195.25,
                        4.65,
                        440.00,
                        LocalDate.of(2026, 12, 28),
                        WalletStatus.SUSPENDED),
                new WalletSnapshot(
                        ISOLATED_OTHER_TENANT,
                        "w_other_01",
                        "cust_ext_01",
                        "AED",
                        9999.00,
                        50000.00,
                        12,
                        10000.00,
                        0.00,
                        20000.00,
                        1000.00,
                        50.00,
                        0.00,
                        200.00,
                        LocalDate.of(2026, 12, 30),
                        WalletStatus.ACTIVE));

        this.loans = List.of(
                new LoanSnapshot(DEFAULT_TENANT, "ln_401", "cust_77", "Al Noor Consumer Bank", "AED", 35000.00, 6.4, 12, 3018.40, 6, 12, 6, 6, 0, DelinquencyBucket.CURRENT, LoanStatus.ACTIVE),
                new LoanSnapshot(DEFAULT_TENANT, "ln_402", "cust_84", "Emirates Horizon Credit", "AED", 52000.00, 7.1, 18, 3055.20, 9, 18, 9, 9, 0, DelinquencyBucket.CURRENT, LoanStatus.ACTIVE),
                new LoanSnapshot(DEFAULT_TENANT, "ln_403", "cust_63", "Gulf Direct Lending", "AED", 24000.00, 5.9, 12, 2064.50, 12, 12, 12, 12, 0, DelinquencyBucket.CURRENT, LoanStatus.CLOSED),
                new LoanSnapshot(DEFAULT_TENANT, "ln_404", "cust_91", "Al Noor Consumer Bank", "AED", 6000.00, 8.2, 6, 1024.00, 2, 6, 3, 2, 38, DelinquencyBucket.PAR_30_PLUS, LoanStatus.DELINQUENT),
                new LoanSnapshot(DEFAULT_TENANT, "ln_405", "cust_52", "Crescent Retail Finance", "AED", 88000.00, 6.8, 24, 3930.10, 10, 24, 11, 10, 12, DelinquencyBucket.DPD_1_29, LoanStatus.ACTIVE),
                new LoanSnapshot(DEFAULT_TENANT, "ln_406", "cust_44", "Emirates Horizon Credit", "AED", 45000.00, 6.2, 12, 3877.00, 4, 12, 4, 4, 0, DelinquencyBucket.CURRENT, LoanStatus.ACTIVE),
                new LoanSnapshot(DEFAULT_TENANT, "ln_407", "cust_39", "Gulf Direct Lending", "AED", 15000.00, 7.5, 12, 1300.00, 0, 12, 0, 0, 0, DelinquencyBucket.CURRENT, LoanStatus.DECLINED),
                new LoanSnapshot(ISOLATED_OTHER_TENANT, "ln_other_01", "cust_ext_01", "External Bank", "AED", 75000.00, 5.0, 12, 6400.00, 2, 12, 2, 2, 0, DelinquencyBucket.CURRENT, LoanStatus.ACTIVE));

        putOffer(new HitlCreditOffer(
                DEFAULT_TENANT,
                "apr_501",
                "off_501",
                "req_8801",
                "cust_77",
                "Al Noor Consumer Bank",
                "AED",
                5000.00,
                5.9,
                148.00,
                5148.00,
                6,
                858.00,
                true,
                false,
                "mnd_ln_7701",
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
                HitlApprovalStatus.AWAIT_HUMAN,
                Instant.parse("2026-12-20T12:00:00Z"),
                null,
                null,
                null,
                List.of(
                        new InstalmentScheduleItem(1, LocalDate.of(2027, 1, 5), 858.00),
                        new InstalmentScheduleItem(2, LocalDate.of(2027, 2, 5), 858.00),
                        new InstalmentScheduleItem(3, LocalDate.of(2027, 3, 5), 858.00),
                        new InstalmentScheduleItem(4, LocalDate.of(2027, 4, 5), 858.00),
                        new InstalmentScheduleItem(5, LocalDate.of(2027, 5, 5), 858.00),
                        new InstalmentScheduleItem(6, LocalDate.of(2027, 6, 5), 858.00))));

        putOffer(new HitlCreditOffer(
                DEFAULT_TENANT,
                "apr_502",
                "off_502",
                "req_8802",
                "cust_84",
                "Emirates Horizon Credit",
                "AED",
                12000.00,
                6.5,
                420.00,
                12420.00,
                12,
                1035.00,
                true,
                false,
                "mnd_ln_8402",
                "00-7cf92f3577b34da6a3ce929d0e0e4999-11f067aa0ba903a1-01",
                HitlApprovalStatus.AWAIT_HUMAN,
                Instant.parse("2026-12-22T12:00:00Z"),
                null,
                null,
                null,
                List.of(
                        new InstalmentScheduleItem(1, LocalDate.of(2027, 1, 10), 1035.00),
                        new InstalmentScheduleItem(2, LocalDate.of(2027, 2, 10), 1035.00),
                        new InstalmentScheduleItem(3, LocalDate.of(2027, 3, 10), 1035.00),
                        new InstalmentScheduleItem(4, LocalDate.of(2027, 4, 10), 1035.00))));

        putOffer(new HitlCreditOffer(
                DEFAULT_TENANT,
                "apr_500",
                "off_500",
                "req_8795",
                "cust_63",
                "Gulf Direct Lending",
                "AED",
                8000.00,
                5.5,
                220.00,
                8220.00,
                6,
                1370.00,
                true,
                false,
                "mnd_ln_6300",
                "00-9af92f3577b34da6a3ce929d0e0e4111-22f067aa0ba901c2-01",
                HitlApprovalStatus.APPROVED,
                Instant.parse("2026-12-18T12:00:00Z"),
                Instant.parse("2026-12-04T09:15:00Z"),
                "borrower-cust_63",
                "Borrower confirmed KFS and accepted offer terms",
                List.of(
                        new InstalmentScheduleItem(1, LocalDate.of(2027, 1, 4), 1370.00),
                        new InstalmentScheduleItem(2, LocalDate.of(2027, 2, 4), 1370.00))));

        putOffer(new HitlCreditOffer(
                ISOLATED_OTHER_TENANT,
                "apr_other_99",
                "off_other_99",
                "req_ext_99",
                "cust_ext_01",
                "External Bank",
                "AED",
                15000.00,
                5.0,
                300.00,
                15300.00,
                12,
                1275.00,
                true,
                false,
                "mnd_ext_99",
                "00-1af92f3577b34da6a3ce929d0e0e4222-33f067aa0ba901c2-01",
                HitlApprovalStatus.AWAIT_HUMAN,
                Instant.parse("2026-12-25T12:00:00Z"),
                null,
                null,
                null,
                List.of(new InstalmentScheduleItem(1, LocalDate.of(2027, 1, 15), 1275.00))));
    }

    private void putOffer(HitlCreditOffer offer) {
        hitlOffers.put(offer.approvalId(), offer);
    }

    @Override
    public OperationalMetricsSnapshot loadOperationalMetrics(String tenantId) {
        return new OperationalMetricsSnapshot(
                "svc-ln-enhanced-loan-management",
                EnvironmentMode.DRY_RUN,
                true,
                HealthStatus.HEALTHY,
                99.94,
                92.4,
                214.0,
                410.5,
                0.14,
                0,
                0,
                94,
                2,
                18,
                clock.instant());
    }

    @Override
    public List<WalletSnapshot> findWallets(String tenantId, WalletStatus statusFilter) {
        return wallets.stream()
                .filter(w -> w.tenantId().equals(tenantId))
                .filter(w -> statusFilter == null || w.status() == statusFilter)
                .toList();
    }

    @Override
    public List<LoanSnapshot> findLoans(String tenantId, LoanStatus statusFilter) {
        return loans.stream()
                .filter(l -> l.tenantId().equals(tenantId))
                .filter(l -> statusFilter == null || l.status() == statusFilter)
                .toList();
    }

    @Override
    public synchronized List<HitlCreditOffer> findHitlOffers(String tenantId, HitlApprovalStatus statusFilter) {
        return hitlOffers.values().stream()
                .filter(o -> o.tenantId().equals(tenantId))
                .filter(o -> statusFilter == null || o.status() == statusFilter)
                .toList();
    }

    @Override
    public synchronized Optional<HitlCreditOffer> findHitlOfferById(String tenantId, String approvalId) {
        return Optional.ofNullable(hitlOffers.get(approvalId))
                .filter(o -> o.tenantId().equals(tenantId));
    }

    @Override
    public synchronized HitlCreditOffer saveHitlOffer(HitlCreditOffer updatedOffer) {
        hitlOffers.put(updatedOffer.approvalId(), updatedOffer);
        return updatedOffer;
    }

    @Override
    public boolean isDryRunMode() {
        return true;
    }
}
