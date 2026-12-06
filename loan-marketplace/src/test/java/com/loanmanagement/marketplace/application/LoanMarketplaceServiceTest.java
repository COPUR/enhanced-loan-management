package com.loanmanagement.marketplace.application;

import com.loanmanagement.marketplace.application.command.AcceptOfferCommand;
import com.loanmanagement.marketplace.application.command.CreateOfferRequestCommand;
import com.loanmanagement.marketplace.application.exception.ConsentRequiredException;
import com.loanmanagement.marketplace.application.exception.DisclosureRequiredException;
import com.loanmanagement.marketplace.application.exception.HumanApprovalRequiredException;
import com.loanmanagement.marketplace.application.exception.IdempotencyConflictException;
import com.loanmanagement.marketplace.application.exception.MandateViolationException;
import com.loanmanagement.marketplace.application.exception.OfferExpiredException;
import com.loanmanagement.marketplace.application.exception.OfferNotFoundException;
import com.loanmanagement.marketplace.application.exception.OfferSessionNotFoundException;
import com.loanmanagement.marketplace.application.exception.WalletDisbursementCompensationException;
import com.loanmanagement.marketplace.application.port.MarketplaceDisclosurePort;
import com.loanmanagement.marketplace.application.port.MarketplaceIdempotencyPort;
import com.loanmanagement.marketplace.application.port.MarketplaceMandatePort;
import com.loanmanagement.marketplace.application.port.MarketplaceOutboxMessage;
import com.loanmanagement.marketplace.application.port.MarketplaceOutboxPort;
import com.loanmanagement.marketplace.application.service.LoanMarketplaceService;
import com.loanmanagement.marketplace.application.view.DisbursementView;
import com.loanmanagement.marketplace.application.view.ExpirySweepView;
import com.loanmanagement.marketplace.application.view.OfferMarketplaceSessionView;
import com.loanmanagement.marketplace.contract.AsyncApiSchemaAssert;
import com.loanmanagement.marketplace.domain.model.BankCode;
import com.loanmanagement.marketplace.domain.model.LoanDisbursement;
import com.loanmanagement.marketplace.domain.model.LoanOfferSession;
import com.loanmanagement.marketplace.domain.model.LoanRequestId;
import com.loanmanagement.marketplace.domain.port.DisbursementRepository;
import com.loanmanagement.marketplace.domain.port.FamilyWalletCreditPort;
import com.loanmanagement.marketplace.domain.port.OfferSessionRepository;
import com.loanmanagement.marketplace.domain.port.PartnerBankAdapterPort;
import com.loanmanagement.marketplace.domain.port.PartnerBankApprovalResult;
import com.loanmanagement.marketplace.domain.port.PartnerBankQuote;
import com.loanmanagement.marketplace.infrastructure.adapter.in.web.LoanMarketplaceProblemAdvice;
import com.loanmanagement.marketplace.infrastructure.adapter.persistence.InMemoryMarketplaceMandatePolicy;
import com.loanmanagement.marketplace.infrastructure.adapter.persistence.NoopMarketplaceDisclosureAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class LoanMarketplaceServiceTest {

    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    private AtomicReference<Instant> nowRef;
    private Clock mutableClock;
    private InMemOfferRepo offerRepo;
    private InMemDisbRepo disbRepo;
    private InMemOutbox outbox;
    private InMemIdempotency idempotency;
    private TrackingMandatePort mandatePort;
    private StubWalletCreditPort walletPort;
    private List<String> returnedToLenderRefs;
    private AtomicInteger approveAndDisburseCalls;
    private LoanMarketplaceService service;
    private AsyncApiSchemaAssert asyncApiAssert;

    @BeforeEach
    void setUp() throws Exception {
        nowRef = new AtomicReference<>(Instant.parse("2026-12-05T08:00:00Z"));
        mutableClock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return nowRef.get();
            }
        };
        offerRepo = new InMemOfferRepo();
        disbRepo = new InMemDisbRepo();
        outbox = new InMemOutbox();
        idempotency = new InMemIdempotency();
        mandatePort = new TrackingMandatePort();
        walletPort = new StubWalletCreditPort();
        returnedToLenderRefs = new ArrayList<>();
        approveAndDisburseCalls = new AtomicInteger(0);
        asyncApiAssert = AsyncApiSchemaAssert.loadFromRepo();

        List<PartnerBankAdapterPort> banks = List.of(
                stubBank(BankCode.GARANTI, "Garanti BBVA", 3_600, false),
                stubBank(BankCode.YAPI_KREDI, "Yapi Kredi", 3_900, false),
                stubBank(BankCode.ISBANK, "Isbank", 4_200, true) // fails quote to verify partial scatter-gather resilience
        );
        service = new LoanMarketplaceService(
                banks, offerRepo, disbRepo, walletPort, outbox, idempotency, mandatePort, mutableClock, 15);
    }

    @Test
    void scattersGathersRanksOffersAndDisbursesToWalletWithHitlAndAsyncApiParity() throws Exception {
        OfferMarketplaceSessionView session = service.requestOffers(
                new CreateOfferRequestCommand("CUST-APP-1", "WAL-APP-1", 1_000_000L, "TRY", 12, true, false),
                "idem-mkt-req-00001",
                TRACEPARENT,
                "MND-LN-1");

        assertThat(session.offers()).hasSize(2);
        assertThat(session.offers().get(0).bankCode()).isEqualTo("GARANTI");
        assertThat(session.offers().get(1).bankCode()).isEqualTo("YAPI_KREDI");
        assertThat(outbox.messages).hasSize(2);
        for (MarketplaceOutboxMessage msg : outbox.messages) {
            assertThat(msg.ceType()).isEqualTo("evt.ln.offer.received.v1");
            asyncApiAssert.assertMatchesOutboxMessage(msg, true);
        }

        // Idempotent replay returns exact same session without extra outbox events
        OfferMarketplaceSessionView replayed = service.requestOffers(
                new CreateOfferRequestCommand("CUST-APP-1", "WAL-APP-1", 1_000_000L, "TRY", 12, true, false),
                "idem-mkt-req-00001",
                TRACEPARENT,
                "MND-LN-1");
        assertThat(replayed.requestId()).isEqualTo(session.requestId());
        assertThat(outbox.messages).hasSize(2);

        String bestOfferId = session.offers().getFirst().offerId();

        // HITL fail-closed when humanApproved == false without mutating dailySpend
        assertThatThrownBy(() -> service.acceptOfferAndDisburse(
                session.requestId(),
                bestOfferId,
                new AcceptOfferCommand(false, "agent-only"),
                "idem-mkt-acc-hitl1",
                TRACEPARENT,
                "MND-LN-1"))
                .isInstanceOf(HumanApprovalRequiredException.class);
        assertThat(mandatePort.currentDailySpend("MND-LN-1")).isZero();

        DisbursementView disbursement = service.acceptOfferAndDisburse(
                session.requestId(),
                bestOfferId,
                new AcceptOfferCommand(true, "USR-HUMAN-1"),
                "idem-mkt-acc-00001",
                TRACEPARENT,
                "MND-LN-1");
        assertThat(disbursement.amountMinorUnits()).isEqualTo(1_000_000L);
        assertThat(disbursement.walletId()).isEqualTo("WAL-APP-1");
        assertThat(walletPort.creditedWalletIds).containsExactly("WAL-APP-1");
        assertThat(mandatePort.currentDailySpend("MND-LN-1")).isEqualTo(1_000_000L);
        assertThat(outbox.messages).extracting(MarketplaceOutboxMessage::ceType)
                .containsSubsequence("evt.ln.loan.disbursed.v1", "evt.wallet.credited.v1");
        for (MarketplaceOutboxMessage msg : outbox.messages) {
            asyncApiAssert.assertMatchesOutboxMessage(msg, true);
        }

        // Replay of successful disbursement returns identical view without second bank call
        DisbursementView replayDisb = service.acceptOfferAndDisburse(
                session.requestId(),
                bestOfferId,
                new AcceptOfferCommand(true, "USR-HUMAN-1"),
                "idem-mkt-acc-00001",
                TRACEPARENT,
                "MND-LN-1");
        assertThat(replayDisb).isEqualTo(disbursement);
        assertThat(approveAndDisburseCalls.get()).isEqualTo(1);
    }

    @Test
    void triggersCompensationSagaPersistsIdempotent422ReplayAndReleasesDailySpend() throws Exception {
        OfferMarketplaceSessionView session = service.requestOffers(
                new CreateOfferRequestCommand("CUST-COMP-1", "WAL-CLOSED-\"9\n\t\\", 500_000L, "TRY", 6, true, false),
                "idem-mkt-req-comp1",
                null,
                "MND-COMP");
        walletPort.failForWalletId = "WAL-CLOSED-\"9\n\t\\";

        WalletDisbursementCompensationException firstEx = catchThrowableOfType(
                WalletDisbursementCompensationException.class,
                () -> service.acceptOfferAndDisburse(
                        session.requestId(),
                        session.offers().getFirst().offerId(),
                        new AcceptOfferCommand(true, "USR-HUMAN-2"),
                        "idem-mkt-acc-comp1",
                        null,
                        "MND-COMP"));

        assertThat(firstEx).isNotNull();
        assertThat(firstEx.getMessage()).contains("WAL-CLOSED-");
        assertThat(returnedToLenderRefs).hasSize(1);
        assertThat(approveAndDisburseCalls.get()).isEqualTo(1);
        assertThat(mandatePort.currentDailySpend("MND-COMP")).isZero();

        assertThat(outbox.messages).extracting(MarketplaceOutboxMessage::ceType)
                .doesNotContain("evt.ln.loan.disbursed.v1")
                .containsSubsequence(
                        "wallet.credit.failed.v1",
                        "evt.ln.loan.disbursement-compensated.v1");

        // Validate every outbox message payload & generated non-zero traceparent against AsyncAPI 3.0 schemas
        for (MarketplaceOutboxMessage msg : outbox.messages) {
            asyncApiAssert.assertMatchesOutboxMessage(msg, true);
        }
        int eventsCountAfterFirst = outbox.messages.size();

        // Retry with the exact same Idempotency-Key MUST replay 422 WITHOUT calling partner bank again
        WalletDisbursementCompensationException replayEx = catchThrowableOfType(
                WalletDisbursementCompensationException.class,
                () -> service.acceptOfferAndDisburse(
                        session.requestId(),
                        session.offers().getFirst().offerId(),
                        new AcceptOfferCommand(true, "USR-HUMAN-2"),
                        "idem-mkt-acc-comp1",
                        null,
                        "MND-COMP"));

        assertThat(replayEx).isNotNull();
        assertThat(replayEx.getDisbursementId()).isEqualTo(firstEx.getDisbursementId());
        assertThat(replayEx.getCompensationRef()).isEqualTo(firstEx.getCompensationRef());
        assertThat(approveAndDisburseCalls.get()).isEqualTo(1);
        assertThat(returnedToLenderRefs).hasSize(1);
        assertThat(outbox.messages).hasSize(eventsCountAfterFirst);
        assertThat(mandatePort.currentDailySpend("MND-COMP")).isZero();

        // Retry with a NEW Idempotency-Key MUST ALSO return the original 422 compensation without re-disbursing
        WalletDisbursementCompensationException newKeyRetryEx = catchThrowableOfType(
                WalletDisbursementCompensationException.class,
                () -> service.acceptOfferAndDisburse(
                        session.requestId(),
                        session.offers().getFirst().offerId(),
                        new AcceptOfferCommand(true, "USR-HUMAN-2"),
                        "idem-mkt-acc-comp2",
                        null,
                        "MND-COMP"));

        assertThat(newKeyRetryEx).isNotNull();
        assertThat(newKeyRetryEx.getDisbursementId()).isEqualTo(firstEx.getDisbursementId());
        assertThat(newKeyRetryEx.getCompensationRef()).isEqualTo(firstEx.getCompensationRef());
        assertThat(approveAndDisburseCalls.get()).isEqualTo(1);
        assertThat(returnedToLenderRefs).hasSize(1);
        assertThat(outbox.messages).hasSize(eventsCountAfterFirst);
        assertThat(mandatePort.currentDailySpend("MND-COMP")).isZero();

        // Reusing same Idempotency-Key with mismatched payload throws 409 conflict
        assertThatThrownBy(() -> service.acceptOfferAndDisburse(
                session.requestId(),
                session.offers().getFirst().offerId(),
                new AcceptOfferCommand(true, "USR-OTHER"),
                "idem-mkt-acc-comp1",
                null,
                "MND-COMP"))
                .isInstanceOf(IdempotencyConflictException.class);
    }

    @Test
    void sweepsAndExpiresFifteenDayPreLimitOffersAndGuardsConsentMandateConflictAndDailySpendOrder() throws Exception {
        assertThatThrownBy(() -> service.requestOffers(
                new CreateOfferRequestCommand("CUST-NC", "WAL-NC", 200_000L, "TRY", 6, false, false),
                "idem-mkt-noconsent",
                TRACEPARENT,
                null))
                .isInstanceOf(ConsentRequiredException.class);

        OfferMarketplaceSessionView session = service.requestOffers(
                new CreateOfferRequestCommand("CUST-EXP-1", "WAL-EXP-1", 300_000L, "TRY", 6, true, false),
                "idem-mkt-req-exp01",
                TRACEPARENT,
                "MND-ORDER");

        // Missing offer throws 404 before dailySpend mutation
        assertThatThrownBy(() -> service.acceptOfferAndDisburse(
                session.requestId(),
                "OFR-DOES-NOT-EXIST",
                new AcceptOfferCommand(true, "USR-TEST"),
                "idem-mkt-acc-miss1",
                TRACEPARENT,
                "MND-ORDER"))
                .isInstanceOf(OfferNotFoundException.class);
        assertThat(mandatePort.currentDailySpend("MND-ORDER")).isZero();

        // Reuse Idempotency-Key with different payload -> conflict
        assertThatThrownBy(() -> service.requestOffers(
                new CreateOfferRequestCommand("CUST-OTHER", "WAL-EXP-1", 300_000L, "TRY", 6, true, false),
                "idem-mkt-req-exp01",
                TRACEPARENT,
                null))
                .isInstanceOf(IdempotencyConflictException.class);

        // Short Idempotency-Key rejected
        assertThatThrownBy(() -> service.requestOffers(
                new CreateOfferRequestCommand("CUST-EXP-1", "WAL-EXP-1", 300_000L, "TRY", 6, true, false),
                "short",
                TRACEPARENT,
                null))
                .isInstanceOf(IllegalArgumentException.class);

        // Mandate revoked rejected
        mandatePort.revoke("MND-REVOKED");
        assertThatThrownBy(() -> service.requestOffers(
                new CreateOfferRequestCommand("CUST-EXP-1", "WAL-EXP-1", 300_000L, "TRY", 6, true, false),
                "idem-mkt-req-rev01",
                TRACEPARENT,
                "MND-REVOKED"))
                .isInstanceOf(MandateViolationException.class);

        // Advance clock past 15 days and verify LoanOfferExpired schema + non-zero traceparent when omitted
        nowRef.set(nowRef.get().plus(Duration.ofDays(15)).plusSeconds(5));
        ExpirySweepView sweep = service.expireStaleOffers("idem-mkt-sweep-001", "   ");
        assertThat(sweep.expiredSessionsCount()).isEqualTo(1);
        assertThat(sweep.expiredOffersCount()).isEqualTo(2);

        List<MarketplaceOutboxMessage> expiredMsgs = outbox.messages.stream()
                .filter(m -> "evt.ln.offer.expired.v1".equals(m.ceType()))
                .toList();
        assertThat(expiredMsgs).hasSize(2);
        for (MarketplaceOutboxMessage msg : expiredMsgs) {
            asyncApiAssert.assertMatchesOutboxMessage(msg, false);
        }

        assertThatThrownBy(() -> service.acceptOfferAndDisburse(
                session.requestId(),
                session.offers().getFirst().offerId(),
                new AcceptOfferCommand(true, "USR-LATE"),
                "idem-mkt-acc-late1",
                TRACEPARENT,
                "MND-ORDER"))
                .isInstanceOf(OfferExpiredException.class);
        assertThat(mandatePort.currentDailySpend("MND-ORDER")).isZero();

        assertThatThrownBy(() -> service.getOfferSession("REQ-MISSING"))
                .isInstanceOf(OfferSessionNotFoundException.class);
    }

    @Test
    void enforcesOpenApiInputConstraintsInService() {
        assertThatThrownBy(() -> service.requestOffers(
                new CreateOfferRequestCommand("AB", "WAL-1", 100_000L, "TRY", 6, true, false),
                "idem-mkt-val-00001", TRACEPARENT, null))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> service.requestOffers(
                new CreateOfferRequestCommand("CUST-1", "WAL-1", 9_999L, "TRY", 6, true, false),
                "idem-mkt-val-00002", TRACEPARENT, null))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> service.requestOffers(
                new CreateOfferRequestCommand("CUST-1", "WAL-1", 100_000L, "try", 6, true, false),
                "idem-mkt-val-00003", TRACEPARENT, null))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> service.requestOffers(
                new CreateOfferRequestCommand("CUST-1", "WAL-1", 100_000L, "TRY", 2, true, false),
                "idem-mkt-val-00004", TRACEPARENT, null))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> service.acceptOfferAndDisburse(
                "REQ-1", "OFR-1", new AcceptOfferCommand(true, "A"),
                "idem-mkt-val-00005", TRACEPARENT, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void commitsSpringTransactionOnExpiryAndCompensationButRollsBackOnUnexpectedRuntimeException() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext(TxProxyTestConfig.class)) {
            LoanMarketplaceService txService = ctx.getBean(LoanMarketplaceService.class);
            RecordingTransactionManager txManager = ctx.getBean(RecordingTransactionManager.class);
            @SuppressWarnings("unchecked")
            AtomicReference<Instant> clockRef = ctx.getBean("txClockRef", AtomicReference.class);
            StubWalletCreditPort txWallet = ctx.getBean(StubWalletCreditPort.class);

            OfferMarketplaceSessionView session = txService.requestOffers(
                    new CreateOfferRequestCommand("CUST-TX-1", "WAL-CLOSED-TX", 500_000L, "TRY", 6, true, false),
                    "idem-tx-req-00001", TRACEPARENT, "MND-TX");
            assertThat(txManager.commits).isEqualTo(1);
            assertThat(txManager.rollbacks).isZero();

            txWallet.failForWalletId = "WAL-CLOSED-TX";
            assertThatThrownBy(() -> txService.acceptOfferAndDisburse(
                    session.requestId(),
                    session.offers().getFirst().offerId(),
                    new AcceptOfferCommand(true, "USR-TX"),
                    "idem-tx-comp-0001",
                    TRACEPARENT,
                    "MND-TX"))
                    .isInstanceOf(WalletDisbursementCompensationException.class);
            assertThat(txManager.commits).isEqualTo(2);
            assertThat(txManager.rollbacks).isZero();

            OfferMarketplaceSessionView expSession = txService.requestOffers(
                    new CreateOfferRequestCommand("CUST-TX-2", "WAL-OK-TX", 500_000L, "TRY", 6, true, false),
                    "idem-tx-req-00002", TRACEPARENT, "MND-TX");
            assertThat(txManager.commits).isEqualTo(3);

            clockRef.set(clockRef.get().plus(Duration.ofDays(15)).plusSeconds(5));
            assertThatThrownBy(() -> txService.acceptOfferAndDisburse(
                    expSession.requestId(),
                    expSession.offers().getFirst().offerId(),
                    new AcceptOfferCommand(true, "USR-TX"),
                    "idem-tx-exp-00001",
                    TRACEPARENT,
                    "MND-TX"))
                    .isInstanceOf(OfferExpiredException.class);
            assertThat(txManager.commits).isEqualTo(4);
            assertThat(txManager.rollbacks).isZero();

            // Non-configured unchecked exception triggers rollback
            assertThatThrownBy(() -> txService.acceptOfferAndDisburse(
                    expSession.requestId(),
                    expSession.offers().getFirst().offerId(),
                    new AcceptOfferCommand(true, "A"),
                    "idem-tx-bad-00001",
                    TRACEPARENT,
                    "MND-TX"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(txManager.rollbacks).isEqualTo(1);
        }
    }

    @Configuration
    @EnableTransactionManagement
    static class TxProxyTestConfig {

        @Bean("txClockRef")
        AtomicReference<Instant> txClockRef() {
            return new AtomicReference<>(Instant.parse("2026-12-05T08:00:00Z"));
        }

        @Bean
        RecordingTransactionManager transactionManager() {
            return new RecordingTransactionManager();
        }

        @Bean
        StubWalletCreditPort stubWalletCreditPort() {
            return new StubWalletCreditPort();
        }

        @Bean
        LoanMarketplaceService loanMarketplaceService(
                AtomicReference<Instant> txClockRef,
                StubWalletCreditPort stubWalletCreditPort) {
            Clock clk = new Clock() {
                @Override
                public ZoneOffset getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(java.time.ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return txClockRef.get();
                }
            };
            PartnerBankAdapterPort bank = new PartnerBankAdapterPort() {
                @Override
                public BankCode bankCode() {
                    return BankCode.GARANTI;
                }

                @Override
                public PartnerBankQuote requestQuote(String customerRef, long amountMinorUnits, String currency, int termMonths) {
                    return new PartnerBankQuote(BankCode.GARANTI, "Garanti BBVA", amountMinorUnits, currency, termMonths, 3_600, 1_500, 1_500);
                }

                @Override
                public PartnerBankApprovalResult approveAndDisburse(String requestId, String offerId, String customerRef, long amountMinorUnits, String currency) {
                    return new PartnerBankApprovalResult("CH-TX-01", txClockRef.get());
                }

                @Override
                public String returnDisbursedFunds(String disbursementId, String bankChannelRef, long amountMinorUnits, String currency, String reasonCode) {
                    return "COMP-TX-" + disbursementId;
                }
            };
            return new LoanMarketplaceService(
                    List.of(bank),
                    new InMemOfferRepo(),
                    new InMemDisbRepo(),
                    stubWalletCreditPort,
                    new InMemOutbox(),
                    new InMemIdempotency(),
                    new TrackingMandatePort(),
                    clk,
                    15);
        }
    }

    private static final class RecordingTransactionManager extends AbstractPlatformTransactionManager {
        private int commits;
        private int rollbacks;

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            commits++;
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            rollbacks++;
        }
    }

    private PartnerBankAdapterPort stubBank(BankCode code, String name, int rateBps, boolean failQuote) {
        return new PartnerBankAdapterPort() {
            @Override
            public BankCode bankCode() {
                return code;
            }

            @Override
            public PartnerBankQuote requestQuote(String customerRef, long amountMinorUnits, String currency, int termMonths) {
                if (failQuote) {
                    throw new IllegalStateException("Simulated bank timeout: " + code);
                }
                return new PartnerBankQuote(code, name, amountMinorUnits, currency, termMonths, rateBps, 1_500, 1_500);
            }

            @Override
            public PartnerBankApprovalResult approveAndDisburse(String requestId, String offerId, String customerRef, long amountMinorUnits, String currency) {
                approveAndDisburseCalls.incrementAndGet();
                return new PartnerBankApprovalResult("CH-" + code.name() + "-01", Instant.now(mutableClock));
            }

            @Override
            public String returnDisbursedFunds(String disbursementId, String bankChannelRef, long amountMinorUnits, String currency, String reasonCode) {
                String compRef = "COMP-" + disbursementId;
                returnedToLenderRefs.add(compRef);
                return compRef;
            }
        };
    }

    private static final class InMemOfferRepo implements OfferSessionRepository {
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
            return store.values().stream()
                    .filter(s -> s.getStatus() == com.loanmanagement.marketplace.domain.model.OfferRequestStatus.OPEN)
                    .toList();
        }
    }

    private static final class InMemDisbRepo implements DisbursementRepository {
        private final Map<String, LoanDisbursement> store = new ConcurrentHashMap<>();

        @Override
        public LoanDisbursement save(LoanDisbursement disbursement) {
            store.put(disbursement.getDisbursementId(), disbursement);
            return disbursement;
        }

        @Override
        public Optional<LoanDisbursement> findByRequestIdAndOfferId(
                com.loanmanagement.marketplace.domain.model.LoanRequestId requestId,
                com.loanmanagement.marketplace.domain.model.OfferId offerId) {
            return store.values().stream()
                    .filter(d -> d.getRequestId().equals(requestId) && d.getOfferId().equals(offerId))
                    .findFirst();
        }
    }

    private static final class InMemOutbox implements MarketplaceOutboxPort {
        private final List<MarketplaceOutboxMessage> messages = new ArrayList<>();

        @Override
        public void enqueue(MarketplaceOutboxMessage message) {
            messages.add(message);
        }
    }

    private static final class InMemIdempotency implements MarketplaceIdempotencyPort {
        private record Entry(String hash, Object response) {}
        private final Map<String, Entry> entries = new ConcurrentHashMap<>();

        @Override
        public <T> Optional<T> findReplay(String key, String requestHash, Class<T> responseType) {
            Entry e = entries.get(key);
            if (e == null) {
                return Optional.empty();
            }
            if (!e.hash().equals(requestHash)) {
                throw new IdempotencyConflictException("Idempotency-Key conflict: " + key);
            }
            return Optional.of(responseType.cast(e.response()));
        }

        @Override
        public void save(String key, String requestHash, Object response) {
            entries.putIfAbsent(key, new Entry(requestHash, response));
        }

        @Override
        public String hashPayload(String canonicalPayload) {
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256")
                        .digest(canonicalPayload.getBytes(StandardCharsets.UTF_8));
                return HexFormat.of().formatHex(digest);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private static final class TrackingMandatePort implements MarketplaceMandatePort {
        private final InMemoryMarketplaceMandatePolicy delegate = new InMemoryMarketplaceMandatePolicy();

        void revoke(String mandateId) {
            delegate.revoke(mandateId);
        }

        long currentDailySpend(String mandateId) {
            return delegate.currentDailySpend(mandateId);
        }

        @Override
        public void verifyAllowed(String mandateId, String operation, long amountMinorUnits) {
            delegate.verifyAllowed(mandateId, operation, amountMinorUnits);
        }

        @Override
        public void releaseSpend(String mandateId, String operation, long amountMinorUnits) {
            delegate.releaseSpend(mandateId, operation, amountMinorUnits);
        }
    }

    private static final class StubWalletCreditPort implements FamilyWalletCreditPort {
        private String failForWalletId;
        private final List<String> creditedWalletIds = new ArrayList<>();

        @Override
        public void creditDisbursedLoan(String walletId, String disbursementId, long amountMinorUnits, String currency) {
            if (walletId.equals(failForWalletId)) {
                throw new WalletCreditException("WALLET_CLOSED_OR_FROZEN", "Target wallet is closed: " + walletId);
            }
            creditedWalletIds.add(walletId);
        }
    }

    @Test
    void enforcesDisclosurePortAndMapsDisclosureRequiredTo422() {
        MarketplaceDisclosurePort rejectingPort = (reqId, offId, cust, ccy, prin, term, rate) -> {
            throw new DisclosureRequiredException("Pre-contract KFS disclosure required");
        };
        LoanMarketplaceService gatedService = new LoanMarketplaceService(
                List.of(stubBank(BankCode.GARANTI, "Garanti BBVA", 3_600, false)),
                offerRepo,
                disbRepo,
                walletPort,
                outbox,
                idempotency,
                mandatePort,
                mutableClock,
                15,
                rejectingPort);

        OfferMarketplaceSessionView session = gatedService.requestOffers(
                new CreateOfferRequestCommand("CUST-DISC-1", "WAL-DISC-1", 1_000_000L, "TRY", 12, true, false),
                "idem-disc-req-0001",
                TRACEPARENT,
                "MND-DISC-1");
        String bestOfferId = session.offers().getFirst().offerId();

        assertThatThrownBy(() -> gatedService.acceptOfferAndDisburse(
                session.requestId(),
                bestOfferId,
                new AcceptOfferCommand(true, "human-disc"),
                "idem-disc-acc-0001",
                TRACEPARENT,
                "MND-DISC-1"))
                .isInstanceOf(DisclosureRequiredException.class)
                .hasMessageContaining("disclosure");
        assertThat(mandatePort.currentDailySpend("MND-DISC-1")).isZero();
        assertThat(walletPort.creditedWalletIds).isEmpty();

        new NoopMarketplaceDisclosureAdapter().verifyDisclosurePresent(
                session.requestId(), bestOfferId, "CUST-DISC-1", "TRY", 1_000_000L, 12, 3_600);
        var problem = new LoanMarketplaceProblemAdvice()
                .handleDisclosureRequired(new DisclosureRequiredException("KFS required"));
        assertThat(problem.getStatusCode().value()).isEqualTo(422);
        assertThat(problem.getBody().getProperties()).containsEntry("code", "DISCLOSURE_REQUIRED");
    }
}
