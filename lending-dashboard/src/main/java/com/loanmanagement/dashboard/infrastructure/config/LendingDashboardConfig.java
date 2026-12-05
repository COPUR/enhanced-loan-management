package com.loanmanagement.dashboard.infrastructure.config;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.loanmanagement.dashboard.application.service.LendingDashboardService;
import com.loanmanagement.dashboard.domain.port.DashboardIdempotencyPort;
import com.loanmanagement.dashboard.domain.port.DashboardOutboxPort;
import com.loanmanagement.dashboard.domain.port.LendingDashboardRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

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
    public Jackson2ObjectMapperBuilderCustomizer strictLendingDashboardJacksonCustomizer() {
        return builder -> builder.featuresToEnable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }
}
