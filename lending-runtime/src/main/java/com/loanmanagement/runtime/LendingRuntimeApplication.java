package com.loanmanagement.runtime;

import com.loanmanagement.bnpl.infrastructure.security.BnplSecurityConfig;
import com.loanmanagement.marketplace.infrastructure.adapter.in.web.security.LoanMarketplaceSecurityConfig;
import com.loanmanagement.runtime.config.LendingRuntimeProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;

@SpringBootApplication
@ComponentScan(
        basePackages = {
                "com.loanmanagement.runtime",
                "com.loanmanagement.dashboard",
                "com.loanmanagement.bnpl",
                "com.loanmanagement.marketplace"
        },
        excludeFilters = @ComponentScan.Filter(
                type = FilterType.ASSIGNABLE_TYPE,
                classes = {BnplSecurityConfig.class, LoanMarketplaceSecurityConfig.class}
        )
)
@EnableConfigurationProperties(LendingRuntimeProperties.class)
public class LendingRuntimeApplication {

    public static void main(String[] args) {
        SpringApplication.run(LendingRuntimeApplication.class, args);
    }
}
