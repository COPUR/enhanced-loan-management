package com.loanmanagement.dashboard.infrastructure.config;

import com.loanmanagement.dashboard.application.service.LendingDashboardService;
import com.loanmanagement.dashboard.domain.port.DashboardIdempotencyPort;
import com.loanmanagement.dashboard.domain.port.LendingDashboardRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration
public class LendingDashboardConfig {

    @Bean
    public LendingDashboardService lendingDashboardService(
            LendingDashboardRepository repository,
            DashboardIdempotencyPort idempotencyPort,
            ObjectProvider<Clock> clockProvider) {
        return new LendingDashboardService(
                repository,
                idempotencyPort,
                clockProvider.getIfAvailable(Clock::systemUTC));
    }
}
