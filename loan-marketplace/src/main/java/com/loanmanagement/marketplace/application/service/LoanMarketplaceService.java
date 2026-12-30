package com.loanmanagement.marketplace.application.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.loanmanagement.marketplace.application.command.AcceptOfferCommand;
import com.loanmanagement.marketplace.application.command.CreateOfferRequestCommand;
import com.loanmanagement.marketplace.application.exception.ConsentRequiredException;
import com.loanmanagement.marketplace.application.exception.DisclosureRequiredException;
import com.loanmanagement.marketplace.application.exception.HumanApprovalRequiredException;
import com.loanmanagement.marketplace.application.exception.OfferConflictException;
import com.loanmanagement.marketplace.application.exception.OfferExpiredException;
import com.loanmanagement.marketplace.application.exception.OfferNotFoundException;
import com.loanmanagement.marketplace.application.exception.OfferSessionNotFoundException;
import com.loanmanagement.marketplace.application.exception.WalletDisbursementCompensationException;
import com.loanmanagement.marketplace.application.port.MarketplaceDisclosurePort;
import com.loanmanagement.marketplace.application.port.MarketplaceIdempotencyPort;
import com.loanmanagement.marketplace.application.port.MarketplaceMandatePort;
import com.loanmanagement.marketplace.application.port.MarketplaceOutboxMessage;
import com.loanmanagement.marketplace.application.port.MarketplaceOutboxPort;
import com.loanmanagement.marketplace.application.view.DisbursementView;
import com.loanmanagement.marketplace.application.view.ExpirySweepView;
import com.loanmanagement.marketplace.application.view.OfferMarketplaceSessionView;
import com.loanmanagement.marketplace.application.view.PartnerBankOfferView;
import com.loanmanagement.marketplace.application.view.TurkishTaxBreakdownView;
import com.loanmanagement.marketplace.domain.event.LoanDisbursedEvent;
import com.loanmanagement.marketplace.domain.event.LoanDisbursementCompensatedEvent;
import com.loanmanagement.marketplace.domain.event.LoanOfferExpiredEvent;
import com.loanmanagement.marketplace.domain.event.LoanOfferReceivedEvent;
import com.loanmanagement.marketplace.domain.event.MarketplaceDomainEvent;
import com.loanmanagement.marketplace.domain.event.WalletCreditFailedEvent;
import com.loanmanagement.marketplace.domain.event.WalletCreditedEvent;
import com.loanmanagement.marketplace.domain.model.BankCode;
import com.loanmanagement.marketplace.domain.model.DisbursementStatus;
import com.loanmanagement.marketplace.domain.model.LoanDisbursement;
import com.loanmanagement.marketplace.domain.model.LoanOfferSession;
import com.loanmanagement.marketplace.domain.model.LoanRequestId;
import com.loanmanagement.marketplace.domain.model.OfferId;
import com.loanmanagement.marketplace.domain.model.OfferRequestStatus;
import com.loanmanagement.marketplace.domain.model.OfferStatus;
import com.loanmanagement.marketplace.domain.model.PartnerBankOffer;
import com.loanmanagement.marketplace.domain.model.TurkishTaxBreakdown;
import com.loanmanagement.marketplace.domain.port.DisbursementRepository;
import com.loanmanagement.marketplace.domain.port.FamilyWalletCreditPort;
import com.loanmanagement.marketplace.domain.port.OfferSessionRepository;
import com.loanmanagement.marketplace.domain.port.PartnerBankAdapterPort;
import com.loanmanagement.marketplace.domain.port.PartnerBankApprovalResult;
import com.loanmanagement.marketplace.domain.port.PartnerBankQuote;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
@Transactional(noRollbackFor = {
        OfferExpiredException.class,
        WalletDisbursementCompensationException.class,
        FamilyWalletCreditPort.WalletCreditException.class
})
public class LoanMarketplaceService {

    private static final String CE_SPECVERSION = "1.0";
    private static final String CE_SOURCE = "urn:bank:svc-ln-loan-marketplace:lend";
    private static final Pattern IDEMPOTENCY_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{16,64}$");
    private static final Pattern CURRENCY_PATTERN = Pattern.compile("^[A-Z]{3}$");
    private static final Pattern W3C_TRACEPARENT_PATTERN = Pattern.compile(
            "^00-(?!0{32})[0-9a-f]{32}-(?!0{16})[0-9a-f]{16}-[0-9a-f]{2}$");
    private static final ObjectMapper EVENT_MAPPER = JsonMapper.builder()
            .addModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .build();

