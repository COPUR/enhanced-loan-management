package com.loanmanagement.marketplace.application;

import com.loanmanagement.marketplace.application.command.AcceptOfferCommand;
import com.loanmanagement.marketplace.application.command.CreateOfferRequestCommand;
import com.loanmanagement.marketplace.application.exception.ConsentRequiredException;
import com.loanmanagement.marketplace.application.exception.HumanApprovalRequiredException;
import com.loanmanagement.marketplace.application.exception.IdempotencyConflictException;
import com.loanmanagement.marketplace.application.exception.MandateViolationException;
import com.loanmanagement.marketplace.application.exception.OfferExpiredException;
import com.loanmanagement.marketplace.application.exception.OfferSessionNotFoundException;
import com.loanmanagement.marketplace.application.exception.WalletDisbursementCompensationException;
import com.loanmanagement.marketplace.application.port.MarketplaceIdempotencyPort;
import com.loanmanagement.marketplace.application.port.MarketplaceMandatePort;
import com.loanmanagement.marketplace.application.port.MarketplaceOutboxMessage;
import com.loanmanagement.marketplace.application.port.MarketplaceOutboxPort;
import com.loanmanagement.marketplace.application.service.LoanMarketplaceService;
import com.loanmanagement.marketplace.application.view.DisbursementView;
import com.loanmanagement.marketplace.application.view.ExpirySweepView;
import com.loanmanagement.marketplace.application.view.OfferMarketplaceSessionView;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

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
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LoanMarketplaceServiceTest {

    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    private AtomicReference<Instant> nowRef;
    private Clock mutableClock;
    private InMemOfferRepo offerRepo;
    private InMemDisbRepo disbRepo;
    private InMemOutbox outbox;
    private InMemIdempotency idempotency;
    private StubMandatePort mandatePort;
    private StubWalletCreditPort walletPort;
    private List<String> returnedToLenderRefs;
    private LoanMarketplaceService service;

    @BeforeEach
    void setUp() {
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
        mandatePort = new StubMandatePort();
        walletPort = new StubWalletCreditPort();
        returnedToLenderRefs = new ArrayList<>();

        List<PartnerBankAdapterPort> banks = List.of(
                stubBank(BankCode.GARANTI, "Garanti BBVA", 3_600, false),
                stubBank(BankCode.YAPI_KREDI, "Yapi Kredi", 3_900, false),
                stubBank(BankCode.ISBANK, "Isbank", 4_200, true) // fails quote to verify partial scatter-gather resilience
        );
        service = new LoanMarketplaceService(
                banks, offerRepo, disbRepo, walletPort, outbox, idempotency, mandatePort, mutableClock, 15);
    }

    @Test
    void scattersGathersRanksOffersAndDisbursesToWalletWithHitlAndIdempotency() {
        OfferMarketplaceSessionView session = service.requestOffers(
                new CreateOfferRequestCommand("CUST-APP-1", "WAL-APP-1", 1_000_000L, "TRY", 12, true, false),
                "idem-mkt-req-00001",
                TRACEPARENT,
                "MND-LN-1");

        assertThat(session.offers()).hasSize(2);
        assertThat(session.offers().get(0).bankCode()).isEqualTo("GARANTI");
        assertThat(session.offers().get(1).bankCode()).isEqualTo("YAPI_KREDI");
        assertThat(outbox.messages).hasSize(2)
                .allSatisfy(m -> {
                    assertThat(m.ceType()).isEqualTo("evt.ln.offer.received.v1");
                    assertThat(m.ceSpecVersion()).isEqualTo("1.0");
                    assertThat(m.traceparent()).isEqualTo(TRACEPARENT);
                    assertThat(m.mandateId()).isEqualTo("MND-LN-1");
                });

        // Idempotent replay returns exact same session without extra outbox events
        OfferMarketplaceSessionView replayed = service.requestOffers(
                new CreateOfferRequestCommand("CUST-APP-1", "WAL-APP-1", 1_000_000L, "TRY", 12, true, false),
                "idem-mkt-req-00001",
                TRACEPARENT,
                "MND-LN-1");
        assertThat(replayed.requestId()).isEqualTo(session.requestId());
        assertThat(outbox.messages).hasSize(2);

        String bestOfferId = session.offers().getFirst().offerId();

        // HITL fail-closed when humanApproved == false
        assertThatThrownBy(() -> service.acceptOfferAndDisburse(
                session.requestId(),
                bestOfferId,
                new AcceptOfferCommand(false, "agent-only"),
                "idem-mkt-acc-hitl1",
                TRACEPARENT,
                "MND-LN-1"))
                .isInstanceOf(HumanApprovalRequiredException.class);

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
        assertThat(outbox.messages).extracting(MarketplaceOutboxMessage::ceType)
                .containsSubsequence("evt.ln.loan.disbursed.v1", "evt.wallet.credited.v1");
    }

    @Test
    void triggersCompensationSagaWhenWalletCreditFails() {
        OfferMarketplaceSessionView session = service.requestOffers(
                new CreateOfferRequestCommand("CUST-COMP-1", "WAL-CLOSED-9", 500_000L, "TRY", 6, true, false),
                "idem-mkt-req-comp1",
                TRACEPARENT,
                "MND-COMP");
        walletPort.failForWalletId = "WAL-CLOSED-9";

        assertThatThrownBy(() -> service.acceptOfferAndDisburse(
                session.requestId(),
                session.offers().getFirst().offerId(),
                new AcceptOfferCommand(true, "USR-HUMAN-2"),
                "idem-mkt-acc-comp1",
                TRACEPARENT,
                "MND-COMP"))
                .isInstanceOf(WalletDisbursementCompensationException.class)
                .hasMessageContaining("WAL-CLOSED-9");

        assertThat(returnedToLenderRefs).hasSize(1);
        assertThat(outbox.messages).extracting(MarketplaceOutboxMessage::ceType)
                .containsSubsequence(
                        "evt.ln.loan.disbursed.v1",
                        "wallet.credit.failed.v1",
                        "evt.ln.loan.disbursement-compensated.v1");
    }

    @Test
    void sweepsAndExpiresFifteenDayPreLimitOffersAndGuardsConsentMandateConflict() {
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
                null);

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
        mandatePort.revoked = true;
        assertThatThrownBy(() -> service.requestOffers(
                new CreateOfferRequestCommand("CUST-EXP-1", "WAL-EXP-1", 300_000L, "TRY", 6, true, false),
                "idem-mkt-req-rev01",
                TRACEPARENT,
                "MND-REVOKED"))
                .isInstanceOf(MandateViolationException.class);
        mandatePort.revoked = false;

        // Advance clock past 15 days
        nowRef.set(nowRef.get().plus(Duration.ofDays(15)).plusSeconds(5));
        ExpirySweepView sweep = service.expireStaleOffers("idem-mkt-sweep-001", TRACEPARENT);
        assertThat(sweep.expiredSessionsCount()).isEqualTo(1);
        assertThat(sweep.expiredOffersCount()).isEqualTo(2);

        assertThatThrownBy(() -> service.acceptOfferAndDisburse(
                session.requestId(),
                session.offers().getFirst().offerId(),
                new AcceptOfferCommand(true, "USR-LATE"),
                "idem-mkt-acc-late1",
                TRACEPARENT,
                null))
                .isInstanceOf(OfferExpiredException.class);

        assertThatThrownBy(() -> service.getOfferSession("REQ-MISSING"))
                .isInstanceOf(OfferSessionNotFoundException.class);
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

    private static final class StubMandatePort implements MarketplaceMandatePort {
        private boolean revoked;

        @Override
        public void verifyAllowed(String mandateId, String operation, long amountMinorUnits) {
            if (revoked) {
                throw new MandateViolationException("Mandate revoked: " + mandateId);
            }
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
}
