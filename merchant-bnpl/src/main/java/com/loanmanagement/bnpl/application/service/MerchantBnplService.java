package com.loanmanagement.bnpl.application.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.loanmanagement.bnpl.application.command.AssignBnplLimitCommand;
import com.loanmanagement.bnpl.application.command.CreateBnplPurchaseCommand;
import com.loanmanagement.bnpl.application.command.RunDueCollectionsCommand;
import com.loanmanagement.bnpl.application.command.UpdateBnplFundingSourceCommand;
import com.loanmanagement.bnpl.application.exception.BnplLimitNotFoundException;
import com.loanmanagement.bnpl.application.exception.BnplPurchaseNotFoundException;
import com.loanmanagement.bnpl.application.exception.BnplRuleViolationException;
import com.loanmanagement.bnpl.application.exception.ConcurrentCollectionException;
import com.loanmanagement.bnpl.application.exception.ConsentRequiredException;
import com.loanmanagement.bnpl.application.exception.DunningRetryConflictException;
import com.loanmanagement.bnpl.application.exception.InsufficientBnplLimitException;
import com.loanmanagement.bnpl.application.port.BnplIdempotencyPort;
import com.loanmanagement.bnpl.application.port.BnplMandatePort;
import com.loanmanagement.bnpl.application.port.BnplOutboxMessage;
import com.loanmanagement.bnpl.application.port.BnplOutboxPort;
import com.loanmanagement.bnpl.application.view.BnplInstalmentView;
import com.loanmanagement.bnpl.application.view.BnplLimitView;
import com.loanmanagement.bnpl.application.view.BnplPurchaseListView;
import com.loanmanagement.bnpl.application.view.BnplPurchaseView;
import com.loanmanagement.bnpl.application.view.CollectionSweepView;
import com.loanmanagement.bnpl.domain.event.BnplDomainEvent;
import com.loanmanagement.bnpl.domain.event.BnplInstalmentCollectedEvent;
import com.loanmanagement.bnpl.domain.event.BnplInstalmentFailedEvent;
import com.loanmanagement.bnpl.domain.event.BnplLimitAssignedEvent;
import com.loanmanagement.bnpl.domain.event.BnplPurchaseCreatedEvent;
import com.loanmanagement.bnpl.domain.model.BnplFundingRail;
import com.loanmanagement.bnpl.domain.model.BnplInstalment;
import com.loanmanagement.bnpl.domain.model.BnplInstalmentStatus;
import com.loanmanagement.bnpl.domain.model.BnplLimitId;
import com.loanmanagement.bnpl.domain.model.BnplLimitStatus;
import com.loanmanagement.bnpl.domain.model.BnplPurchase;
import com.loanmanagement.bnpl.domain.model.BnplPurchaseId;
import com.loanmanagement.bnpl.domain.model.MerchantBnplLimit;
import com.loanmanagement.bnpl.domain.port.BnplCollectionLedgerPort;
import com.loanmanagement.bnpl.domain.port.BnplFundingCollectionPort;
import com.loanmanagement.bnpl.domain.port.BnplLimitRepository;
import com.loanmanagement.bnpl.domain.port.BnplPurchaseRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

@Service
public class MerchantBnplService {

    private static final Logger log = LoggerFactory.getLogger(MerchantBnplService.class);

    private static final String CE_SPECVERSION = "1.0";
    private static final String CE_SOURCE = "urn:bank:svc-ln-merchant-bnpl:lend";
    private static final Pattern IDEMPOTENCY_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{16,64}$");
    private static final SecureRandom TRACE_RANDOM = new SecureRandom();
    private static final Duration COLLECTION_LEASE = Duration.ofSeconds(30);

    private final BnplLimitRepository limitRepository;
    private final BnplPurchaseRepository purchaseRepository;
    private final BnplFundingCollectionPort fundingCollectionPort;
    private final BnplOutboxPort outboxPort;
    private final BnplIdempotencyPort idempotencyPort;
    private final BnplMandatePort mandatePort;
    private final BnplCollectionLedgerPort collectionLedger;
    private final TransactionOperations transactionOps;
    private final Clock clock;
    private final ObjectMapper objectMapper;
    private final int configuredMaxInstalments;
    private final int maxRetryAttempts;
    private final AtomicBoolean collectionSweepInProgress = new AtomicBoolean(false);
    private final Set<String> inFlightInstalments = ConcurrentHashMap.newKeySet();

