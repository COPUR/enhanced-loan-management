package com.loanmanagement.bnpl.application.service;

import com.loanmanagement.bnpl.application.command.AssignBnplLimitCommand;
import com.loanmanagement.bnpl.application.command.CreateBnplPurchaseCommand;
import com.loanmanagement.bnpl.application.command.RunDueCollectionsCommand;
import com.loanmanagement.bnpl.application.exception.BnplLimitNotFoundException;
import com.loanmanagement.bnpl.application.exception.ConsentRequiredException;
import com.loanmanagement.bnpl.application.exception.InsufficientBnplLimitException;
import com.loanmanagement.bnpl.application.port.BnplIdempotencyPort;
import com.loanmanagement.bnpl.application.port.BnplMandatePort;
import com.loanmanagement.bnpl.application.port.BnplOutboxMessage;
import com.loanmanagement.bnpl.application.port.BnplOutboxPort;
import com.loanmanagement.bnpl.application.view.BnplInstalmentView;
import com.loanmanagement.bnpl.application.view.BnplLimitView;
import com.loanmanagement.bnpl.application.view.BnplPurchaseView;
import com.loanmanagement.bnpl.application.view.CollectionSweepView;
import com.loanmanagement.bnpl.domain.event.BnplDomainEvent;
import com.loanmanagement.bnpl.domain.event.BnplInstalmentCollectedEvent;
import com.loanmanagement.bnpl.domain.event.BnplInstalmentFailedEvent;
import com.loanmanagement.bnpl.domain.event.BnplLimitAssignedEvent;
import com.loanmanagement.bnpl.domain.event.BnplPurchaseCreatedEvent;
import com.loanmanagement.bnpl.domain.model.BnplInstalment;
import com.loanmanagement.bnpl.domain.model.BnplLimitId;
import com.loanmanagement.bnpl.domain.model.BnplPurchase;
import com.loanmanagement.bnpl.domain.model.BnplPurchaseId;
import com.loanmanagement.bnpl.domain.model.MerchantBnplLimit;
import com.loanmanagement.bnpl.domain.port.BnplFundingCollectionPort;
import com.loanmanagement.bnpl.domain.port.BnplLimitRepository;
import com.loanmanagement.bnpl.domain.port.BnplPurchaseRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
@Transactional
public class MerchantBnplService {

    private static final String CE_SPECVERSION = "1.0";
    private static final String CE_SOURCE = "urn:bank:svc-ln-merchant-bnpl:lend";
    private static final String DEFAULT_TRACEPARENT = "00-00000000000000000000000000000000-0000000000000001-01";
    private static final Pattern IDEMPOTENCY_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{16,64}$");

    private final BnplLimitRepository limitRepository;
    private final BnplPurchaseRepository purchaseRepository;
    private final BnplFundingCollectionPort fundingCollectionPort;
    private final BnplOutboxPort outboxPort;
    private final BnplIdempotencyPort idempotencyPort;
    private final BnplMandatePort mandatePort;
    private final Clock clock;
    private final int configuredMaxInstalments;
    private final int maxRetryAttempts;

