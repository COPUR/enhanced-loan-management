package com.loanmanagement.bnpl.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.bnpl.application.command.AssignBnplLimitCommand;
import com.loanmanagement.bnpl.application.command.CreateBnplPurchaseCommand;
import com.loanmanagement.bnpl.application.command.RunDueCollectionsCommand;
import com.loanmanagement.bnpl.application.command.UpdateBnplFundingSourceCommand;
import com.loanmanagement.bnpl.application.exception.BnplLimitNotFoundException;
import com.loanmanagement.bnpl.application.exception.BnplPurchaseNotFoundException;
import com.loanmanagement.bnpl.application.exception.ConcurrentCollectionException;
import com.loanmanagement.bnpl.application.exception.ConsentRequiredException;
import com.loanmanagement.bnpl.application.exception.DunningRetryConflictException;
import com.loanmanagement.bnpl.application.exception.IdempotencyConflictException;
import com.loanmanagement.bnpl.application.exception.InsufficientBnplLimitException;
import com.loanmanagement.bnpl.application.exception.MandateViolationException;
import com.loanmanagement.bnpl.application.port.BnplIdempotencyPort;
import com.loanmanagement.bnpl.application.port.BnplMandatePort;
import com.loanmanagement.bnpl.application.port.BnplOutboxMessage;
import com.loanmanagement.bnpl.application.port.BnplOutboxPort;
import com.loanmanagement.bnpl.application.service.MerchantBnplService;
import com.loanmanagement.bnpl.application.view.BnplInstalmentView;
import com.loanmanagement.bnpl.application.view.BnplLimitView;
import com.loanmanagement.bnpl.application.view.BnplPurchaseView;
import com.loanmanagement.bnpl.application.view.CollectionSweepView;
import com.loanmanagement.bnpl.domain.model.BnplFundingRail;
import com.loanmanagement.bnpl.domain.model.BnplInstalmentStatus;
import com.loanmanagement.bnpl.domain.model.BnplLimitId;
import com.loanmanagement.bnpl.domain.model.BnplPurchase;
import com.loanmanagement.bnpl.domain.model.MerchantBnplLimit;
import com.loanmanagement.bnpl.domain.port.BnplFundingCollectionPort;
import com.loanmanagement.bnpl.domain.port.BnplLimitRepository;
import com.loanmanagement.bnpl.domain.port.BnplPurchaseRepository;
import com.loanmanagement.bnpl.infrastructure.adapter.outbox.KafkaBnplOutboxAdapter;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplIdempotencyStore;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplMandatePolicy;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.kafka.core.KafkaTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

class MerchantBnplServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-05T09:00:00Z");
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final ObjectMapper JSON = new ObjectMapper();

    private InMemLimitRepo limitRepo;
    private InMemPurchaseRepo purchaseRepo;
    private InMemOutbox outbox;
    private InMemIdempotency idempotency;
    private StubMandatePort mandatePort;
    private StubFundingPort fundingPort;
    private MutableClock clock;
    private MerchantBnplService service;

    @BeforeEach
    void setUp() {
        limitRepo = new InMemLimitRepo();
        purchaseRepo = new InMemPurchaseRepo();
        outbox = new InMemOutbox();
        clock = new MutableClock(FIXED_NOW);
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
                clock,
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

    @Test
    void enforcesRetryBackoffSameDaySkipBeforeNextRetryAtUtcAndCollectsAfterBackoffWindow() {
        BnplLimitView limit = service.assignLimit(
                new AssignBnplLimitCommand("CUST-RETRY", "MERCH-R1", 100_000L, "TRY", 4, true),
                "idem-retry-lim-01", TRACEPARENT, "MND-RETRY-1");
        service.createPurchase(
                new CreateBnplPurchaseCommand(
                        limit.limitId(), "ORD-RETRY-1", 40_000L, "TRY", 2,
                        BnplFundingRail.SAVED_CARD, "card-retry-1", LocalDate.of(2026, 12, 5)),
                "idem-retry-pur-01", TRACEPARENT, "MND-RETRY-1");

        // Advance to due date 2027-01-05 09:00Z -> fail once -> RETRY_PENDING with nextRetryAtUtc = 2027-01-06 09:00Z
        clock.set(Instant.parse("2027-01-05T09:00:00Z"));
        fundingPort.failRef = "card-retry-1";
        CollectionSweepView firstSweep = service.collectDueInstalments(
                new RunDueCollectionsCommand(LocalDate.of(2027, 1, 5)),
                "idem-retry-col-01", TRACEPARENT, "MND-RETRY-1");
        assertThat(firstSweep.dueEvaluatedCount()).isEqualTo(1);
        assertThat(firstSweep.failedCount()).isEqualTo(1);
        assertThat(purchaseRepo.findAll().getFirst().getSchedule().getFirst().getStatus())
                .isEqualTo(BnplInstalmentStatus.RETRY_PENDING);
        assertThat(purchaseRepo.findAll().getFirst().getSchedule().getFirst().getRetryAttempt()).isEqualTo(1);

        // Same-day rerun with a DIFFERENT idempotency key must skip RETRY_PENDING before nextRetryAtUtc
        clock.set(Instant.parse("2027-01-05T15:00:00Z"));
        CollectionSweepView sameDayRerun = service.collectDueInstalments(
                new RunDueCollectionsCommand(LocalDate.of(2027, 1, 5)),
                "idem-retry-col-02", TRACEPARENT, "MND-RETRY-1");
        assertThat(sameDayRerun.dueEvaluatedCount()).isZero();
        assertThat(sameDayRerun.failedCount()).isZero();
        assertThat(purchaseRepo.findAll().getFirst().getSchedule().getFirst().getRetryAttempt()).isEqualTo(1);
        assertThat(purchaseRepo.findAll().getFirst().getSchedule().getFirst().getStatus())
                .isEqualTo(BnplInstalmentStatus.RETRY_PENDING);

        // Advance to 2027-01-06 09:00Z (>= nextRetryAtUtc) and allow recovery -> collected
        clock.set(Instant.parse("2027-01-06T09:00:00Z"));
        fundingPort.failRef = null;
        CollectionSweepView recoveredSweep = service.collectDueInstalments(
                new RunDueCollectionsCommand(LocalDate.of(2027, 1, 5)),
                "idem-retry-col-03", TRACEPARENT, "MND-RETRY-1");
        assertThat(recoveredSweep.dueEvaluatedCount()).isEqualTo(1);
        assertThat(recoveredSweep.collectedCount()).isEqualTo(1);
        assertThat(purchaseRepo.findAll().getFirst().getSchedule().getFirst().getStatus())
                .isEqualTo(BnplInstalmentStatus.COLLECTED);
    }

    @Test
    void enforces24HourIdempotencyTtlMandateIdAndCanonicalJsonInFingerprint() {
        InMemoryBnplIdempotencyStore realIdempotency = new InMemoryBnplIdempotencyStore(clock);
        MerchantBnplService realIdemService = new MerchantBnplService(
                limitRepo, purchaseRepo, fundingPort, outbox, realIdempotency, mandatePort, clock, 12, 3);

        BnplLimitView first = realIdemService.assignLimit(
                new AssignBnplLimitCommand("CUST-TTL", "M-TTL", 50_000L, "TRY", 6, true),
                "idem-ttl-key-0001", TRACEPARENT, "MND-TTL-1");

        // Same key with different mandateId must raise IdempotencyConflictException
        assertThatThrownBy(() -> realIdemService.assignLimit(
                new AssignBnplLimitCommand("CUST-TTL", "M-TTL", 50_000L, "TRY", 6, true),
                "idem-ttl-key-0001", TRACEPARENT, "MND-TTL-2"))
                .isInstanceOf(IdempotencyConflictException.class);

        // Canonical JSON avoids "|" boundary collision ("a|b"+"c" != "a"+"b|c")
        realIdemService.assignLimit(
                new AssignBnplLimitCommand("CUST|A", "MERCH-B", 50_000L, "TRY", 6, true),
                "idem-delim-key-001", TRACEPARENT, "MND-DELIM");
        assertThatThrownBy(() -> realIdemService.assignLimit(
                new AssignBnplLimitCommand("CUST", "A|MERCH-B", 50_000L, "TRY", 6, true),
                "idem-delim-key-001", TRACEPARENT, "MND-DELIM"))
                .isInstanceOf(IdempotencyConflictException.class);

        // Replay just before 24h still hits cached response
        clock.advance(Duration.ofHours(24).minusSeconds(1));
        BnplLimitView beforeExpiry = realIdemService.assignLimit(
                new AssignBnplLimitCommand("CUST-TTL", "M-TTL", 50_000L, "TRY", 6, true),
                "idem-ttl-key-0001", TRACEPARENT, "MND-TTL-1");
        assertThat(beforeExpiry.limitId()).isEqualTo(first.limitId());

        // At 24h TTL boundary, old entry expires and key can be reused safely
        clock.advance(Duration.ofSeconds(1));
        BnplLimitView afterExpiry = realIdemService.assignLimit(
                new AssignBnplLimitCommand("CUST-TTL-2", "M-TTL", 80_000L, "TRY", 6, true),
                "idem-ttl-key-0001", TRACEPARENT, "MND-TTL-1");
        assertThat(afterExpiry.limitId()).isNotEqualTo(first.limitId());
        assertThat(afterExpiry.approvedLimitMinorUnits()).isEqualTo(80_000L);
    }

    @Test
    void failingPurchaseNeverMutatesMandateDailySpendBeforeDomainChecks() {
        InMemoryBnplMandatePolicy realPolicy = new InMemoryBnplMandatePolicy(10_000_000L, 150_000L);
        MerchantBnplService policyService = new MerchantBnplService(
                limitRepo, purchaseRepo, fundingPort, outbox, idempotency, realPolicy, clock, 12, 3);

        BnplLimitView smallLimit = policyService.assignLimit(
                new AssignBnplLimitCommand("CUST-SPEND", "M-SPEND", 50_000L, "TRY", 6, true),
                "idem-spend-lim-01", TRACEPARENT, "MND-SPEND");

        // 404 limit not found
        assertThatThrownBy(() -> policyService.createPurchase(
                new CreateBnplPurchaseCommand("BNPL-NOPE", "ORD-404", 120_000L, "TRY", 2,
                        BnplFundingRail.FAMILY_WALLET, "WAL-1", LocalDate.of(2026, 12, 5)),
                "idem-spend-404-01", TRACEPARENT, "MND-SPEND"))
                .isInstanceOf(BnplLimitNotFoundException.class);

        // 422 insufficient limit for 120_000 > 50_000
        assertThatThrownBy(() -> policyService.createPurchase(
                new CreateBnplPurchaseCommand(smallLimit.limitId(), "ORD-422", 120_000L, "TRY", 2,
                        BnplFundingRail.FAMILY_WALLET, "WAL-1", LocalDate.of(2026, 12, 5)),
                "idem-spend-422-01", TRACEPARENT, "MND-SPEND"))
                .isInstanceOf(InsufficientBnplLimitException.class);

        // 400 currency mismatch
        assertThatThrownBy(() -> policyService.createPurchase(
                new CreateBnplPurchaseCommand(smallLimit.limitId(), "ORD-400", 20_000L, "USD", 2,
                        BnplFundingRail.FAMILY_WALLET, "WAL-1", LocalDate.of(2026, 12, 5)),
                "idem-spend-400-01", TRACEPARENT, "MND-SPEND"))
                .isInstanceOf(IllegalArgumentException.class);

        // Subsequent valid purchase of 140_000 against 150_000 daily cap MUST succeed
        BnplLimitView largeLimit = policyService.assignLimit(
                new AssignBnplLimitCommand("CUST-SPEND", "M-SPEND", 200_000L, "TRY", 6, true),
                "idem-spend-lim-02", TRACEPARENT, "MND-SPEND");
        BnplPurchaseView ok = policyService.createPurchase(
                new CreateBnplPurchaseCommand(largeLimit.limitId(), "ORD-OK", 140_000L, "TRY", 2,
                        BnplFundingRail.FAMILY_WALLET, "WAL-1", LocalDate.of(2026, 12, 5)),
                "idem-spend-ok-001", TRACEPARENT, "MND-SPEND");
        assertThat(ok.principalMinorUnits()).isEqualTo(140_000L);

        // Only 10_000 remains in daily cap -> 20_000 violates daily cap
        assertThatThrownBy(() -> policyService.createPurchase(
                new CreateBnplPurchaseCommand(largeLimit.limitId(), "ORD-CAP", 20_000L, "TRY", 2,
                        BnplFundingRail.FAMILY_WALLET, "WAL-1", LocalDate.of(2026, 12, 5)),
                "idem-spend-cap-01", TRACEPARENT, "MND-SPEND"))
                .isInstanceOf(MandateViolationException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void isolatesPerInstalmentErrorsGuardsConcurrentSweepsSavesBeforeOutboxAndGeneratesNonZeroTraceparent() throws Exception {
        // 1. Concurrent sweep rejection & per-instalment runtime failure isolation
        AtomicReference<MerchantBnplService> serviceRef = new AtomicReference<>();
        AtomicInteger callCount = new AtomicInteger();
        BnplFundingCollectionPort trickyFunding = (rail, fundingRef, purchaseId, num, amt, ccy) -> {
            if (callCount.incrementAndGet() == 1) {
                // Simulate concurrent sweep re-entry while first sweep is active
                assertThatThrownBy(() -> serviceRef.get().collectDueInstalments(
                        new RunDueCollectionsCommand(LocalDate.of(2027, 1, 5)),
                        "idem-conc-sweep-2", TRACEPARENT, null))
                        .isInstanceOf(ConcurrentCollectionException.class);
                throw new IllegalStateException("Transient rail transport failure");
            }
            return "COL-OK-" + num;
        };

        MerchantBnplService isolatedService = new MerchantBnplService(
                limitRepo, purchaseRepo, trickyFunding, outbox, idempotency, mandatePort, clock, 12, 3);
        serviceRef.set(isolatedService);

        BnplLimitView lim = isolatedService.assignLimit(
                new AssignBnplLimitCommand("CUST-\"ISO\"\\1\nL", "MERCH-ISO", 200_000L, "TRY", 4, true),
                "idem-iso-lim-0001", null, "MND-ISO");

        // Verify null traceparent auto-generates non-zero W3C traceparent and Jackson handles special chars
        BnplOutboxMessage limitMsg = outbox.messages.getFirst();
        assertThat(limitMsg.traceparent())
                .matches("^00-(?!0{32})[0-9a-f]{32}-(?!0{16})[0-9a-f]{16}-[0-9a-f]{2}$");
        JsonNode limitPayload = JSON.readTree(limitMsg.payloadJson());
        assertThat(limitPayload.get("customerRef").asText()).isEqualTo("CUST-\"ISO\"\\1\nL");

        // All-zero traceparent must fail closed
        assertThatThrownBy(() -> isolatedService.assignLimit(
                new AssignBnplLimitCommand("CUST-BADTP", "M1", 10_000L, "TRY", 4, true),
                "idem-bad-tp-00001", "00-00000000000000000000000000000000-0000000000000001-01", null))
                .isInstanceOf(IllegalArgumentException.class);

        isolatedService.createPurchase(
                new CreateBnplPurchaseCommand(lim.limitId(), "ORD-ISO-1", 20_000L, "TRY", 2,
                        BnplFundingRail.SAVED_CARD, "card-1", LocalDate.of(2026, 12, 5)),
                "idem-iso-pur-0001", TRACEPARENT, null);
        isolatedService.createPurchase(
                new CreateBnplPurchaseCommand(lim.limitId(), "ORD-ISO-2", 20_000L, "TRY", 2,
                        BnplFundingRail.FAMILY_WALLET, "wal-2", LocalDate.of(2026, 12, 5)),
                "idem-iso-pur-0002", TRACEPARENT, null);

        outbox.messages.clear();
        outbox.relayedCount = 0;
        CollectionSweepView sweep = isolatedService.collectDueInstalments(
                new RunDueCollectionsCommand(LocalDate.of(2027, 1, 5)),
                "idem-iso-col-0001", TRACEPARENT, null);
        assertThat(sweep.dueEvaluatedCount()).isEqualTo(2);
        assertThat(sweep.collectedCount()).isEqualTo(1);
        assertThat(sweep.failedCount()).isEqualTo(1);
        assertThat(outbox.relayedCount).isEqualTo(1);

        // 2. Kafka relay failure must NOT abort persistence or idempotency, and keeps outbox record pending for retry
        KafkaTemplate<String, String> flakyKafka = Mockito.mock(KafkaTemplate.class);
        when(flakyKafka.send(any(ProducerRecord.class)))
                .thenThrow(new IllegalStateException("Kafka broker unavailable"))
                .thenReturn(CompletableFuture.completedFuture(null));
        KafkaBnplOutboxAdapter realOutbox = new KafkaBnplOutboxAdapter(flakyKafka);
        InMemoryBnplIdempotencyStore realIdem = new InMemoryBnplIdempotencyStore(clock);
        MerchantBnplService kafkaResilientService = new MerchantBnplService(
                new InMemLimitRepo(), new InMemPurchaseRepo(), fundingPort, realOutbox, realIdem, mandatePort, clock, 12, 3);

        BnplLimitView persisted = kafkaResilientService.assignLimit(
                new AssignBnplLimitCommand("CUST-KFK", "M-KFK", 30_000L, "TRY", 4, true),
                "idem-kafka-fail-01", TRACEPARENT, "MND-KFK");
        assertThat(realOutbox.pendingSnapshot()).hasSize(1);
        assertThat(kafkaResilientService.getLimit(persisted.limitId()).limitId()).isEqualTo(persisted.limitId());

        // Subsequent relay drains pending message once broker recovers
        realOutbox.relayPending();
        assertThat(realOutbox.pendingSnapshot()).isEmpty();
    }

    @Test
    void enforcesSingleCollectionAcrossNewIdempotencyKeysAndImmediateDunningRecoveryOnCardUpdate() {
        BnplLimitView limit = service.assignLimit(
                new AssignBnplLimitCommand("CUST-J4-1", "MERCH-HB-01", 600_000L, "TRY", 12, true),
                "idem-j4-lim-00001", TRACEPARENT, "MND-J4");

        // Purchase with declined card keeps available limit 480_000L and puts instalment 1 in dunning
        fundingPort.failRef = "card-declined-j4";
        BnplPurchaseView dunningPurchase = service.createPurchase(
                new CreateBnplPurchaseCommand(
                        limit.limitId(), "ORD-J4-DUN", 120_000L, "TRY", 6,
                        BnplFundingRail.SAVED_CARD, "card-declined-j4", LocalDate.of(2026, 12, 5)),
                "idem-j4-pur-00001", TRACEPARENT, "MND-J4");
        assertThat(service.getLimit(limit.limitId()).availableMinorUnits()).isEqualTo(480_000L);

        clock.set(Instant.parse("2027-01-05T09:00:00Z"));
        CollectionSweepView failSweep = service.collectDueInstalments(
                new RunDueCollectionsCommand(LocalDate.of(2027, 1, 5)),
                "idem-j4-col-00001", TRACEPARENT, "MND-J4");
        assertThat(failSweep.failedCount()).isEqualTo(1);
        assertThat(service.getLimit(limit.limitId()).availableMinorUnits()).isEqualTo(480_000L);
        assertThat(service.getPurchase(dunningPurchase.purchaseId()).schedule().getFirst().status())
                .isEqualTo(BnplInstalmentStatus.RETRY_PENDING);
        assertThat(service.listPurchases("CUST-J4-1", null).items()).hasSize(1);

        // Update card and immediately run dunning retry without waiting +1 day
        BnplPurchaseView updated = service.updateFundingSource(
                dunningPurchase.purchaseId(),
                new UpdateBnplFundingSourceCommand(BnplFundingRail.SAVED_CARD, "card-valid-j4-new"),
                "idem-j4-upd-00001", TRACEPARENT, "MND-J4");
        assertThat(updated.fundingRef()).isEqualTo("card-valid-j4-new");

        CollectionSweepView retrySweep = service.retryDunning(
                dunningPurchase.purchaseId(), "idem-j4-ret-00001", TRACEPARENT, "MND-J4");
        assertThat(retrySweep.collectedCount()).isEqualTo(1);
        assertThat(service.getLimit(limit.limitId()).availableMinorUnits()).isEqualTo(500_000L);
        assertThat(service.getPurchase(dunningPurchase.purchaseId()).schedule().getFirst().status())
                .isEqualTo(BnplInstalmentStatus.COLLECTED);

        // Re-run due collections with a NEW Idempotency-Key -> zero duplicate collections
        CollectionSweepView rerunSweep = service.collectDueInstalments(
                new RunDueCollectionsCommand(LocalDate.of(2027, 1, 5)),
                "idem-j4-col-00002", TRACEPARENT, "MND-J4");
        assertThat(rerunSweep.dueEvaluatedCount()).isZero();
        assertThat(rerunSweep.collectedCount()).isZero();
        assertThat(service.getLimit(limit.limitId()).availableMinorUnits()).isEqualTo(500_000L);

        // No remaining RETRY_PENDING -> 409 DunningRetryConflictException; missing purchase -> 404
        assertThatThrownBy(() -> service.retryDunning(
                dunningPurchase.purchaseId(), "idem-j4-ret-00002", TRACEPARENT, "MND-J4"))
                .isInstanceOf(DunningRetryConflictException.class);
        assertThatThrownBy(() -> service.getPurchase("PUR-MISSING"))
                .isInstanceOf(BnplPurchaseNotFoundException.class);
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        MutableClock(Instant initial) {
            this.instant = initial;
        }

        void set(Instant next) {
            this.instant = next;
        }

        void advance(Duration delta) {
            this.instant = this.instant.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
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

        @Override
        public List<MerchantBnplLimit> findAll() {
            return List.copyOf(store.values());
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
        private int relayedCount;

        @Override
        public void enqueue(BnplOutboxMessage message) {
            messages.add(message);
        }

        @Override
        public void relayPending() {
            relayedCount++;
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
