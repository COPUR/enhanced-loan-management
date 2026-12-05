package com.loanmanagement.dashboard.domain.port;

import com.loanmanagement.dashboard.domain.model.HitlApprovalStatus;
import com.loanmanagement.dashboard.domain.model.HitlCreditOffer;
import com.loanmanagement.dashboard.domain.model.LoanSnapshot;
import com.loanmanagement.dashboard.domain.model.LoanStatus;
import com.loanmanagement.dashboard.domain.model.OperationalMetricsSnapshot;
import com.loanmanagement.dashboard.domain.model.WalletSnapshot;
import com.loanmanagement.dashboard.domain.model.WalletStatus;

import java.util.List;
import java.util.Optional;

public interface LendingDashboardRepository {

    OperationalMetricsSnapshot loadOperationalMetrics(String tenantId);

    List<WalletSnapshot> findWallets(String tenantId, WalletStatus statusFilter);

    List<LoanSnapshot> findLoans(String tenantId, LoanStatus statusFilter);

    List<HitlCreditOffer> findHitlOffers(String tenantId, HitlApprovalStatus statusFilter);

    Optional<HitlCreditOffer> findHitlOfferById(String tenantId, String approvalId);

    HitlCreditOffer saveHitlOffer(HitlCreditOffer updatedOffer);

    boolean isDryRunMode();
}
