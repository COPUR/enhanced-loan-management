package com.loanmanagement.acceptance.steps;

import com.loanmanagement.acceptance.LendAcceptanceApplication;
import com.loanmanagement.acceptance.support.Fapi2DpopClient;
import com.loanmanagement.acceptance.support.KafkaEventProbe;
import com.loanmanagement.acceptance.support.TestcontainersStack;
import com.nimbusds.jose.jwk.ECKey;
import io.cucumber.spring.CucumberContextConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@CucumberContextConfiguration
@SpringBootTest(
        classes = {LendAcceptanceApplication.class, CucumberSpringConfiguration.AcceptanceTestClientsConfig.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT
)
@ActiveProfiles("acceptance")
public class CucumberSpringConfiguration {

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        TestcontainersStack.registerProperties(registry);
    }

    @TestConfiguration
    static class AcceptanceTestClientsConfig {

        @Bean
        public Fapi2DpopClient fapi2DpopClient(ECKey acceptanceIssuerEcKey) {
            return new Fapi2DpopClient(acceptanceIssuerEcKey);
        }

        @Bean(destroyMethod = "close")
        public KafkaEventProbe kafkaEventProbe() {
            return new KafkaEventProbe(TestcontainersStack.KAFKA.getBootstrapServers());
        }
    }
}