    @Autowired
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
        this.limitRepository = Objects.requireNonNull(limitRepository);
        this.purchaseRepository = Objects.requireNonNull(purchaseRepository);
        this.fundingCollectionPort = Objects.requireNonNull(fundingCollectionPort);
        this.outboxPort = Objects.requireNonNull(outboxPort);
        this.idempotencyPort = Objects.requireNonNull(idempotencyPort);
        this.mandatePort = Objects.requireNonNull(mandatePort);
        this.clock = Objects.requireNonNull(clock);
        if (configuredMaxInstalments < 2 || configuredMaxInstalments > MerchantBnplLimit.HARD_MAX_INSTALMENTS) {
            throw new IllegalArgumentException("configuredMaxInstalments must be between 2 and 12");
        }
        this.configuredMaxInstalments = configuredMaxInstalments;
        this.maxRetryAttempts = maxRetryAttempts;
    }

    public BnplLimitView assignLimit(
            AssignBnplLimitCommand cmd,
            String idempotencyKey,
            String traceparent,
            String mandateId) {
        Objects.requireNonNull(cmd, "AssignBnplLimitCommand must not be null");
        requireValidIdempotencyKey(idempotencyKey);
        String requestHash = idempotencyPort.hashPayload(
                "LIMIT|" + cmd.customerRef() + "|" + cmd.merchantId() + "|" + cmd.approvedLimitMinorUnits()
                        + "|" + cmd.currency() + "|" + cmd.maxInstalments() + "|" + cmd.consentGranted());
        Optional<BnplLimitView> replay = idempotencyPort.findReplay(idempotencyKey, requestHash, BnplLimitView.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        if (!cmd.consentGranted()) {
            throw new ConsentRequiredException("Explicit customer consent is required for BNPL limit assignment");
        }
        mandatePort.verifyAllowed(mandateId, "ASSIGN_BNPL_LIMIT", cmd.approvedLimitMinorUnits());

        int effectiveMax = Math.min(cmd.maxInstalments(), configuredMaxInstalments);
        if (cmd.maxInstalments() > configuredMaxInstalments) {
            throw new IllegalArgumentException("maxInstalments exceeds configured cap of " + configuredMaxInstalments);
        }

        Instant now = Instant.now(clock);
        MerchantBnplLimit limit = MerchantBnplLimit.assign(
                BnplLimitId.generate(),
                cmd.customerRef(),
                cmd.merchantId(),
                cmd.approvedLimitMinorUnits(),
                cmd.currency(),
                effectiveMax,
                true,
                now);
        limitRepository.save(limit);
        publishEvents(limit.getDomainEvents(), traceparent, mandateId);
        limit.clearDomainEvents();

        BnplLimitView view = toLimitView(limit);
        idempotencyPort.save(idempotencyKey, requestHash, view);
        return view;
    }

    @Transactional(readOnly = true)
    public BnplLimitView getLimit(String limitId) {
        return toLimitView(loadLimit(limitId));
    }

    public BnplPurchaseView createPurchase(
            CreateBnplPurchaseCommand cmd,
            String idempotencyKey,
            String traceparent,
            String mandateId) {
        Objects.requireNonNull(cmd, "CreateBnplPurchaseCommand must not be null");
        requireValidIdempotencyKey(idempotencyKey);
        String requestHash = idempotencyPort.hashPayload(
                "PURCHASE|" + cmd.limitId() + "|" + cmd.orderId() + "|" + cmd.amountMinorUnits()
                        + "|" + cmd.currency() + "|" + cmd.instalmentsCount() + "|" + cmd.fundingRail()
                        + "|" + cmd.fundingRef() + "|" + cmd.purchaseDate());
        Optional<BnplPurchaseView> replay = idempotencyPort.findReplay(idempotencyKey, requestHash, BnplPurchaseView.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        mandatePort.verifyAllowed(mandateId, "CREATE_BNPL_PURCHASE", cmd.amountMinorUnits());
        MerchantBnplLimit limit = loadLimit(cmd.limitId());

        if (cmd.amountMinorUnits() > limit.getAvailableMinorUnits()) {
            throw new InsufficientBnplLimitException(
                    "Insufficient BNPL available limit for " + cmd.limitId()
                            + "; requested=" + cmd.amountMinorUnits()
                            + ", available=" + limit.getAvailableMinorUnits());
        }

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
        publishEvents(limit.getDomainEvents(), traceparent, mandateId);
        limit.clearDomainEvents();

        BnplPurchaseView view = toPurchaseView(purchase);
        idempotencyPort.save(idempotencyKey, requestHash, view);
        return view;
    }

    public CollectionSweepView collectDueInstalments(
            RunDueCollectionsCommand cmd,
            String idempotencyKey,
            String traceparent,
            String mandateId) {
        Objects.requireNonNull(cmd, "RunDueCollectionsCommand must not be null");
        Objects.requireNonNull(cmd.asOfDate(), "asOfDate must not be null");
        requireValidIdempotencyKey(idempotencyKey);
        String requestHash = idempotencyPort.hashPayload("COLLECT|" + cmd.asOfDate());
        Optional<CollectionSweepView> replay = idempotencyPort.findReplay(
                idempotencyKey, requestHash, CollectionSweepView.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        mandatePort.verifyAllowed(mandateId, "COLLECT_BNPL_INSTALMENTS", 0L);

        Instant now = Instant.now(clock);
        int evaluated = 0;
        int collected = 0;
        int failed = 0;
        long collectedMinorUnits = 0L;

        for (BnplPurchase purchase : purchaseRepository.findAll()) {
            for (BnplInstalment instalment : purchase.getSchedule()) {
                if (!instalment.isDueOnOrBefore(cmd.asOfDate())) {
                    continue;
                }
                evaluated++;
                try {
                    String colRef = fundingCollectionPort.collectInstalment(
                            purchase.getFundingRail(),
                            purchase.getFundingRef(),
                            purchase.getPurchaseId().getValue(),
                            instalment.getInstalmentNumber(),
                            instalment.getAmountMinorUnits(),
                            purchase.getCurrency());
                    instalment.markCollected(colRef, now);
                    purchaseRepository.save(purchase);

                    MerchantBnplLimit limit = loadLimit(purchase.getLimitId().getValue());
                    limit.releaseUtilized(instalment.getAmountMinorUnits());
                    limitRepository.save(limit);

                    collected++;
                    collectedMinorUnits = Math.addExact(collectedMinorUnits, instalment.getAmountMinorUnits());

                    publishEvents(List.of(new BnplInstalmentCollectedEvent(
                            UUID.randomUUID().toString(),
                            now,
                            purchase.getPurchaseId().getValue(),
                            purchase.getLimitId().getValue(),
                            instalment.getInstalmentNumber(),
                            instalment.getAmountMinorUnits(),
                            purchase.getCurrency(),
                            purchase.getFundingRail(),
                            colRef)), traceparent, mandateId);
                } catch (BnplFundingCollectionPort.FundingCollectionException ex) {
                    Instant nextRetry = now.plus(Duration.ofDays(1));
                    instalment.markCollectionFailed(ex.reasonCode(), maxRetryAttempts, nextRetry, now);
                    purchaseRepository.save(purchase);
                    failed++;

                    publishEvents(List.of(new BnplInstalmentFailedEvent(
                            UUID.randomUUID().toString(),
                            now,
                            purchase.getPurchaseId().getValue(),
                            purchase.getLimitId().getValue(),
                            instalment.getInstalmentNumber(),
                            instalment.getAmountMinorUnits(),
                            purchase.getCurrency(),
                            purchase.getFundingRail(),
                            ex.reasonCode(),
                            instalment.getRetryAttempt(),
                            nextRetry)), traceparent, mandateId);
                }
            }
        }

        CollectionSweepView view = new CollectionSweepView(
                cmd.asOfDate(), evaluated, collected, failed, collectedMinorUnits);
        idempotencyPort.save(idempotencyKey, requestHash, view);
        return view;
    }

    private MerchantBnplLimit loadLimit(String limitId) {
        if (limitId == null || limitId.isBlank()) {
            throw new IllegalArgumentException("limitId must not be blank");
        }
        return limitRepository.findById(BnplLimitId.of(limitId))
                .orElseThrow(() -> new BnplLimitNotFoundException("BNPL limit not found: " + limitId));
    }

    private void publishEvents(List<BnplDomainEvent> events, String traceparent, String mandateId) {
        String normalizedTraceparent = (traceparent == null || traceparent.isBlank()) ? DEFAULT_TRACEPARENT : traceparent;
        for (BnplDomainEvent event : events) {
            outboxPort.enqueue(new BnplOutboxMessage(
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
    }

    private static String toJsonPayload(BnplDomainEvent event) {
        return switch (event) {
            case BnplLimitAssignedEvent e -> String.format(
                    "{\"limitId\":\"%s\",\"customerRef\":\"%s\",\"merchantId\":\"%s\",\"approvedLimitMinorUnits\":%d,\"currency\":\"%s\",\"maxInstalments\":%d,\"assignedAtUtc\":\"%s\"}",
                    esc(e.limitId()), esc(e.customerRef()), esc(e.merchantId()),
                    e.approvedLimitMinorUnits(), esc(e.currency()), e.maxInstalments(), e.occurredOn());
            case BnplPurchaseCreatedEvent e -> String.format(
                    "{\"purchaseId\":\"%s\",\"limitId\":\"%s\",\"orderId\":\"%s\",\"merchantId\":\"%s\",\"principalMinorUnits\":%d,\"currency\":\"%s\",\"instalmentsCount\":%d,\"fundingRail\":\"%s\",\"createdAtUtc\":\"%s\"}",
                    esc(e.purchaseId()), esc(e.limitId()), esc(e.orderId()), esc(e.merchantId()),
                    e.principalMinorUnits(), esc(e.currency()), e.instalmentsCount(), e.fundingRail().name(), e.occurredOn());
            case BnplInstalmentCollectedEvent e -> String.format(
                    "{\"purchaseId\":\"%s\",\"limitId\":\"%s\",\"instalmentNumber\":%d,\"amountMinorUnits\":%d,\"currency\":\"%s\",\"fundingRail\":\"%s\",\"collectionRef\":\"%s\",\"collectedAtUtc\":\"%s\"}",
                    esc(e.purchaseId()), esc(e.limitId()), e.instalmentNumber(), e.amountMinorUnits(),
                    esc(e.currency()), e.fundingRail().name(), esc(e.collectionRef()), e.occurredOn());
            case BnplInstalmentFailedEvent e -> String.format(
                    "{\"purchaseId\":\"%s\",\"limitId\":\"%s\",\"instalmentNumber\":%d,\"amountMinorUnits\":%d,\"currency\":\"%s\",\"fundingRail\":\"%s\",\"reasonCode\":\"%s\",\"retryAttempt\":%d,\"nextRetryAtUtc\":\"%s\",\"failedAtUtc\":\"%s\"}",
                    esc(e.purchaseId()), esc(e.limitId()), e.instalmentNumber(), e.amountMinorUnits(),
                    esc(e.currency()), e.fundingRail().name(), esc(e.reasonCode()), e.retryAttempt(),
                    e.nextRetryAtUtc(), e.occurredOn());
        };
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
                        i.getRetryAttempt()))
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
                scheduleViews,
                purchase.getCreatedAt());
    }

    private static void requireValidIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || !IDEMPOTENCY_PATTERN.matcher(idempotencyKey).matches()) {
            throw new IllegalArgumentException("Idempotency-Key must match ^[a-zA-Z0-9_-]{16,64}$");
        }
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
