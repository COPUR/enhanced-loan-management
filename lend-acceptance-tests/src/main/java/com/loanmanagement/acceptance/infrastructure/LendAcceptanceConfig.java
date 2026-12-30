package com.loanmanagement.acceptance.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.acceptance.application.LendCoreService;
import com.loanmanagement.bnpl.application.service.MerchantBnplService;
import com.loanmanagement.bnpl.domain.model.BnplLimitId;
import com.loanmanagement.bnpl.domain.model.BnplPurchase;
import com.loanmanagement.bnpl.domain.model.BnplPurchaseId;
import com.loanmanagement.bnpl.domain.model.MerchantBnplLimit;
import com.loanmanagement.bnpl.domain.port.BnplLimitRepository;
import com.loanmanagement.bnpl.domain.port.BnplPurchaseRepository;
import com.loanmanagement.bnpl.infrastructure.adapter.outbox.KafkaBnplOutboxAdapter;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplCollectionLedger;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplIdempotencyStore;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplMandatePolicy;
import com.loanmanagement.marketplace.application.service.LoanMarketplaceService;
import com.loanmanagement.marketplace.domain.model.BankCode;
import com.loanmanagement.marketplace.domain.model.LoanDisbursement;
import com.loanmanagement.marketplace.domain.model.LoanOfferSession;
import com.loanmanagement.marketplace.domain.model.LoanRequestId;
import com.loanmanagement.marketplace.domain.model.OfferId;
import com.loanmanagement.marketplace.domain.port.DisbursementRepository;
import com.loanmanagement.marketplace.domain.port.FamilyWalletCreditPort;
import com.loanmanagement.marketplace.domain.port.OfferSessionRepository;
import com.loanmanagement.marketplace.infrastructure.adapter.outbox.KafkaMarketplaceOutboxAdapter;
import com.loanmanagement.marketplace.infrastructure.adapter.persistence.InMemoryMarketplaceIdempotencyStore;
import com.loanmanagement.marketplace.infrastructure.adapter.persistence.InMemoryMarketplaceMandatePolicy;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.DefaultJOSEObjectTypeVerifier;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.web.SecurityFilterChain;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Configuration
public class LendAcceptanceConfig {

