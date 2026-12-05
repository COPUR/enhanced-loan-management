package com.loanmanagement.bnpl.application;

import com.loanmanagement.bnpl.application.command.AssignBnplLimitCommand;
import com.loanmanagement.bnpl.application.command.CreateBnplPurchaseCommand;
import com.loanmanagement.bnpl.application.command.RunDueCollectionsCommand;
import com.loanmanagement.bnpl.application.exception.BnplLimitNotFoundException;
import com.loanmanagement.bnpl.application.exception.ConsentRequiredException;
import com.loanmanagement.bnpl.application.exception.IdempotencyConflictException;
import com.loanmanagement.bnpl.application.exception.InsufficientBnplLimitException;
import com.loanmanagement.bnpl.application.exception.MandateViolationException;
import com.loanmanagement.bnpl.application.port.BnplIdempotencyPort;
import com.loanmanagement.bnpl.application.port.BnplMandatePort;
import com.loanmanagement.bnpl.application.port.BnplOutboxMessage;
import com.loanmanagement.bnpl.application.port.BnplOutboxPort;
import com.loanmanagement.bnpl.application.service.MerchantBnplService;
import com.loanmanagement.bnpl.application.view.BnplLimitView;
import com.loanmanagement.bnpl.application.view.BnplPurchaseView;
import com.loanmanagement.bnpl.application.view.CollectionSweepView;
import com.loanmanagement.bnpl.domain.model.BnplFundingRail;
import com.loanmanagement.bnpl.domain.model.BnplLimitId;
import com.loanmanagement.bnpl.domain.model.BnplPurchase;
import com.loanmanagement.bnpl.domain.model.MerchantBnplLimit;
import com.loanmanagement.bnpl.domain.port.BnplFundingCollectionPort;
import com.loanmanagement.bnpl.domain.port.BnplLimitRepository;
import com.loanmanagement.bnpl.domain.port.BnplPurchaseRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MerchantBnplServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-05T09:00:00Z");
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    private InMemLimitRepo limitRepo;
    private InMemPurchaseRepo purchaseRepo;
    private InMemOutbox outbox;
    private InMemIdempotency idempotency;
    private StubMandatePort mandatePort;
    private StubFundingPort fundingPort;
    private MerchantBnplService service;

    @BeforeEach
    void setUp() {
        limitRepo = new InMemLimitRepo();
        purchaseRepo = new InMemPurchaseRepo();
        outbox = new InMemOutbox();
        idempotency = new InMemIdempotency();
        mandatePort = new StubMandatePort();
        fundingPort = new StubFundingPort();
        service = new MerchantBnplService(
                limitRepo,
                purchaseRepo,
                fundingPort,
                outbox,
                idempotency,
                mandatePort,
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC),
                12,
                3);
    }

    @Test
    void runsLimitPurchaseDueCollectionSuccessAndFailureWithIdempotency() {
        BnplLimitView limit = service.assignLimit(
                new AssignBnplLimitCommand("CUST-SVC-1", "MERCH-TR-1", 120_000L, "TRY", 12, true),
                "idem-bnpl-lim-0001",
                TRACEPARENT,
                "MND-BNPL-1");
        assertThat(limit.availableMinorUnits()).isEqualTo(120_000L);

        // Idempotent replay does not duplicate outbox event
        BnplLimitView replayed = service.assignLimit(
                new AssignBnplLimitCommand("CUST-SVC-1", "MERCH-TR-1", 120_000L, "TRY", 12, true),
                "idem-bnpl-lim-0001",
                TRACEPARENT,
                "MND-BNPL-1");
        assertThat(replayed.limitId()).isEqualTo(limit.limitId());
        assertThat(outbox.messages).hasSize(1);

        BnplPurchaseView purchase = service.createPurchase(
                new CreateBnplPurchaseCommand(
                        limit.limitId(), "ORD-BNPL-1", 60_000L, "TRY", 6,
                        BnplFundingRail.SAVED_CARD, "card-ref-1", LocalDate.of(2026, 12, 5)),
                "idem-bnpl-pur-0001",
                TRACEPARENT,
                "MND-BNPL-1");
        assertThat(purchase.schedule()).hasSize(6);
        assertThat(service.getLimit(limit.limitId()).availableMinorUnits()).isEqualTo(60_000L);

        // First due instalment collected on 2027-01-05
        CollectionSweepView collected = service.collectDueInstalments(
                new RunDueCollectionsCommand(LocalDate.of(2027, 1, 5)),
                "idem-bnpl-col-0001",
                TRACEPARENT,
                "MND-BNPL-1");
        assertThat(collected.collectedCount()).isEqualTo(1);
        assertThat(collected.collectedMinorUnits()).isEqualTo(10_000L);
        assertThat(service.getLimit(limit.limitId()).availableMinorUnits()).isEqualTo(70_000L);

        // Second due instalment fails on 2027-02-05 -> emits evt.bnpl.instalment.failed.v1
        fundingPort.failRef = "card-ref-1";
        CollectionSweepView failed = service.collectDueInstalments(
                new RunDueCollectionsCommand(LocalDate.of(2027, 2, 5)),
                "idem-bnpl-col-0002",
                TRACEPARENT,
                "MND-BNPL-1");
        assertThat(failed.failedCount()).isEqualTo(1);
        assertThat(outbox.messages).extracting(BnplOutboxMessage::ceType)
                .containsExactly(
                        "evt.bnpl.limit.assigned.v1",
                        "evt.bnpl.purchase.created.v1",
                        "evt.bnpl.instalment.collected.v1",
                        "evt.bnpl.instalment.failed.v1");
    }

    @Test
    void enforcesConsentMandateIdempotencyConflictAndLimitOverflow() {
        assertThatThrownBy(() -> service.assignLimit(
                new AssignBnplLimitCommand("C-NC", "M1", 10_000L, "TRY", 6, false),
                "idem-bnpl-nc-00001", TRACEPARENT, null))
                .isInstanceOf(ConsentRequiredException.class);

        BnplLimitView lim = service.assignLimit(
                new AssignBnplLimitCommand("C1", "M1", 10_000L, "TRY", 6, true),
                "idem-bnpl-conf-001", TRACEPARENT, null);

        assertThatThrownBy(() -> service.assignLimit(
                new AssignBnplLimitCommand("C2", "M1", 10_000L, "TRY", 6, true),
                "idem-bnpl-conf-001", TRACEPARENT, null))
                .isInstanceOf(IdempotencyConflictException.class);

        assertThatThrownBy(() -> service.createPurchase(
                new CreateBnplPurchaseCommand(lim.limitId(), "ORD-OVER", 50_000L, "TRY", 3,
                        BnplFundingRail.FAMILY_WALLET, "WAL-1", LocalDate.of(2026, 12, 5)),
                "idem-bnpl-over-001", TRACEPARENT, null))
                .isInstanceOf(InsufficientBnplLimitException.class);

        mandatePort.revoked = true;
        assertThatThrownBy(() -> service.assignLimit(
                new AssignBnplLimitCommand("C3", "M1", 10_000L, "TRY", 6, true),
                "idem-bnpl-rev-0001", TRACEPARENT, "MND-REVOKED"))
                .isInstanceOf(MandateViolationException.class);

        assertThatThrownBy(() -> service.getLimit("BNPL-MISSING"))
                .isInstanceOf(BnplLimitNotFoundException.class);
    }

    private static final class InMemLimitRepo implements BnplLimitRepository {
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
    }

    private static final class InMemPurchaseRepo implements BnplPurchaseRepository {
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
    }

    private static final class InMemOutbox implements BnplOutboxPort {
        private final List<BnplOutboxMessage> messages = new ArrayList<>();

        @Override
        public void enqueue(BnplOutboxMessage message) {
            messages.add(message);
        }
    }

    private static final class InMemIdempotency implements BnplIdempotencyPort {
        private record Entry(String hash, Object response) {}
        private final Map<String, Entry> entries = new ConcurrentHashMap<>();

        @Override
        public <T> Optional<T> findReplay(String key, String requestHash, Class<T> responseType) {
            Entry e = entries.get(key);
            if (e == null) {
                return Optional.empty();
            }
            if (!e.hash().equals(requestHash)) {
                throw new IdempotencyConflictException("Idempotency conflict: " + key);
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
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        }
    }

    private static final class StubMandatePort implements BnplMandatePort {
        private boolean revoked;

        @Override
        public void verifyAllowed(String mandateId, String operation, long amountMinorUnits) {
            if (revoked) {
                throw new MandateViolationException("Mandate revoked: " + mandateId);
            }
        }
    }

    private static final class StubFundingPort implements BnplFundingCollectionPort {
        private String failRef;

        @Override
        public String collectInstalment(BnplFundingRail rail, String fundingRef, String purchaseId,
                                        int instalmentNumber, long amountMinorUnits, String currency) {
            if (fundingRef.equals(failRef)) {
                throw new FundingCollectionException("RAIL_DECLINED", "Funding rail declined: " + fundingRef);
            }
            return "COL-" + purchaseId + "-" + instalmentNumber;
        }
    }
}