    private final Map<BankCode, PartnerBankAdapterPort> partnerBanks;
    private final OfferSessionRepository offerSessionRepository;
    private final DisbursementRepository disbursementRepository;
    private final FamilyWalletCreditPort familyWalletCreditPort;
    private final MarketplaceOutboxPort outboxPort;
    private final MarketplaceIdempotencyPort idempotencyPort;
    private final MarketplaceMandatePort mandatePort;
    private final Clock clock;
    private final int preLimitValidityDays;
    private final MarketplaceDisclosurePort disclosurePort;

    @Autowired
    public LoanMarketplaceService(
            List<PartnerBankAdapterPort> partnerBankAdapters,
            OfferSessionRepository offerSessionRepository,
            DisbursementRepository disbursementRepository,
            FamilyWalletCreditPort familyWalletCreditPort,
            MarketplaceOutboxPort outboxPort,
            MarketplaceIdempotencyPort idempotencyPort,
            MarketplaceMandatePort mandatePort,
            ObjectProvider<MarketplaceDisclosurePort> disclosurePortProvider,
            ObjectProvider<Clock> clockProvider,
            @Value("${lend.marketplace.pre-limit-validity-days:15}") int preLimitValidityDays) {
        this(
                partnerBankAdapters,
                offerSessionRepository,
                disbursementRepository,
                familyWalletCreditPort,
                outboxPort,
                idempotencyPort,
                mandatePort,
                clockProvider.getIfAvailable(Clock::systemUTC),
                preLimitValidityDays,
                disclosurePortProvider.getIfAvailable(() -> (reqId, offId, cust, ccy, prin, term, rate) -> {}));
    }

    public LoanMarketplaceService(
            List<PartnerBankAdapterPort> partnerBankAdapters,
            OfferSessionRepository offerSessionRepository,
            DisbursementRepository disbursementRepository,
            FamilyWalletCreditPort familyWalletCreditPort,
            MarketplaceOutboxPort outboxPort,
            MarketplaceIdempotencyPort idempotencyPort,
            MarketplaceMandatePort mandatePort) {
        this(
                partnerBankAdapters,
                offerSessionRepository,
                disbursementRepository,
                familyWalletCreditPort,
                outboxPort,
                idempotencyPort,
                mandatePort,
                Clock.systemUTC(),
                15,
                (reqId, offId, cust, ccy, prin, term, rate) -> {});
    }

    public LoanMarketplaceService(
            List<PartnerBankAdapterPort> partnerBankAdapters,
            OfferSessionRepository offerSessionRepository,
            DisbursementRepository disbursementRepository,
            FamilyWalletCreditPort familyWalletCreditPort,
            MarketplaceOutboxPort outboxPort,
            MarketplaceIdempotencyPort idempotencyPort,
            MarketplaceMandatePort mandatePort,
            Clock clock,
            int preLimitValidityDays) {
        this(
                partnerBankAdapters,
                offerSessionRepository,
                disbursementRepository,
                familyWalletCreditPort,
                outboxPort,
                idempotencyPort,
                mandatePort,
                clock,
                preLimitValidityDays,
                (reqId, offId, cust, ccy, prin, term, rate) -> {});
    }

    public LoanMarketplaceService(
            List<PartnerBankAdapterPort> partnerBankAdapters,
            OfferSessionRepository offerSessionRepository,
            DisbursementRepository disbursementRepository,
            FamilyWalletCreditPort familyWalletCreditPort,
            MarketplaceOutboxPort outboxPort,
            MarketplaceIdempotencyPort idempotencyPort,
            MarketplaceMandatePort mandatePort,
            Clock clock,
            int preLimitValidityDays,
            MarketplaceDisclosurePort disclosurePort) {
        Objects.requireNonNull(partnerBankAdapters, "partnerBankAdapters must not be null");
        this.partnerBanks = partnerBankAdapters.stream()
                .collect(Collectors.toUnmodifiableMap(PartnerBankAdapterPort::bankCode, Function.identity()));
        this.offerSessionRepository = Objects.requireNonNull(offerSessionRepository);
        this.disbursementRepository = Objects.requireNonNull(disbursementRepository);
        this.familyWalletCreditPort = Objects.requireNonNull(familyWalletCreditPort);
        this.outboxPort = Objects.requireNonNull(outboxPort);
        this.idempotencyPort = Objects.requireNonNull(idempotencyPort);
        this.mandatePort = Objects.requireNonNull(mandatePort);
        this.clock = Objects.requireNonNull(clock);
        this.preLimitValidityDays = preLimitValidityDays;
        this.disclosurePort = Objects.requireNonNull(disclosurePort, "disclosurePort must not be null");
    }