    @Bean
    public ObjectMapper jackson2ObjectMapper() {
        return new ObjectMapper()
                .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    @Bean
    @Primary
    public Clock systemSecurityClock() {
        return Clock.systemUTC();
    }

    @Bean
    public MutableLendClock mutableLendClock() {
        return new MutableLendClock();
    }

    @Bean
    public ECKey acceptanceIssuerEcKey() {
        try {
            return new ECKeyGenerator(Curve.P_256)
                    .keyID("lend-acc-issuer-es256")
                    .algorithm(JWSAlgorithm.ES256)
                    .generate();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to generate issuer EC key", ex);
        }
    }

    @Bean
    public JWKSource<SecurityContext> acceptanceJwkSource(ECKey acceptanceIssuerEcKey) {
        return new ImmutableJWKSet<>(new JWKSet(acceptanceIssuerEcKey.toPublicJWK()));
    }

    @Bean
    @Primary
    public JwtDecoder acceptanceJwtDecoder(JWKSource<SecurityContext> acceptanceJwkSource) {
        DefaultJWTProcessor<SecurityContext> jwtProcessor = new DefaultJWTProcessor<>();
        jwtProcessor.setJWSTypeVerifier(new DefaultJOSEObjectTypeVerifier<>(
                JOSEObjectType.JWT,
                new JOSEObjectType("at+jwt"),
                null));
        jwtProcessor.setJWSKeySelector(new JWSVerificationKeySelector<>(
                JWSAlgorithm.ES256,
                acceptanceJwkSource));
        NimbusJwtDecoder decoder = new NimbusJwtDecoder(jwtProcessor);
        decoder.setJwtValidator(new org.springframework.security.oauth2.jwt.JwtTimestampValidator());
        return decoder;
    }

    @Bean
    @Primary
    public ResettableOfferSessionRepository resettableOfferSessionRepository() {
        return new ResettableOfferSessionRepository();
    }

    @Bean
    @Primary
    public ResettableDisbursementRepository resettableDisbursementRepository() {
        return new ResettableDisbursementRepository();
    }

    @Bean
    @Primary
    public ResettableBnplLimitRepository resettableBnplLimitRepository() {
        return new ResettableBnplLimitRepository();
    }

    @Bean
    @Primary
    public ResettableBnplPurchaseRepository resettableBnplPurchaseRepository() {
        return new ResettableBnplPurchaseRepository();
    }

    @Bean
    @Primary
    public FamilyWalletCreditPort postgresFamilyWalletCreditAdapter(LendCoreService lendCoreService) {
        return new PostgresFamilyWalletCreditAdapter(lendCoreService);
    }

    @Bean
    @Primary
    public LoanMarketplaceService lendAcceptanceMarketplaceService(
            @Value("${lend.acceptance.wiremock-url:http://localhost:8089}") String wiremockUrl,
            ObjectMapper objectMapper,
            ResettableOfferSessionRepository offerRepo,
            ResettableDisbursementRepository disbRepo,
            FamilyWalletCreditPort walletPort,
            KafkaMarketplaceOutboxAdapter outboxAdapter,
            InMemoryMarketplaceIdempotencyStore idempotencyStore,
            InMemoryMarketplaceMandatePolicy mandatePolicy,
            MutableLendClock mutableLendClock) {
        return new LoanMarketplaceService(
                List.of(
                        new WireMockPartnerBankAdapter(BankCode.GARANTI, wiremockUrl, objectMapper),
                        new WireMockPartnerBankAdapter(BankCode.YAPI_KREDI, wiremockUrl, objectMapper),
                        new WireMockPartnerBankAdapter(BankCode.ISBANK, wiremockUrl, objectMapper)),
                offerRepo,
                disbRepo,
                walletPort,
                outboxAdapter,
                idempotencyStore,
                mandatePolicy,
                mutableLendClock,
                15);
    }

    @Bean
    @Primary
    public InMemoryBnplCollectionLedger resettableBnplCollectionLedger() {
        return new InMemoryBnplCollectionLedger();
    }

    @Bean
    @Primary
    public MerchantBnplService lendAcceptanceBnplService(
            @Value("${lend.acceptance.wiremock-url:http://localhost:8089}") String wiremockUrl,
            ObjectMapper objectMapper,
            ResettableBnplLimitRepository limitRepo,
            ResettableBnplPurchaseRepository purchaseRepo,
            InMemoryBnplCollectionLedger collectionLedger,
            KafkaBnplOutboxAdapter outboxAdapter,
            MutableLendClock mutableLendClock) {
        return new MerchantBnplService(
                limitRepo,
                purchaseRepo,
                new WireMockBnplFundingAdapter(wiremockUrl, objectMapper),
                outboxAdapter,
                new InMemoryBnplIdempotencyStore(mutableLendClock),
                new InMemoryBnplMandatePolicy(10_000_000L, 50_000_000L),
                collectionLedger,
                org.springframework.transaction.support.TransactionOperations.withoutTransaction(),
                mutableLendClock,
                12,
                3);
    }

    @Bean
    public org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer acceptanceJsonMapperCustomizer() {
        return builder -> builder.disable(tools.jackson.databind.DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES);
    }

    @Bean
    @Order(30)
    public SecurityFilterChain lendCoreSecurityFilterChain(
            HttpSecurity http,
            JwtDecoder acceptanceJwtDecoder,
            tools.jackson.databind.ObjectMapper objectMapper) throws Exception {
        JwtGrantedAuthoritiesConverter authoritiesConverter = new JwtGrantedAuthoritiesConverter();
        authoritiesConverter.setAuthorityPrefix("SCOPE_");
        JwtAuthenticationConverter jwtAuthConverter = new JwtAuthenticationConverter();
        jwtAuthConverter.setJwtGrantedAuthoritiesConverter(authoritiesConverter);
        var tokenResolver = new com.loanmanagement.marketplace.infrastructure.adapter.in.web.security.DpopAwareBearerTokenResolver();
        org.springframework.security.web.AuthenticationEntryPoint entryPoint = (req, res, ex) -> {
            ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, ex.getMessage());
            pd.setTitle("UNAUTHORIZED");
            pd.setProperty("code", "UNAUTHORIZED");
            res.setStatus(HttpStatus.UNAUTHORIZED.value());
            res.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            objectMapper.writeValue(res.getOutputStream(), pd);
        };
        org.springframework.web.filter.OncePerRequestFilter jwtAuthFilter = new org.springframework.web.filter.OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(
                    jakarta.servlet.http.HttpServletRequest request,
                    jakarta.servlet.http.HttpServletResponse response,
                    jakarta.servlet.FilterChain filterChain) throws jakarta.servlet.ServletException, java.io.IOException {
                try {
                    String token = tokenResolver.resolve(request);
                    if (token != null) {
                        org.springframework.security.oauth2.jwt.Jwt jwt = acceptanceJwtDecoder.decode(token);
                        org.springframework.security.core.context.SecurityContextHolder.getContext()
                                .setAuthentication(jwtAuthConverter.convert(jwt));
                    }
                } catch (org.springframework.security.core.AuthenticationException ex) {
                    org.springframework.security.core.context.SecurityContextHolder.clearContext();
                    entryPoint.commence(request, response, ex);
                    return;
                } catch (org.springframework.security.oauth2.jwt.JwtException ex) {
                    org.springframework.security.core.context.SecurityContextHolder.clearContext();
                    entryPoint.commence(request, response,
                            new org.springframework.security.oauth2.server.resource.InvalidBearerTokenException(ex.getMessage(), ex));
                    return;
                }
                filterChain.doFilter(request, response);
            }
        };

