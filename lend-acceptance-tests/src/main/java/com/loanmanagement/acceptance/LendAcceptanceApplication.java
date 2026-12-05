package com.loanmanagement.acceptance;

import com.loanmanagement.bnpl.application.service.MerchantBnplService;
import com.loanmanagement.bnpl.infrastructure.adapter.funding.SimulatedInFamilyFundingAdapter;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplLimitRepository;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplPurchaseRepository;
import com.loanmanagement.marketplace.application.service.LoanMarketplaceService;
import com.loanmanagement.marketplace.infrastructure.adapter.bank.GarantiPartnerBankAdapter;
import com.loanmanagement.marketplace.infrastructure.adapter.bank.IsbankPartnerBankAdapter;
import com.loanmanagement.marketplace.infrastructure.adapter.bank.YapiKrediPartnerBankAdapter;
import com.loanmanagement.marketplace.infrastructure.adapter.persistence.InMemoryDisbursementRepository;
import com.loanmanagement.marketplace.infrastructure.adapter.persistence.InMemoryOfferSessionRepository;
import com.loanmanagement.marketplace.infrastructure.adapter.wallet.SimulatedFamilyWalletCreditAdapter;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;

@SpringBootApplication
@ComponentScan(
        basePackages = {
                "com.loanmanagement.acceptance",
                "com.loanmanagement.marketplace",
                "com.loanmanagement.bnpl"
        },
        excludeFilters = @ComponentScan.Filter(
                type = FilterType.ASSIGNABLE_TYPE,
                classes = {
                        LoanMarketplaceService.class,
                        MerchantBnplService.class,
                        InMemoryOfferSessionRepository.class,
                        InMemoryDisbursementRepository.class,
                        InMemoryBnplLimitRepository.class,
                        InMemoryBnplPurchaseRepository.class,
                        SimulatedFamilyWalletCreditAdapter.class,
                        SimulatedInFamilyFundingAdapter.class,
                        GarantiPartnerBankAdapter.class,
                        YapiKrediPartnerBankAdapter.class,
                        IsbankPartnerBankAdapter.class
                }))
public class LendAcceptanceApplication {

    public static void main(String[] args) {
        SpringApplication.run(LendAcceptanceApplication.class, args);
    }
}
