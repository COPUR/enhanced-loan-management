package com.loanmanagement.acceptance.support;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.kafka.ConfluentKafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;

public final class TestcontainersStack {

    private static final Network LEND_NETWORK = Network.newNetwork();

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final String KAFKA_IMAGE =
            "confluentinc/cp-kafka@sha256:187dac6627e7906c350f5f8c982f80ce735ff1a0e571a20de6000a309a12ce63";
    private static final String REDIS_IMAGE =
            "redis@sha256:d146f83b1e0f02fc27c26a50cee39338c736674c5959db84363e6ae3cd9e02d2";

    public static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))
                    .withNetwork(LEND_NETWORK)
                    .withNetworkAliases("lend-postgres")
                    .withDatabaseName("lend_acceptance")
                    .withUsername("lend")
                    .withPassword("lend_secret")
                    .withStartupTimeoutSeconds(120);

    public static final ConfluentKafkaContainer KAFKA =
            new ConfluentKafkaContainer(DockerImageName.parse(KAFKA_IMAGE).asCompatibleSubstituteFor("confluentinc/cp-kafka"))
                    .withNetwork(LEND_NETWORK)
                    .withNetworkAliases("lend-kafka")
                    .withStartupAttempts(3);

    @SuppressWarnings("resource")
    public static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse(REDIS_IMAGE).asCompatibleSubstituteFor("redis"))
                    .withNetwork(LEND_NETWORK)
                    .withNetworkAliases("lend-redis")
                    .withExposedPorts(6379)
                    .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofSeconds(120)))
                    .withStartupAttempts(3);

    public static final WireMockServer WIREMOCK =
            new WireMockServer(WireMockConfiguration.wireMockConfig().dynamicPort());

    private static volatile boolean started = false;

    private TestcontainersStack() {
    }

    public static synchronized void ensureStarted() {
        if (started) {
            return;
        }
        POSTGRES.start();
        KAFKA.start();
        REDIS.start();
        WIREMOCK.start();
        resetWireMockDefaults();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            WIREMOCK.stop();
            REDIS.stop();
            KAFKA.stop();
            POSTGRES.stop();
        }));
        started = true;
    }

    public static void registerProperties(DynamicPropertyRegistry registry) {
        ensureStarted();
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", POSTGRES::getDriverClassName);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("lend.acceptance.wiremock-url", () -> "http://localhost:" + WIREMOCK.port());
    }

    public static void resetWireMockDefaults() {
        WIREMOCK.resetAll();
        stubHealthyPartnerBank("GARANTI", "Garanti BBVA", 3490, "BNK-GARANTI-001", "RET-GARANTI-001");
        stubHealthyPartnerBank("YAPI_KREDI", "Yapi Kredi", 3850, "BNK-YAPI-001", "RET-YAPI-001");
        stubHealthyPartnerBank("ISBANK", "Isbank", 4190, "BNK-ISBANK-001", "RET-ISBANK-001");
        WIREMOCK.stubFor(WireMock.post(WireMock.urlPathMatching("/funding/collect/.*"))
                .willReturn(WireMock.okJson("{\"collectionRef\":\"COL-WM-OK\"}")));
    }

    public static void stubUnonboardedPartnerBank(String bankCode) {
        WIREMOCK.stubFor(WireMock.post(WireMock.urlEqualTo("/partner-banks/" + bankCode + "/quotes"))
                .willReturn(WireMock.status(404)));
    }

    public static void stubHealthyPartnerBank(
            String bankCode,
            String bankName,
            int nominalAnnualRateBps,
            String channelRef,
            String compRef) {
        WIREMOCK.stubFor(WireMock.post(WireMock.urlEqualTo("/partner-banks/" + bankCode + "/quotes"))
                .willReturn(WireMock.okJson("""
                        {"bankName":"%s","nominalAnnualRateBps":%d,"bsmvRateBps":1500,"kkdfRateBps":1500}
                        """.formatted(bankName, nominalAnnualRateBps))));
        WIREMOCK.stubFor(WireMock.post(WireMock.urlEqualTo("/partner-banks/" + bankCode + "/approve"))
                .willReturn(WireMock.okJson("""
                        {"bankChannelRef":"%s"}
                        """.formatted(channelRef))));
        WIREMOCK.stubFor(WireMock.post(WireMock.urlEqualTo("/partner-banks/" + bankCode + "/return-funds"))
                .willReturn(WireMock.okJson("""
                        {"compensationRef":"%s"}
                        """.formatted(compRef))));
    }

    public static void stubFundingDeclined(String fundingRef) {
        WIREMOCK.stubFor(WireMock.post(WireMock.urlEqualTo("/funding/collect/" + fundingRef))
                .atPriority(1)
                .willReturn(WireMock.status(402).withBody("{\"error\":\"CARD_DECLINED\"}")));
    }

    public static boolean allHealthy() {
        return POSTGRES.isRunning() && KAFKA.isRunning() && REDIS.isRunning() && WIREMOCK.isRunning();
    }
}