        return http
                .securityMatcher(
                        "/api/v1/acceptance/**",
                        "/api/v1/wallets/**",
                        "/api/v1/credit-compliance/**",
                        "/api/v1/loans/**",
                        "/actuator/**")
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(eh -> eh.authenticationEntryPoint(entryPoint))
                .addFilterBefore(jwtAuthFilter, org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    public static final class ResettableOfferSessionRepository implements OfferSessionRepository {
        private final Map<String, LoanOfferSession> store = new ConcurrentHashMap<>();

        @Override
        public LoanOfferSession save(LoanOfferSession session) {
            store.put(session.getRequestId().getValue(), session);
            return session;
        }

        @Override
        public Optional<LoanOfferSession> findById(LoanRequestId requestId) {
            return Optional.ofNullable(store.get(requestId.getValue()));
        }

        @Override
        public List<LoanOfferSession> findAllOpen() {
            return List.copyOf(store.values());
        }

        public void clear() {
            store.clear();
        }
    }

    public static final class ResettableDisbursementRepository implements DisbursementRepository {
        private final Map<String, LoanDisbursement> store = new ConcurrentHashMap<>();

        @Override
        public LoanDisbursement save(LoanDisbursement disbursement) {
            store.put(disbursement.getDisbursementId(), disbursement);
            return disbursement;
        }

        @Override
        public Optional<LoanDisbursement> findByRequestIdAndOfferId(LoanRequestId requestId, OfferId offerId) {
            return store.values().stream()
                    .filter(d -> d.getRequestId().equals(requestId) && d.getOfferId().equals(offerId))
                    .findFirst();
        }

        public void clear() {
            store.clear();
        }
    }

    public static final class ResettableBnplLimitRepository implements BnplLimitRepository {
        private final Map<String, MerchantBnplLimit> store = new ConcurrentHashMap<>();

        @Override
        public MerchantBnplLimit save(MerchantBnplLimit limit) {
            store.put(limit.getLimitId().getValue(), limit);
            return limit;
        }

        @Override
        public Optional<MerchantBnplLimit> findById(BnplLimitId limitId) {
            return Optional.ofNullable(store.get(limitId.getValue()));
        }

        @Override
        public List<MerchantBnplLimit> findAll() {
            return List.copyOf(store.values());
        }

        public void clear() {
            store.clear();
        }
    }

    public static final class ResettableBnplPurchaseRepository implements BnplPurchaseRepository {
        private final Map<String, BnplPurchase> store = new ConcurrentHashMap<>();

        @Override
        public BnplPurchase save(BnplPurchase purchase) {
            store.put(purchase.getPurchaseId().getValue(), purchase);
            return purchase;
        }

        @Override
        public List<BnplPurchase> findAll() {
            return List.copyOf(store.values());
        }

        @Override
        public Optional<BnplPurchase> findById(BnplPurchaseId purchaseId) {
            return purchaseId == null ? Optional.empty() : Optional.ofNullable(store.get(purchaseId.getValue()));
        }

        @Override
        public List<BnplPurchase> findByLimitId(BnplLimitId limitId) {
            if (limitId == null) {
                return List.of();
            }
            return store.values().stream()
                    .filter(p -> limitId.equals(p.getLimitId()))
                    .toList();
        }

        public void clear() {
            store.clear();
        }
    }
}