    @Autowired
    public MerchantBnplService(
            BnplLimitRepository limitRepository,
            BnplPurchaseRepository purchaseRepository,
            BnplFundingCollectionPort fundingCollectionPort,
            BnplOutboxPort outboxPort,
            BnplIdempotencyPort idempotencyPort,
            BnplMandatePort mandatePort,
            ObjectProvider<BnplCollectionLedgerPort> ledgerProvider,
            ObjectProvider<PlatformTransactionManager> txManagerProvider) {
        this(
                limitRepository,
                purchaseRepository,
                fundingCollectionPort,
                outboxPort,
                idempotencyPort,
                mandatePort,
                ledgerProvider.getIfAvailable(FallbackCollectionLedger::new),
                txOperationsOf(txManagerProvider.getIfAvailable()),
                Clock.systemUTC(),
                MerchantBnplLimit.HARD_MAX_INSTALMENTS,
                3);
    }

    public MerchantBnplService(
            BnplLimitRepository limitRepository,
            BnplPurchaseRepository purchaseRepository,
            BnplFundingCollectionPort fundingCollectionPort,
            BnplOutboxPort outboxPort,
            BnplIdempotencyPort idempotencyPort,
            BnplMandatePort mandatePort) {
        this(
                limitRepository,
                purchaseRepository,
                fundingCollectionPort,
                outboxPort,
                idempotencyPort,
                mandatePort,
                new FallbackCollectionLedger(),
                TransactionOperations.withoutTransaction(),
                Clock.systemUTC(),
                MerchantBnplLimit.HARD_MAX_INSTALMENTS,
                3);
    }

    public MerchantBnplService(
            BnplLimitRepository limitRepository,
            BnplPurchaseRepository purchaseRepository,
            BnplFundingCollectionPort fundingCollectionPort,
            BnplOutboxPort outboxPort,
            BnplIdempotencyPort idempotencyPort,
            BnplMandatePort mandatePort,
            Clock clock,
            int configuredMaxInstalments,
            int maxRetryAttempts) {
        this(
                limitRepository,
                purchaseRepository,
                fundingCollectionPort,
                outboxPort,
                idempotencyPort,
                mandatePort,
                new FallbackCollectionLedger(),
                TransactionOperations.withoutTransaction(),
                clock,
                configuredMaxInstalments,
                maxRetryAttempts);
    }

    public MerchantBnplService(
            BnplLimitRepository limitRepository,
            BnplPurchaseRepository purchaseRepository,
            BnplFundingCollectionPort fundingCollectionPort,
            BnplOutboxPort outboxPort,
            BnplIdempotencyPort idempotencyPort,
            BnplMandatePort mandatePort,
            BnplCollectionLedgerPort collectionLedger,
            TransactionOperations transactionOps,
            Clock clock,
            int configuredMaxInstalments,
            int maxRetryAttempts) {
        this.limitRepository = Objects.requireNonNull(limitRepository);
        this.purchaseRepository = Objects.requireNonNull(purchaseRepository);
        this.fundingCollectionPort = Objects.requireNonNull(fundingCollectionPort);
        this.outboxPort = Objects.requireNonNull(outboxPort);
        this.idempotencyPort = Objects.requireNonNull(idempotencyPort);
        this.mandatePort = Objects.requireNonNull(mandatePort);
        this.collectionLedger = Objects.requireNonNull(collectionLedger);
        this.transactionOps = Objects.requireNonNull(transactionOps);
        this.clock = Objects.requireNonNull(clock);
        this.objectMapper = defaultObjectMapper();
        if (configuredMaxInstalments < 2 || configuredMaxInstalments > MerchantBnplLimit.HARD_MAX_INSTALMENTS) {
            throw new IllegalArgumentException("configuredMaxInstalments must be between 2 and 12");
        }
        this.configuredMaxInstalments = configuredMaxInstalments;
        this.maxRetryAttempts = maxRetryAttempts;
    }

    private static TransactionOperations txOperationsOf(PlatformTransactionManager txManager) {
        return txManager != null ? new TransactionTemplate(txManager) : TransactionOperations.withoutTransaction();
    }

