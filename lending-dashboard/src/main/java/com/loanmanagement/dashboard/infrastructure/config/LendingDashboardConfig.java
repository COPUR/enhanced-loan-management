package com.loanmanagement.dashboard.infrastructure.config;

import com.loanmanagement.dashboard.application.service.LendingDashboardService;
import com.loanmanagement.dashboard.domain.port.DashboardIdempotencyPort;
import com.loanmanagement.dashboard.domain.port.DashboardOutboxPort;
import com.loanmanagement.dashboard.domain.port.LendingDashboardRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.DeserializationFeature;

import java.time.Clock;

@Configuration
public class LendingDashboardConfig {

    @Bean
    public LendingDashboardService lendingDashboardService(
            LendingDashboardRepository repository,
            DashboardIdempotencyPort idempotencyPort,
            DashboardOutboxPort outboxPort,
            ObjectProvider<Clock> clockProvider) {
        return new LendingDashboardService(
                repository,
                idempotencyPort,
                outboxPort,
                clockProvider.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    public JsonMapperBuilderCustomizer strictLendingDashboardJacksonCustomizer() {
        return builder -> builder.enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }
}
