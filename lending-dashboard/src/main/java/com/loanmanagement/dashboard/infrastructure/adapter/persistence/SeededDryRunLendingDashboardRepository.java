package com.loanmanagement.dashboard.infrastructure.adapter.persistence;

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
                        "w_912",
                        "cust_77",
                        "AED",
                        1450.00,
                        185000.00,
                        98400.00,
                        1850.00,
                        5000.00,
                        3075.00,
                        420.50,
                        850.00,
                        LocalDate.of(2026, 12, 15),
                        WalletStatus.ACTIVE),
                new WalletSnapshot(
                        "w_918",
                        "cust_84",
                        "AED",
                        4820.50,
                        152500.00,
                        74200.00,
                        1400.00,
                        10000.00,
                        6400.00,
                        710.00,
                        1120.00,
                        LocalDate.of(2026, 12, 20),
                        WalletStatus.ACTIVE),
                new WalletSnapshot(
                        "w_925",
                        "cust_91",
                        "AED",
                        690.00,
                        91000.00,
                        42200.00,
                        1000.00,
                        4000.00,
                        2210.00,
                        195.25,
                        440.00,
                        LocalDate.of(2026, 12, 28),
                        WalletStatus.SUSPENDED));

        this.loans = List.of(
                new LoanSnapshot("ln_401", "cust_77", "Al Noor Consumer Bank", "AED", 35000.00, 6.4, 12, 3018.40, 6, 12, 0, DelinquencyBucket.CURRENT, LoanStatus.ACTIVE),
                new LoanSnapshot("ln_402", "cust_84", "Emirates Horizon Credit", "AED", 52000.00, 7.1, 18, 3055.20, 9, 18, 0, DelinquencyBucket.CURRENT, LoanStatus.ACTIVE),
                new LoanSnapshot("ln_403", "cust_63", "Gulf Direct Lending", "AED", 24000.00, 5.9, 12, 2064.50, 12, 12, 0, DelinquencyBucket.CURRENT, LoanStatus.CLOSED),
                new LoanSnapshot("ln_404", "cust_91", "Al Noor Consumer Bank", "AED", 6000.00, 8.2, 6, 1024.00, 2, 6, 38, DelinquencyBucket.PAR_30_PLUS, LoanStatus.DELINQUENT),
                new LoanSnapshot("ln_405", "cust_52", "Crescent Retail Finance", "AED", 88000.00, 6.8, 24, 3930.10, 10, 24, 12, DelinquencyBucket.DPD_1_29, LoanStatus.ACTIVE),
                new LoanSnapshot("ln_406", "cust_44", "Emirates Horizon Credit", "AED", 45000.00, 6.2, 12, 3877.00, 4, 12, 0, DelinquencyBucket.CURRENT, LoanStatus.ACTIVE));

        putOffer(new HitlCreditOffer(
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
    }

    private void putOffer(HitlCreditOffer offer) {
        hitlOffers.put(offer.approvalId(), offer);
    }

    @Override
    public OperationalMetricsSnapshot loadOperationalMetrics() {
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
                3,
                0,
                94,
                2,
                18,
                clock.instant());
    }

    @Override
    public List<WalletSnapshot> findWallets(WalletStatus statusFilter) {
        if (statusFilter == null) {
            return wallets;
        }
        return wallets.stream().filter(w -> w.status() == statusFilter).toList();
    }

    @Override
    public List<LoanSnapshot> findLoans(LoanStatus statusFilter) {
        if (statusFilter == null) {
            return loans;
        }
        return loans.stream().filter(l -> l.status() == statusFilter).toList();
    }

    @Override
    public synchronized List<HitlCreditOffer> findHitlOffers(HitlApprovalStatus statusFilter) {
        if (statusFilter == null) {
            return List.copyOf(hitlOffers.values());
        }
        return hitlOffers.values().stream().filter(o -> o.status() == statusFilter).toList();
    }

    @Override
    public synchronized Optional<HitlCreditOffer> findHitlOfferById(String approvalId) {
        return Optional.ofNullable(hitlOffers.get(approvalId));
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