    public OfferMarketplaceSessionView requestOffers(
            CreateOfferRequestCommand cmd,
            String idempotencyKey,
            String traceparent,
            String mandateId) {
        Objects.requireNonNull(cmd, "CreateOfferRequestCommand must not be null");
        requireValidIdempotencyKey(idempotencyKey);
        validateCreateCommand(cmd);

        String requestHash = idempotencyPort.hashPayload(
                "OFFERS|" + cmd.customerRef() + "|" + cmd.walletId() + "|" + cmd.requestedAmountMinorUnits()
                        + "|" + cmd.currency() + "|" + cmd.termMonths() + "|" + cmd.consentGranted() + "|" + cmd.dryRun());
        Optional<OfferMarketplaceSessionView> replay = idempotencyPort.findReplay(
                idempotencyKey, requestHash, OfferMarketplaceSessionView.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        if (!cmd.consentGranted()) {
            throw new ConsentRequiredException("Explicit customer consent is required to fan out partner bank quotes");
        }
        mandatePort.verifyAllowed(mandateId, "REQUEST_OFFERS", cmd.requestedAmountMinorUnits());

        Instant now = Instant.now(clock);
        Duration ttl = Duration.ofDays(preLimitValidityDays);
        Instant expiresAt = now.plus(ttl);

        List<CompletableFuture<Optional<PartnerBankQuote>>> futures = partnerBanks.values().stream()
                .map(adapter -> CompletableFuture
                        .supplyAsync(() -> Optional.of(adapter.requestQuote(
                                cmd.customerRef(),
                                cmd.requestedAmountMinorUnits(),
                                cmd.currency(),
                                cmd.termMonths())))
                        .orTimeout(5000, TimeUnit.MILLISECONDS)
                        .exceptionally(ex -> Optional.empty()))
                .toList();

        List<PartnerBankQuote> quotes = futures.stream()
                .map(CompletableFuture::join)
                .flatMap(Optional::stream)
                .toList();

        if (quotes.isEmpty()) {
            throw new IllegalStateException("No partner bank returned an eligible pre-limit quote");
        }

        List<PartnerBankOffer> candidateOffers = quotes.stream()
                .map(q -> new PartnerBankOffer(
                        OfferId.generate(q.bankCode()),
                        q.bankCode(),
                        q.bankName(),
                        q.principalMinorUnits(),
                        q.currency(),
                        q.termMonths(),
                        q.nominalAnnualRateBps(),
                        TurkishTaxBreakdown.calculate(
                                q.principalMinorUnits(),
                                q.termMonths(),
                                q.nominalAnnualRateBps(),
                                q.bsmvRateBps(),
                                q.kkdfRateBps()),
                        expiresAt))
                .toList();

        LoanRequestId requestId = LoanRequestId.generate();
        LoanOfferSession session = LoanOfferSession.create(
                requestId,
                cmd.customerRef(),
                cmd.walletId(),
                cmd.requestedAmountMinorUnits(),
                cmd.currency(),
                cmd.termMonths(),
                true,
                candidateOffers,
                now,
                ttl);

        if (!cmd.dryRun()) {
            offerSessionRepository.save(session);
            publishEvents(session.getDomainEvents(), traceparent, mandateId);
            session.clearDomainEvents();
        }

        OfferMarketplaceSessionView view = toSessionView(session);
        idempotencyPort.save(idempotencyKey, requestHash, view);
        return view;
    }

    @Transactional(readOnly = true)
    public OfferMarketplaceSessionView getOfferSession(String requestId) {
        LoanOfferSession session = loadSession(requestId);
        return toSessionView(session);
    }

    public ExpirySweepView expireStaleOffers(String idempotencyKey, String traceparent) {
        requireValidIdempotencyKey(idempotencyKey);
        Instant now = Instant.now(clock);
        String requestHash = idempotencyPort.hashPayload("EXPIRE_SWEEP|" + idempotencyKey);
        Optional<ExpirySweepView> replay = idempotencyPort.findReplay(idempotencyKey, requestHash, ExpirySweepView.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        int expiredSessions = 0;
        int expiredOffers = 0;
        for (LoanOfferSession session : offerSessionRepository.findAllOpen()) {
            int count = session.expireIfDue(now);
            if (count > 0) {
                expiredOffers += count;
                if (session.getStatus() == OfferRequestStatus.EXPIRED) {
                    expiredSessions++;
                }
                offerSessionRepository.save(session);
                publishEvents(session.getDomainEvents(), traceparent, null);
                session.clearDomainEvents();
            }
        }
        ExpirySweepView view = new ExpirySweepView(expiredSessions, expiredOffers, now);
        idempotencyPort.save(idempotencyKey, requestHash, view);
        return view;
    }

    public DisbursementView acceptOfferAndDisburse(
            String requestId,
            String offerId,
            AcceptOfferCommand cmd,
            String idempotencyKey,
            String traceparent,
            String mandateId) {
        Objects.requireNonNull(cmd, "AcceptOfferCommand must not be null");
        requireValidIdempotencyKey(idempotencyKey);
        if (offerId == null || offerId.isBlank()) {
            throw new IllegalArgumentException("offerId must not be blank");
        }
        if (cmd.approverRef() == null || cmd.approverRef().trim().length() < 2) {
            throw new IllegalArgumentException("approverRef must have at least 2 non-blank characters");
        }

        String requestHash = idempotencyPort.hashPayload(
                "ACCEPT|" + requestId + "|" + offerId + "|" + cmd.humanApproved() + "|" + cmd.approverRef());
        Optional<AcceptReplayOutcome> replay = idempotencyPort.findReplay(
                idempotencyKey, requestHash, AcceptReplayOutcome.class);
        if (replay.isPresent()) {
            AcceptReplayOutcome cached = replay.get();
            if (cached.compensated()) {
                throw new WalletDisbursementCompensationException(
                        cached.disbursementId(), cached.compensationRef(), cached.failureMessage());
            }
            return cached.disbursementView();
        }

        LoanOfferSession session = loadSession(requestId);

        if (!cmd.humanApproved()) {
            throw new HumanApprovalRequiredException("HITL human confirmation is required before loan disbursement");
        }

        Instant now = Instant.now(clock);
        int expiredCount = session.expireIfDue(now);
        if (expiredCount > 0 || session.getStatus() == OfferRequestStatus.EXPIRED) {
            offerSessionRepository.save(session);
            publishEvents(session.getDomainEvents(), traceparent, mandateId);
            session.clearDomainEvents();
            throw new OfferExpiredException("Pre-limit offer session expired at " + session.getPreLimitExpiresAt());
        }

        PartnerBankOffer candidateOffer = session.getOffers().stream()
                .filter(o -> o.getOfferId().getValue().equals(offerId))
                .findFirst()
                .orElseThrow(() -> new OfferNotFoundException("Offer not found in session " + requestId + ": " + offerId));

        Optional<LoanDisbursement> existingDisbursementOpt = disbursementRepository.findByRequestIdAndOfferId(
                LoanRequestId.of(requestId), OfferId.of(offerId));
        if (existingDisbursementOpt.isPresent()) {
            LoanDisbursement existing = existingDisbursementOpt.get();
            if (existing.getStatus() == DisbursementStatus.COMPENSATED_RETURNED_TO_LENDER) {
                String compRef = existing.getCompensationRef() != null ? existing.getCompensationRef() : "COMP-RECORDED";
                String failureMessage = "Wallet credit failed for " + existing.getWalletId()
                        + "; funds returned to " + existing.getBankCode()
                        + " (compensationRef=" + compRef + ")";
                idempotencyPort.save(
                        idempotencyKey,
                        requestHash,
                        AcceptReplayOutcome.compensated(existing.getDisbursementId(), compRef, failureMessage));
                throw new WalletDisbursementCompensationException(existing.getDisbursementId(), compRef, failureMessage);
            }
            DisbursementView existingView = new DisbursementView(
                    existing.getDisbursementId(),
                    requestId,
                    offerId,
                    existing.getBankCode().name(),
                    existing.getWalletId(),
                    existing.getAmountMinorUnits(),
                    existing.getCurrency(),
                    existing.getBankChannelRef(),
                    existing.getStatus(),
                    null,
                    existing.getOccurredAt());
            idempotencyPort.save(idempotencyKey, requestHash, AcceptReplayOutcome.succeeded(existingView));
            return existingView;
        }

        if (session.getStatus() != OfferRequestStatus.OPEN || candidateOffer.getStatus() != OfferStatus.ACTIVE) {
            throw new OfferConflictException("Offer is not eligible for acceptance: " + offerId);
        }

        disclosurePort.verifyDisclosurePresent(
                requestId,
                offerId,
                session.getCustomerRef(),
                candidateOffer.getCurrency(),
                candidateOffer.getPrincipalMinorUnits(),
                candidateOffer.getTermMonths(),
                candidateOffer.getNominalAnnualRateBps());

        mandatePort.verifyAllowed(mandateId, "ACCEPT_AND_DISBURSE", candidateOffer.getPrincipalMinorUnits());

        PartnerBankOffer acceptedOffer = session.acceptOffer(OfferId.of(offerId), true, now);
        offerSessionRepository.save(session);

        PartnerBankAdapterPort bankAdapter = Optional.ofNullable(partnerBanks.get(acceptedOffer.getBankCode()))
                .orElseThrow(() -> new IllegalStateException("Missing bank adapter for " + acceptedOffer.getBankCode()));

        PartnerBankApprovalResult bankResult = bankAdapter.approveAndDisburse(
                requestId,
                offerId,
                session.getCustomerRef(),
                acceptedOffer.getPrincipalMinorUnits(),
                acceptedOffer.getCurrency());

        String disbursementId = "DISB-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        LoanDisbursement disbursement = LoanDisbursement.disbursed(
                disbursementId,
                session.getRequestId(),
                acceptedOffer.getOfferId(),
                acceptedOffer.getBankCode(),
                session.getWalletId(),
                acceptedOffer.getPrincipalMinorUnits(),
                acceptedOffer.getCurrency(),
                bankResult.bankChannelRef(),
                now);

        try {
            familyWalletCreditPort.creditDisbursedLoan(
                    session.getWalletId(),
                    disbursementId,
                    acceptedOffer.getPrincipalMinorUnits(),
                    acceptedOffer.getCurrency());
        } catch (FamilyWalletCreditPort.WalletCreditException ex) {
            String compRef = bankAdapter.returnDisbursedFunds(
                    disbursementId,
                    bankResult.bankChannelRef(),
                    acceptedOffer.getPrincipalMinorUnits(),
                    acceptedOffer.getCurrency(),
                    ex.reasonCode());
            disbursement.markCompensated(compRef, now);
            disbursementRepository.save(disbursement);
            mandatePort.releaseSpend(mandateId, "ACCEPT_AND_DISBURSE", acceptedOffer.getPrincipalMinorUnits());

            WalletCreditFailedEvent failedEvent = new WalletCreditFailedEvent(
                    UUID.randomUUID().toString(),
                    now,
                    disbursementId,
                    requestId,
                    offerId,
                    acceptedOffer.getBankCode().name(),
                    session.getWalletId(),
                    ex.reasonCode(),
                    compRef);
            LoanDisbursementCompensatedEvent compensatedEvent = new LoanDisbursementCompensatedEvent(
                    UUID.randomUUID().toString(),
                    now,
                    disbursementId,
                    requestId,
                    offerId,
                    acceptedOffer.getBankCode().name(),
                    session.getWalletId(),
                    ex.reasonCode(),
                    compRef);
            publishEvents(List.of(failedEvent, compensatedEvent), traceparent, mandateId);

            String failureMessage = "Wallet credit failed for " + session.getWalletId()
                    + "; funds returned to " + acceptedOffer.getBankCode()
                    + " (compensationRef=" + compRef + ")";
            idempotencyPort.save(
                    idempotencyKey,
                    requestHash,
                    AcceptReplayOutcome.compensated(disbursementId, compRef, failureMessage));

            throw new WalletDisbursementCompensationException(disbursementId, compRef, failureMessage);
        }

        disbursementRepository.save(disbursement);

        LoanDisbursedEvent disbursedEvent = new LoanDisbursedEvent(
                UUID.randomUUID().toString(),
                now,
                disbursementId,
                requestId,
                offerId,
                acceptedOffer.getBankCode().name(),
                session.getWalletId(),
                acceptedOffer.getPrincipalMinorUnits(),
                acceptedOffer.getCurrency());
        WalletCreditedEvent walletCreditedEvent = new WalletCreditedEvent(
                UUID.randomUUID().toString(),
                now,
                disbursementId,
                requestId,
                offerId,
                acceptedOffer.getBankCode().name(),
                session.getWalletId(),
                acceptedOffer.getPrincipalMinorUnits(),
                acceptedOffer.getCurrency());
        String lastEventId = publishEvents(List.of(disbursedEvent, walletCreditedEvent), traceparent, mandateId);

        DisbursementView view = new DisbursementView(
                disbursementId,
                requestId,
                offerId,
                acceptedOffer.getBankCode().name(),
                session.getWalletId(),
                acceptedOffer.getPrincipalMinorUnits(),
                acceptedOffer.getCurrency(),
                bankResult.bankChannelRef(),
                disbursement.getStatus(),
                lastEventId,
                now);
        idempotencyPort.save(idempotencyKey, requestHash, AcceptReplayOutcome.succeeded(view));
        return view;
    }

    public static String resolveTraceparent(String traceparent) {
        if (traceparent != null && !traceparent.isBlank()) {
            String normalized = traceparent.trim().toLowerCase(Locale.ROOT);
            if (W3C_TRACEPARENT_PATTERN.matcher(normalized).matches()) {
                return normalized;
            }
        }
        UUID traceUuid = UUID.randomUUID();
        UUID spanUuid = UUID.randomUUID();
        String traceId = String.format("%016x%016x",
                traceUuid.getMostSignificantBits(),
                traceUuid.getLeastSignificantBits());
        if ("00000000000000000000000000000000".equals(traceId)) {
            traceId = "00000000000000000000000000000001";
        }
        long spanBits = spanUuid.getLeastSignificantBits();
        String spanId = String.format("%016x", spanBits == 0L ? 1L : spanBits);
        return "00-" + traceId + "-" + spanId + "-01";
    }

    private LoanOfferSession loadSession(String requestId) {
        if (requestId == null || requestId.isBlank()) {
            throw new IllegalArgumentException("requestId must not be blank");
        }
        return offerSessionRepository.findById(LoanRequestId.of(requestId))
                .orElseThrow(() -> new OfferSessionNotFoundException("Offer session not found: " + requestId));
    }

    private String publishEvents(List<MarketplaceDomainEvent> events, String traceparent, String mandateId) {
        String normalizedTraceparent = resolveTraceparent(traceparent);
        String lastEventId = null;
        for (MarketplaceDomainEvent event : events) {
            lastEventId = event.eventId();
            outboxPort.enqueue(new MarketplaceOutboxMessage(
                    event.eventId(),
                    event.eventType(),
                    CE_SPECVERSION,
                    CE_SOURCE,
                    event.occurredOn(),
                    normalizedTraceparent,
                    mandateId,
                    event.aggregateKey(),
                    toJsonPayload(event)));
        }
        return lastEventId;
    }

    private static String toJsonPayload(MarketplaceDomainEvent event) {
        Object payload = switch (event) {
            case LoanOfferReceivedEvent e -> new OfferEventPayload(
                    e.requestId(),
                    e.offerId(),
                    e.bankCode(),
                    e.principalMinorUnits(),
                    e.effectiveAnnualAprBps(),
                    e.expiresAtUtc());
            case LoanOfferExpiredEvent e -> new OfferExpiredPayload(
                    e.requestId(),
                    e.offerId(),
                    e.bankCode(),
                    e.expiredAtUtc());
            case LoanDisbursedEvent e -> new DisbursementPayload(
                    e.disbursementId(),
                    e.requestId(),
                    e.offerId(),
                    e.bankCode(),
                    e.walletId(),
                    e.amountMinorUnits(),
                    e.currency());
            case WalletCreditedEvent e -> new DisbursementPayload(
                    e.disbursementId(),
                    e.requestId(),
                    e.offerId(),
                    e.bankCode(),
                    e.walletId(),
                    e.amountMinorUnits(),
                    e.currency());
            case WalletCreditFailedEvent e -> new CompensationPayload(
                    e.disbursementId(),
                    e.requestId(),
                    e.offerId(),
                    e.bankCode(),
                    e.walletId(),
                    e.reasonCode(),
                    e.compensationRef());
            case LoanDisbursementCompensatedEvent e -> new CompensationPayload(
                    e.disbursementId(),
                    e.requestId(),
                    e.offerId(),
                    e.bankCode(),
                    e.walletId(),
                    e.reasonCode(),
                    e.compensationRef());
        };
        try {
            return EVENT_MAPPER.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize marketplace domain event " + event.eventType(), ex);
        }
    }

    private static void validateCreateCommand(CreateOfferRequestCommand cmd) {
        if (cmd.customerRef() == null || cmd.customerRef().trim().length() < 3) {
            throw new IllegalArgumentException("customerRef must have at least 3 characters");
        }
        if (cmd.walletId() == null || cmd.walletId().trim().length() < 3) {
            throw new IllegalArgumentException("walletId must have at least 3 characters");
        }
        if (cmd.requestedAmountMinorUnits() < 10_000L) {
            throw new IllegalArgumentException("requestedAmountMinorUnits must be at least 10000");
        }
        if (cmd.currency() == null || !CURRENCY_PATTERN.matcher(cmd.currency()).matches()) {
            throw new IllegalArgumentException("currency must match ^[A-Z]{3}$");
        }
        if (cmd.termMonths() < 3 || cmd.termMonths() > 36) {
            throw new IllegalArgumentException("termMonths must be between 3 and 36");
        }
    }

    private static OfferMarketplaceSessionView toSessionView(LoanOfferSession session) {
        List<PartnerBankOfferView> offerViews = session.getOffers().stream()
                .map(o -> new PartnerBankOfferView(
                        o.getOfferId().getValue(),
                        o.getBankCode().name(),
                        o.getBankName(),
                        o.getPrincipalMinorUnits(),
                        o.getCurrency(),
                        o.getTermMonths(),
                        o.getNominalAnnualRateBps(),
                        o.getStatus(),
                        o.getExpiresAt(),
                        new TurkishTaxBreakdownView(
                                o.getTaxBreakdown().bsmvMinorUnits(),
                                o.getTaxBreakdown().kkdfMinorUnits(),
                                o.getTaxBreakdown().bsmvRateBps(),
                                o.getTaxBreakdown().kkdfRateBps(),
                                o.getTaxBreakdown().effectiveAnnualAprBps(),
                                o.getTaxBreakdown().totalInterestMinorUnits(),
                                o.getTaxBreakdown().monthlyInstallmentMinorUnits(),
                                o.getTaxBreakdown().totalRepaymentMinorUnits())))
                .toList();
        return new OfferMarketplaceSessionView(
                session.getRequestId().getValue(),
                session.getCustomerRef(),
                session.getWalletId(),
                session.getCurrency(),
                session.getStatus(),
                session.getPreLimitExpiresAt(),
                offerViews);
    }

    private static void requireValidIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || !IDEMPOTENCY_PATTERN.matcher(idempotencyKey).matches()) {
            throw new IllegalArgumentException("Idempotency-Key must match ^[a-zA-Z0-9_-]{16,64}$");
        }
    }

    public record AcceptReplayOutcome(
            boolean compensated,
            DisbursementView disbursementView,
            String disbursementId,
            String compensationRef,
            String failureMessage
    ) {
        public static AcceptReplayOutcome succeeded(DisbursementView view) {
            return new AcceptReplayOutcome(false, view, view.disbursementId(), null, null);
        }

        public static AcceptReplayOutcome compensated(String disbursementId, String compensationRef, String failureMessage) {
            return new AcceptReplayOutcome(true, null, disbursementId, compensationRef, failureMessage);
        }
    }

    private record OfferEventPayload(
            String requestId,
            String offerId,
            String bankCode,
            long principalMinorUnits,
            int effectiveAnnualAprBps,
            Instant expiresAtUtc
    ) {
    }

    private record OfferExpiredPayload(
            String requestId,
            String offerId,
            String bankCode,
            Instant expiredAtUtc
    ) {
    }

    private record DisbursementPayload(
            String disbursementId,
            String requestId,
            String offerId,
            String bankCode,
            String walletId,
            long amountMinorUnits,
            String currency
    ) {
    }

    private record CompensationPayload(
            String disbursementId,
            String requestId,
            String offerId,
            String bankCode,
            String walletId,
            String reasonCode,
            String compensationRef
    ) {
    }
}