    @Transactional
    public BnplLimitView assignLimit(
            AssignBnplLimitCommand cmd,
            String idempotencyKey,
            String traceparent,
            String mandateId) {
        Objects.requireNonNull(cmd, "AssignBnplLimitCommand must not be null");
        requireValidIdempotencyKey(idempotencyKey);
        String resolvedTraceparent = resolveTraceparent(traceparent);
        String normalizedMandateId = normalizeMandateId(mandateId);
        String requestHash = idempotencyPort.hashPayload(
                serializeCanonical(new LimitRequestFingerprint("ASSIGN_BNPL_LIMIT", normalizedMandateId, cmd)));
        Optional<BnplLimitView> replay = idempotencyPort.findReplay(idempotencyKey, requestHash, BnplLimitView.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        if (!cmd.consentGranted()) {
            throw new ConsentRequiredException("Explicit customer consent is required for BNPL limit assignment");
        }
        if (cmd.customerRef() == null || cmd.customerRef().isBlank()
                || cmd.merchantId() == null || cmd.merchantId().isBlank()) {
            throw new IllegalArgumentException("customerRef and merchantId must not be blank");
        }
        if (cmd.approvedLimitMinorUnits() <= 0) {
            throw new IllegalArgumentException("approvedLimitMinorUnits must be positive");
        }
        if (cmd.currency() == null || cmd.currency().isBlank()) {
            throw new IllegalArgumentException("currency must not be blank");
        }
        if (cmd.maxInstalments() < 2 || cmd.maxInstalments() > configuredMaxInstalments) {
            throw new IllegalArgumentException(
                    "maxInstalments must be between 2 and configured cap of " + configuredMaxInstalments);
        }

        mandatePort.verifyAllowed(normalizedMandateId, "ASSIGN_BNPL_LIMIT", cmd.approvedLimitMinorUnits());

        Instant now = Instant.now(clock);
        MerchantBnplLimit limit = MerchantBnplLimit.assign(
                BnplLimitId.generate(),
                cmd.customerRef(),
                cmd.merchantId(),
                cmd.approvedLimitMinorUnits(),
                cmd.currency(),
                cmd.maxInstalments(),
                true,
                now);
        limitRepository.save(limit);
        List<BnplOutboxMessage> stagedEvents = toOutboxMessages(
                limit.getDomainEvents(), resolvedTraceparent, normalizedMandateId);
        limit.clearDomainEvents();

        BnplLimitView view = toLimitView(limit);
        idempotencyPort.save(idempotencyKey, requestHash, view);
        stagedEvents.forEach(outboxPort::enqueue);
        outboxPort.relayPending();
        return view;
    }

    @Transactional(readOnly = true)
    public BnplLimitView getLimit(String limitId) {
        return toLimitView(loadLimit(limitId));
    }

    @Transactional
    public BnplPurchaseView createPurchase(
            CreateBnplPurchaseCommand cmd,
            String idempotencyKey,
            String traceparent,
            String mandateId) {
        Objects.requireNonNull(cmd, "CreateBnplPurchaseCommand must not be null");
        requireValidIdempotencyKey(idempotencyKey);
        String resolvedTraceparent = resolveTraceparent(traceparent);
        String normalizedMandateId = normalizeMandateId(mandateId);
        String requestHash = idempotencyPort.hashPayload(
                serializeCanonical(new PurchaseRequestFingerprint("CREATE_BNPL_PURCHASE", normalizedMandateId, cmd)));
        Optional<BnplPurchaseView> replay = idempotencyPort.findReplay(idempotencyKey, requestHash, BnplPurchaseView.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        MerchantBnplLimit limit = loadLimit(cmd.limitId());
        if (limit.getStatus() != BnplLimitStatus.ACTIVE) {
            throw new IllegalStateException("BNPL limit is not ACTIVE: " + limit.getStatus());
        }
        if (cmd.currency() == null || !limit.getCurrency().equals(cmd.currency())) {
            throw new IllegalArgumentException(
                    "Currency mismatch: limit=" + limit.getCurrency() + ", request=" + cmd.currency());
        }
        if (cmd.amountMinorUnits() <= 0) {
            throw new IllegalArgumentException("Purchase amount must be positive");
        }
        if (cmd.instalmentsCount() < 2 || cmd.instalmentsCount() > limit.getMaxInstalments()) {
            throw new BnplRuleViolationException(
                    "instalmentsCount must be between 2 and limit maxInstalments (" + limit.getMaxInstalments() + ")");
        }
        if (cmd.orderId() == null || cmd.orderId().isBlank()
                || cmd.fundingRef() == null || cmd.fundingRef().isBlank()
                || cmd.fundingRail() == null || cmd.purchaseDate() == null) {
            throw new IllegalArgumentException("orderId, fundingRail, fundingRef, and purchaseDate must not be null or blank");
        }
        if (cmd.amountMinorUnits() > limit.getAvailableMinorUnits()) {
            throw new InsufficientBnplLimitException(
                    "Insufficient BNPL available limit for " + cmd.limitId()
                            + "; requested=" + cmd.amountMinorUnits()
                            + ", available=" + limit.getAvailableMinorUnits());
        }

        mandatePort.verifyAllowed(normalizedMandateId, "CREATE_BNPL_PURCHASE", cmd.amountMinorUnits());

        Instant now = Instant.now(clock);
        BnplPurchase purchase = limit.authorizePurchase(
                BnplPurchaseId.generate(),
                cmd.orderId(),
                cmd.amountMinorUnits(),
                cmd.currency(),
                cmd.instalmentsCount(),
                cmd.fundingRail(),
                cmd.fundingRef(),
                cmd.purchaseDate(),
                now);
        limitRepository.save(limit);
        purchaseRepository.save(purchase);
        List<BnplOutboxMessage> stagedEvents = toOutboxMessages(
                limit.getDomainEvents(), resolvedTraceparent, normalizedMandateId);
        limit.clearDomainEvents();

        BnplPurchaseView view = toPurchaseView(purchase);
        idempotencyPort.save(idempotencyKey, requestHash, view);
        stagedEvents.forEach(outboxPort::enqueue);
        outboxPort.relayPending();
        return view;
    }

    @Transactional(readOnly = true)
    public BnplPurchaseView getPurchase(String purchaseId) {
        return toPurchaseView(loadPurchase(purchaseId));
    }

    @Transactional(readOnly = true)
    public BnplPurchaseListView listPurchases(String customerRef, String limitId) {
        Set<String> allowedLimitIds = null;
        if (customerRef != null && !customerRef.isBlank()) {
            String target = customerRef.trim();
            allowedLimitIds = limitRepository.findAll().stream()
                    .filter(l -> target.equals(l.getCustomerRef()))
                    .map(l -> l.getLimitId().getValue())
                    .collect(java.util.stream.Collectors.toSet());
        }
        String limitFilter = (limitId != null && !limitId.isBlank()) ? limitId.trim() : null;
        final Set<String> customerLimitIds = allowedLimitIds;
        List<BnplPurchaseView> items = purchaseRepository.findAll().stream()
                .filter(p -> limitFilter == null || limitFilter.equals(p.getLimitId().getValue()))
                .filter(p -> customerLimitIds == null || customerLimitIds.contains(p.getLimitId().getValue()))
                .map(MerchantBnplService::toPurchaseView)
                .toList();
        return new BnplPurchaseListView(items);
    }

    @Transactional
    public BnplPurchaseView updateFundingSource(
            String purchaseId,
            UpdateBnplFundingSourceCommand cmd,
            String idempotencyKey,
            String traceparent,
            String mandateId) {
        Objects.requireNonNull(cmd, "UpdateBnplFundingSourceCommand must not be null");
        requireValidIdempotencyKey(idempotencyKey);
        resolveTraceparent(traceparent);
        String normalizedMandateId = normalizeMandateId(mandateId);
        String requestHash = idempotencyPort.hashPayload(
                serializeCanonical(new UpdateFundingSourceFingerprint("UPDATE_BNPL_FUNDING_SOURCE", normalizedMandateId, purchaseId, cmd)));
        Optional<BnplPurchaseView> replay = idempotencyPort.findReplay(idempotencyKey, requestHash, BnplPurchaseView.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        BnplPurchase purchase = loadPurchase(purchaseId);
        mandatePort.verifyAllowed(normalizedMandateId, "UPDATE_BNPL_FUNDING_SOURCE", 0L);

        Instant now = Instant.now(clock);
        purchase.updateFundingSource(cmd.fundingRail(), cmd.fundingRef(), now);
        purchaseRepository.save(purchase);
        for (BnplInstalment inst : purchase.getSchedule()) {
            if (inst.getStatus() == BnplInstalmentStatus.RETRY_PENDING) {
                collectionLedger.resetRetryBackoff(
                        purchase.getPurchaseId().getValue(),
                        inst.getInstalmentNumber(),
                        purchase.getFundingRail(),
                        purchase.getFundingRef(),
                        now);
            }
        }

        BnplPurchaseView view = toPurchaseView(purchase);
        idempotencyPort.save(idempotencyKey, requestHash, view);
        return view;
    }

    public CollectionSweepView retryDunning(
            String purchaseId,
            String idempotencyKey,
            String traceparent,
            String mandateId) {
        requireValidIdempotencyKey(idempotencyKey);
        String resolvedTraceparent = resolveTraceparent(traceparent);
        String normalizedMandateId = normalizeMandateId(mandateId);
        String requestHash = idempotencyPort.hashPayload(
                serializeCanonical(new RetryDunningFingerprint("RETRY_BNPL_DUNNING", normalizedMandateId, purchaseId)));
        Optional<CollectionSweepView> replay = idempotencyPort.findReplay(idempotencyKey, requestHash, CollectionSweepView.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        BnplPurchase purchase = loadPurchase(purchaseId);
        mandatePort.verifyAllowed(normalizedMandateId, "RETRY_BNPL_DUNNING", 0L);
        List<BnplInstalment> retryables = purchase.getSchedule().stream()
                .filter(i -> i.getStatus() == BnplInstalmentStatus.RETRY_PENDING)
                .toList();
        if (retryables.isEmpty()) {
            throw new DunningRetryConflictException("No RETRY_PENDING instalments in dunning for purchase " + purchaseId);
        }

        if (!collectionSweepInProgress.compareAndSet(false, true)) {
            throw new ConcurrentCollectionException("BNPL due-instalment collection sweep is already in progress");
        }
        try {
            Instant now = Instant.now(clock);
            SweepAccumulator acc = new SweepAccumulator();
            for (BnplInstalment instalment : retryables) {
                collectInstalmentTwoPhase(purchase, instalment, now, acc);
            }
            return finalizeSweep(
                    idempotencyKey, requestHash, resolvedTraceparent, normalizedMandateId,
                    LocalDate.ofInstant(now, java.time.ZoneOffset.UTC), acc);
        } finally {
            collectionSweepInProgress.set(false);
        }
    }

    public CollectionSweepView collectDueInstalments(
            RunDueCollectionsCommand cmd,
            String idempotencyKey,
            String traceparent,
            String mandateId) {
        Objects.requireNonNull(cmd, "RunDueCollectionsCommand must not be null");
        Objects.requireNonNull(cmd.asOfDate(), "asOfDate must not be null");
        requireValidIdempotencyKey(idempotencyKey);
        String resolvedTraceparent = resolveTraceparent(traceparent);
        String normalizedMandateId = normalizeMandateId(mandateId);
        String requestHash = idempotencyPort.hashPayload(
                serializeCanonical(new CollectRequestFingerprint("COLLECT_BNPL_INSTALMENTS", normalizedMandateId, cmd.asOfDate())));
        Optional<CollectionSweepView> replay = idempotencyPort.findReplay(
                idempotencyKey, requestHash, CollectionSweepView.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        mandatePort.verifyAllowed(normalizedMandateId, "COLLECT_BNPL_INSTALMENTS", 0L);

        if (!collectionSweepInProgress.compareAndSet(false, true)) {
            throw new ConcurrentCollectionException("BNPL due-instalment collection sweep is already in progress");
        }

        try {
            Instant now = Instant.now(clock);
            SweepAccumulator acc = new SweepAccumulator();
            for (BnplPurchase purchase : purchaseRepository.findAll()) {
                for (BnplInstalment instalment : purchase.getSchedule()) {
                    if (!instalment.isDueOnOrBefore(cmd.asOfDate(), now)) {
                        continue;
                    }
                    collectInstalmentTwoPhase(purchase, instalment, now, acc);
                }
            }
            return finalizeSweep(
                    idempotencyKey, requestHash, resolvedTraceparent, normalizedMandateId, cmd.asOfDate(), acc);
        } finally {
            collectionSweepInProgress.set(false);
        }
    }

    private void collectInstalmentTwoPhase(
            BnplPurchase snapshotPurchase,
            BnplInstalment snapshotInstalment,
            Instant now,
            SweepAccumulator acc) {
        String purchaseId = snapshotPurchase.getPurchaseId().getValue();
        int instalmentNumber = snapshotInstalment.getInstalmentNumber();
        String claimKey = purchaseId + "#" + instalmentNumber;
        if (!inFlightInstalments.add(claimKey)) {
            return;
        }
        try {
            Boolean claimed = transactionOps.execute(status -> collectionLedger.tryClaimForCollection(
                    purchaseId,
                    instalmentNumber,
                    snapshotPurchase.getFundingRail(),
                    snapshotPurchase.getFundingRef(),
                    snapshotInstalment.getAmountMinorUnits(),
                    now.plus(COLLECTION_LEASE),
                    now));
            if (!Boolean.TRUE.equals(claimed)) {
                return;
            }
            acc.evaluated++;
            try {
                String colRef = fundingCollectionPort.collectInstalment(
                        snapshotPurchase.getFundingRail(),
                        snapshotPurchase.getFundingRef(),
                        purchaseId,
                        instalmentNumber,
                        snapshotInstalment.getAmountMinorUnits(),
                        snapshotPurchase.getCurrency());
                settleSuccessInTx(snapshotPurchase, instalmentNumber, colRef, now, acc);
            } catch (BnplFundingCollectionPort.FundingCollectionException ex) {
                settleFailureInTx(snapshotPurchase, instalmentNumber, ex.reasonCode(), now, acc);
            } catch (RuntimeException ex) {
                log.warn("Unexpected collection error for purchaseId={} instalmentNumber={}",
                        purchaseId, instalmentNumber, ex);
                settleFailureInTx(snapshotPurchase, instalmentNumber, "COLLECTION_ADAPTER_ERROR", now, acc);
            }
        } finally {
            inFlightInstalments.remove(claimKey);
        }
    }

    private void settleSuccessInTx(
            BnplPurchase fallbackPurchase,
            int instalmentNumber,
            String colRef,
            Instant now,
            SweepAccumulator acc) {
        BnplDomainEvent event = transactionOps.execute(status -> {
            BnplPurchase purchase = purchaseRepository.findById(fallbackPurchase.getPurchaseId()).orElse(fallbackPurchase);
            BnplInstalment instalment = findInstalment(purchase, instalmentNumber);
            if (instalment.getStatus() == BnplInstalmentStatus.COLLECTED) {
                return null;
            }
            MerchantBnplLimit limit = loadLimit(purchase.getLimitId().getValue());
            instalment.markCollected(colRef, now);
            collectionLedger.markCollected(purchase.getPurchaseId().getValue(), instalmentNumber, colRef, now);
            purchaseRepository.save(purchase);
            limit.releaseUtilized(instalment.getAmountMinorUnits());
            limitRepository.save(limit);
            return new BnplInstalmentCollectedEvent(
                    UUID.randomUUID().toString(),
                    now,
                    purchase.getPurchaseId().getValue(),
                    purchase.getLimitId().getValue(),
                    instalment.getInstalmentNumber(),
                    instalment.getAmountMinorUnits(),
                    purchase.getCurrency(),
                    purchase.getFundingRail(),
                    colRef);
        });
        if (event != null) {
            acc.collected++;
            acc.collectedMinorUnits = Math.addExact(
                    acc.collectedMinorUnits,
                    ((BnplInstalmentCollectedEvent) event).amountMinorUnits());
            acc.events.add(event);
        }
    }

    private void settleFailureInTx(
            BnplPurchase fallbackPurchase,
            int instalmentNumber,
            String reasonCode,
            Instant now,
            SweepAccumulator acc) {
        BnplInstalmentFailedEvent event = transactionOps.execute(status -> {
            BnplPurchase purchase = purchaseRepository.findById(fallbackPurchase.getPurchaseId()).orElse(fallbackPurchase);
            BnplInstalment instalment = findInstalment(purchase, instalmentNumber);
            BnplInstalmentFailedEvent failedEvent = recordCollectionFailure(purchase, instalment, reasonCode, now);
            collectionLedger.markFailed(
                    purchase.getPurchaseId().getValue(),
                    instalmentNumber,
                    reasonCode,
                    instalment.getRetryAttempt(),
                    instalment.getStatus(),
                    instalment.getNextRetryAtUtc(),
                    now);
            return failedEvent;
        });
        acc.failed++;
        if (event != null) {
            acc.events.add(event);
        }
    }

    private CollectionSweepView finalizeSweep(
            String idempotencyKey,
            String requestHash,
            String traceparent,
            String mandateId,
            LocalDate asOfDate,
            SweepAccumulator acc) {
        return transactionOps.execute(status -> {
            List<BnplOutboxMessage> stagedEvents = toOutboxMessages(acc.events, traceparent, mandateId);
            CollectionSweepView view = new CollectionSweepView(
                    asOfDate, acc.evaluated, acc.collected, acc.failed, acc.collectedMinorUnits);
            idempotencyPort.save(idempotencyKey, requestHash, view);
            stagedEvents.forEach(outboxPort::enqueue);
            outboxPort.relayPending();
            return view;
        });
    }

    private static BnplInstalment findInstalment(BnplPurchase purchase, int instalmentNumber) {
        return purchase.getSchedule().stream()
                .filter(i -> i.getInstalmentNumber() == instalmentNumber)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Instalment " + instalmentNumber + " not found on purchase " + purchase.getPurchaseId().getValue()));
    }

    private static final class SweepAccumulator {
        int evaluated;
        int collected;
        int failed;
        long collectedMinorUnits;
        final List<BnplDomainEvent> events = new ArrayList<>();
    }

    private static final class FallbackCollectionLedger implements BnplCollectionLedgerPort {
        private final Map<String, BnplInstalmentStatus> states = new ConcurrentHashMap<>();

        @Override
        public boolean tryClaimForCollection(
                String purchaseId,
                int instalmentNumber,
                BnplFundingRail fundingRail,
                String fundingRef,
                long amountMinorUnits,
                Instant leaseExpiresAt,
                Instant now) {
            String key = purchaseId + "#" + instalmentNumber;
            BnplInstalmentStatus current = states.get(key);
            if (current == BnplInstalmentStatus.COLLECTED || current == BnplInstalmentStatus.FAILED) {
                return false;
            }
            states.put(key, BnplInstalmentStatus.SCHEDULED);
            return true;
        }

        @Override
        public void markCollected(String purchaseId, int instalmentNumber, String collectionRef, Instant now) {
            states.put(purchaseId + "#" + instalmentNumber, BnplInstalmentStatus.COLLECTED);
        }

        @Override
        public void markFailed(
                String purchaseId,
                int instalmentNumber,
                String reasonCode,
                int retryAttempt,
                BnplInstalmentStatus nextStatus,
                Instant nextRetryAtUtc,
                Instant now) {
            states.put(purchaseId + "#" + instalmentNumber, nextStatus);
        }

        @Override
        public void resetRetryBackoff(
                String purchaseId,
                int instalmentNumber,
                BnplFundingRail fundingRail,
                String fundingRef,
                Instant now) {
            // Domain instalment holds in-memory nextRetryAtUtc already reset
        }
    }

    private BnplInstalmentFailedEvent recordCollectionFailure(
            BnplPurchase purchase,
            BnplInstalment instalment,
            String reasonCode,
            Instant now) {
        Instant nextRetry = now.plus(Duration.ofDays(1));
        instalment.markCollectionFailed(reasonCode, maxRetryAttempts, nextRetry, now);
        purchaseRepository.save(purchase);
        return new BnplInstalmentFailedEvent(
                UUID.randomUUID().toString(),
                now,
                purchase.getPurchaseId().getValue(),
                purchase.getLimitId().getValue(),
                instalment.getInstalmentNumber(),
                instalment.getAmountMinorUnits(),
                purchase.getCurrency(),
                purchase.getFundingRail(),
                reasonCode,
                instalment.getRetryAttempt(),
                nextRetry);
    }

    private BnplPurchase loadPurchase(String purchaseId) {
        if (purchaseId == null || purchaseId.isBlank()) {
            throw new IllegalArgumentException("purchaseId must not be blank");
        }
        return purchaseRepository.findById(BnplPurchaseId.of(purchaseId))
                .orElseThrow(() -> new BnplPurchaseNotFoundException("BNPL purchase not found: " + purchaseId));
    }

    private MerchantBnplLimit loadLimit(String limitId) {
        if (limitId == null || limitId.isBlank()) {
            throw new IllegalArgumentException("limitId must not be blank");
        }
        return limitRepository.findById(BnplLimitId.of(limitId))
                .orElseThrow(() -> new BnplLimitNotFoundException("BNPL limit not found: " + limitId));
    }

    private List<BnplOutboxMessage> toOutboxMessages(
            List<BnplDomainEvent> events, String traceparent, String mandateId) {
        List<BnplOutboxMessage> messages = new ArrayList<>(events.size());
        for (BnplDomainEvent event : events) {
            messages.add(new BnplOutboxMessage(
                    event.eventId(),
                    event.eventType(),
                    CE_SPECVERSION,
                    CE_SOURCE,
                    event.occurredOn(),
                    traceparent,
                    mandateId,
                    event.aggregateKey(),
                    toJsonPayload(event)));
        }
        return messages;
    }

    private String toJsonPayload(BnplDomainEvent event) {
        Object payload = switch (event) {
            case BnplLimitAssignedEvent e -> new BnplLimitAssignedPayload(
                    e.limitId(),
                    e.customerRef(),
                    e.merchantId(),
                    e.approvedLimitMinorUnits(),
                    e.currency(),
                    e.maxInstalments(),
                    e.occurredOn());
            case BnplPurchaseCreatedEvent e -> new BnplPurchaseCreatedPayload(
                    e.purchaseId(),
                    e.limitId(),
                    e.orderId(),
                    e.merchantId(),
                    e.principalMinorUnits(),
                    e.currency(),
                    e.instalmentsCount(),
                    e.fundingRail(),
                    e.occurredOn());
            case BnplInstalmentCollectedEvent e -> new BnplInstalmentCollectedPayload(
                    e.purchaseId(),
                    e.limitId(),
                    e.instalmentNumber(),
                    e.amountMinorUnits(),
                    e.currency(),
                    e.fundingRail(),
                    e.collectionRef(),
                    e.occurredOn());
            case BnplInstalmentFailedEvent e -> new BnplInstalmentFailedPayload(
                    e.purchaseId(),
                    e.limitId(),
                    e.instalmentNumber(),
                    e.amountMinorUnits(),
                    e.currency(),
                    e.fundingRail(),
                    e.reasonCode(),
                    e.retryAttempt(),
                    e.nextRetryAtUtc(),
                    e.occurredOn());
        };
        return serializeCanonical(payload);
    }

    private String serializeCanonical(Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize canonical BNPL payload", ex);
        }
    }

    private static ObjectMapper defaultObjectMapper() {
        return new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    private static String normalizeMandateId(String mandateId) {
        if (mandateId == null || mandateId.isBlank()) {
            return null;
        }
        return mandateId.trim();
    }

    private static String resolveTraceparent(String traceparent) {
        if (traceparent == null) {
            return generateTraceparent();
        }
        if (!BnplOutboxMessage.TRACEPARENT_PATTERN.matcher(traceparent).matches()) {
            throw new IllegalArgumentException(
                    "traceparent must match W3C format with non-zero trace-id and parent-id");
        }
        return traceparent;
    }

    private static String generateTraceparent() {
        byte[] traceId = new byte[16];
        do {
            TRACE_RANDOM.nextBytes(traceId);
        } while (isAllZero(traceId));

        byte[] parentId = new byte[8];
        do {
            TRACE_RANDOM.nextBytes(parentId);
        } while (isAllZero(parentId));

        HexFormat hex = HexFormat.of();
        return "00-" + hex.formatHex(traceId) + "-" + hex.formatHex(parentId) + "-01";
    }

    private static boolean isAllZero(byte[] bytes) {
        for (byte b : bytes) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static BnplLimitView toLimitView(MerchantBnplLimit limit) {
        return new BnplLimitView(
                limit.getLimitId().getValue(),
                limit.getCustomerRef(),
                limit.getMerchantId(),
                limit.getApprovedLimitMinorUnits(),
                limit.getUtilizedMinorUnits(),
                limit.getAvailableMinorUnits(),
                limit.getCurrency(),
                limit.getMaxInstalments(),
                limit.getStatus(),
                limit.getAssignedAt());
    }

    private static BnplPurchaseView toPurchaseView(BnplPurchase purchase) {
        List<BnplInstalmentView> scheduleViews = purchase.getSchedule().stream()
                .map(i -> new BnplInstalmentView(
                        i.getInstalmentNumber(),
                        i.getDueDate(),
                        i.getAmountMinorUnits(),
                        i.getStatus(),
                        i.getRetryAttempt(),
                        i.getCollectionRef(),
                        i.getLastFailureReason(),
                        i.getNextRetryAtUtc()))
                .toList();
        return new BnplPurchaseView(
                purchase.getPurchaseId().getValue(),
                purchase.getLimitId().getValue(),
                purchase.getMerchantId(),
                purchase.getOrderId(),
                purchase.getPrincipalMinorUnits(),
                purchase.getCurrency(),
                purchase.getInstalmentsCount(),
                purchase.getFundingRail(),
                purchase.getFundingRef(),
                scheduleViews,
                purchase.getCreatedAt());
    }

    private static void requireValidIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || !IDEMPOTENCY_PATTERN.matcher(idempotencyKey).matches()) {
            throw new IllegalArgumentException("Idempotency-Key must match ^[a-zA-Z0-9_-]{16,64}$");
        }
    }

    private record LimitRequestFingerprint(
            String operation,
            String mandateId,
            AssignBnplLimitCommand command
    ) {
    }

    private record PurchaseRequestFingerprint(
            String operation,
            String mandateId,
            CreateBnplPurchaseCommand command
    ) {
    }

    private record CollectRequestFingerprint(
            String operation,
            String mandateId,
            LocalDate asOfDate
    ) {
    }

    private record UpdateFundingSourceFingerprint(
            String operation,
            String mandateId,
            String purchaseId,
            UpdateBnplFundingSourceCommand command
    ) {
    }

    private record RetryDunningFingerprint(
            String operation,
            String mandateId,
            String purchaseId
    ) {
    }

    private record BnplLimitAssignedPayload(
            String limitId,
            String customerRef,
            String merchantId,
            long approvedLimitMinorUnits,
            String currency,
            int maxInstalments,
            Instant assignedAtUtc
    ) {
    }

    private record BnplPurchaseCreatedPayload(
            String purchaseId,
            String limitId,
            String orderId,
            String merchantId,
            long principalMinorUnits,
            String currency,
            int instalmentsCount,
            BnplFundingRail fundingRail,
            Instant createdAtUtc
    ) {
    }

    private record BnplInstalmentCollectedPayload(
            String purchaseId,
            String limitId,
            int instalmentNumber,
            long amountMinorUnits,
            String currency,
            BnplFundingRail fundingRail,
            String collectionRef,
            Instant collectedAtUtc
    ) {
    }

    private record BnplInstalmentFailedPayload(
            String purchaseId,
            String limitId,
            int instalmentNumber,
            long amountMinorUnits,
            String currency,
            BnplFundingRail fundingRail,
            String reasonCode,
            int retryAttempt,
            Instant nextRetryAtUtc,
            Instant failedAtUtc
    ) {
    }
}
