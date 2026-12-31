package com.loanmanagement.runtime.ddh.multiwallet;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Application and domain service for ELMS-70:
 * [DDH] Multiple wallets per user and holder access restrictions.
 *
 * <p>Enforces CBUAE two-tier Digital Dirham holder eligibility, KYC verification, maximum active wallets
 * per holder, collective holding limits aggregated across all of a person's active wallets, optimistic
 * locking, SHA-256 hash-chained append-only audit trails, transactional outbox emission, and bounded
 * single-batch queries without N+1 loops.</p>
 */
@Service
public class DdhMultiWalletAccessService {

    public static final String DDH_CURRENCY = "AED";
    private static final UUID NIL_UUID = new UUID(0L, 0L);
    private static final Pattern SAFE_TOKEN_PATTERN = Pattern.compile("^[A-Za-z0-9._:-]{4,128}$");
    private static final Pattern INTERMEDIARY_PATTERN = Pattern.compile("^[A-Z0-9_-]{3,48}$");

    private final DdhMultiWalletStore store;
    private final DdhMultiWalletPolicy policy;
    private final Clock clock;

    @Autowired
    public DdhMultiWalletAccessService(DdhMultiWalletStore store) {
        this(store, DdhMultiWalletPolicy.defaults(), Clock.systemUTC());
    }

    public DdhMultiWalletAccessService(DdhMultiWalletStore store, DdhMultiWalletPolicy policy, Clock clock) {
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.policy = Objects.requireNonNull(policy, "policy must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public DdhMultiWalletPolicy policy() {
        return policy;
    }

    @Transactional(rollbackFor = Exception.class)
    public DdhWalletReceipt openWallet(DdhWalletOpenCommand cmd) {
        if (cmd == null) {
            throw new DdhValidationException("COMMAND_NULL", "DdhWalletOpenCommand must not be null");
        }
        ensureFeatureEnabled();
        validateTenantAndHolder(cmd.tenantId(), cmd.holderId());
        validateCurrency(cmd.currency());
        validateActorAndTokens(cmd.actorRole(), cmd.idempotencyKey(), cmd.correlationId());
        validateIntermediaryAndLabel(cmd.intermediaryCode(), cmd.walletLabel());

        DdhHolderType parsedHolderType = parseAndCheckHolderAccess(cmd.holderType(), cmd.kycVerified());

        String fingerprint = sha256("OPEN|" + cmd.tenantId() + "|" + cmd.holderId() + "|" + parsedHolderType.name()
                + "|" + cmd.intermediaryCode().trim() + "|" + cmd.walletLabel().trim() + "|" + DDH_CURRENCY);
        Optional<DdhWalletReceipt> replay = checkIdempotency(cmd.tenantId(), cmd.idempotencyKey(), fingerprint);
        if (replay.isPresent()) {
            return replay.get();
        }

        List<DdhWalletRecord> existing = store.findWalletsByHolder(
                cmd.tenantId(), cmd.holderId(), policy.maxQueryPageSize());
        ensureConsistentHolderType(existing, parsedHolderType);

        int activeCount = countActiveWallets(existing);
        if (activeCount >= policy.maxActiveWalletsPerHolder()) {
            throw new DdhHolderAccessRestrictedException(
                    "MAX_WALLETS_PER_HOLDER_EXCEEDED",
                    "Holder " + cmd.holderId() + " already holds " + activeCount
                            + " active Digital Dirham wallets (max " + policy.maxActiveWalletsPerHolder() + ")");
        }

        Instant now = clock.instant();
        UUID walletId = UUID.randomUUID();
        BigDecimal zero = zeroMoney();
        DdhWalletRecord record = new DdhWalletRecord(
                cmd.tenantId(),
                walletId,
                cmd.holderId(),
                parsedHolderType,
                cmd.intermediaryCode().trim(),
                cmd.walletLabel().trim(),
                DDH_CURRENCY,
                zero,
                DdhWalletControlStatus.BOOKED,
                0L,
                now,
                now
        );

        BigDecimal collectiveBalance = sumActiveBalance(existing);
        BigDecimal limit = policy.collectiveLimitFor(parsedHolderType);
        BigDecimal headroom = limit.subtract(collectiveBalance).max(zero);
        DdhCollectiveHolderSummary summary = new DdhCollectiveHolderSummary(
                cmd.tenantId(),
                cmd.holderId(),
                parsedHolderType,
                activeCount + 1,
                policy.maxActiveWalletsPerHolder(),
                collectiveBalance,
                limit,
                headroom,
                DDH_CURRENCY
        );

        DdhWalletAuditEntry auditEntry = buildAuditEntry(
                cmd.tenantId(),
                cmd.holderId(),
                walletId,
                DdhWalletAction.INITIATE_OPEN,
                DdhWalletControlStatus.INITIATED,
                DdhWalletControlStatus.BOOKED,
                zero,
                collectiveBalance,
                cmd.actorRole().trim(),
                cmd.correlationId().trim(),
                now
        );

        DdhMultiWalletOutboxEvent outboxEvent = buildOutboxEvent(
                record, summary, DdhWalletAction.INITIATE_OPEN, cmd.correlationId().trim(), now);

        DdhWalletReceipt freshReceipt = new DdhWalletReceipt(record, summary, auditEntry, outboxEvent, false);
        store.commitTransition(
                record,
                auditEntry,
                outboxEvent,
                new DdhMultiWalletStore.StoredDdhIdempotency(cmd.tenantId(), cmd.idempotencyKey(), fingerprint, freshReceipt)
        );
        return freshReceipt;
    }

    @Transactional(rollbackFor = Exception.class)
    public DdhWalletReceipt creditWallet(DdhWalletCreditCommand cmd) {
        if (cmd == null) {
            throw new DdhValidationException("COMMAND_NULL", "DdhWalletCreditCommand must not be null");
        }
        ensureFeatureEnabled();
        validateTenantAndHolder(cmd.tenantId(), cmd.holderId());
        if (cmd.walletId() == null || NIL_UUID.equals(cmd.walletId())) {
            throw new DdhValidationException("WALLET_ID_INVALID", "walletId must be a non-nil UUID");
        }
        validateCurrency(cmd.currency());
        BigDecimal normalizedAmount = validatePositiveAmount(cmd.amount());
        if (cmd.expectedVersion() < 0) {
            throw new DdhValidationException("EXPECTED_VERSION_NEGATIVE", "expectedVersion must be >= 0");
        }
        validateActorAndTokens(cmd.actorRole(), cmd.idempotencyKey(), cmd.correlationId());

        String fingerprint = sha256("CREDIT|" + cmd.tenantId() + "|" + cmd.holderId() + "|" + cmd.walletId()
                + "|" + normalizedAmount.toPlainString() + "|" + DDH_CURRENCY + "|" + cmd.expectedVersion());
        Optional<DdhWalletReceipt> replay = checkIdempotency(cmd.tenantId(), cmd.idempotencyKey(), fingerprint);
        if (replay.isPresent()) {
            return replay.get();
        }

        List<DdhWalletRecord> holderWallets = store.findWalletsByHolder(
                cmd.tenantId(), cmd.holderId(), policy.maxQueryPageSize());
        DdhWalletRecord target = resolveHolderWalletOrThrow(cmd.tenantId(), cmd.holderId(), cmd.walletId(), holderWallets);

        if (!target.status().isActiveForCollectiveLimit()) {
            throw new DdhHolderAccessRestrictedException(
                    "WALLET_NOT_ACTIVE",
                    "Cannot credit reversed/closed Digital Dirham wallet " + cmd.walletId());
        }
        if (target.version() != cmd.expectedVersion()) {
            throw new OptimisticLockingFailureException(
                    "Expected version " + cmd.expectedVersion() + " but found " + target.version()
                            + " for wallet " + cmd.walletId());
        }

        BigDecimal collectiveBefore = sumActiveBalance(holderWallets);
        BigDecimal limit = policy.collectiveLimitFor(target.holderType());
        BigDecimal projectedCollective = collectiveBefore.add(normalizedAmount);
        if (projectedCollective.compareTo(limit) > 0) {
            BigDecimal excess = projectedCollective.subtract(limit).setScale(2, RoundingMode.HALF_EVEN);
            throw new DdhCollectiveLimitExceededException(
                    collectiveBefore,
                    normalizedAmount,
                    limit,
                    excess,
                    "Collective Digital Dirham holding limit exceeded for holder " + cmd.holderId()
                            + ": collective=" + collectiveBefore + ", requested=" + normalizedAmount
                            + ", limit=" + limit + ", excess=" + excess
            );
        }

        Instant now = clock.instant();
        BigDecimal updatedWalletBalance = target.balance().add(normalizedAmount).setScale(2, RoundingMode.HALF_EVEN);
        DdhWalletRecord updated = new DdhWalletRecord(
                target.tenantId(),
                target.walletId(),
                target.holderId(),
                target.holderType(),
                target.intermediaryCode(),
                target.walletLabel(),
                DDH_CURRENCY,
                updatedWalletBalance,
                DdhWalletControlStatus.SETTLED,
                target.version() + 1L,
                target.createdAt(),
                now
        );

        int activeCount = countActiveWallets(holderWallets);
        BigDecimal headroom = limit.subtract(projectedCollective).setScale(2, RoundingMode.HALF_EVEN);
        DdhCollectiveHolderSummary summary = new DdhCollectiveHolderSummary(
                cmd.tenantId(),
                cmd.holderId(),
                target.holderType(),
                activeCount,
                policy.maxActiveWalletsPerHolder(),
                projectedCollective,
                limit,
                headroom,
                DDH_CURRENCY
        );

        DdhWalletAuditEntry auditEntry = buildAuditEntry(
                cmd.tenantId(),
                cmd.holderId(),
                target.walletId(),
                DdhWalletAction.EXECUTE_CREDIT,
                target.status(),
                DdhWalletControlStatus.SETTLED,
                normalizedAmount,
                projectedCollective,
                cmd.actorRole().trim(),
                cmd.correlationId().trim(),
                now
        );

        DdhMultiWalletOutboxEvent outboxEvent = buildOutboxEvent(
                updated, summary, DdhWalletAction.EXECUTE_CREDIT, cmd.correlationId().trim(), now);

        DdhWalletReceipt receipt = new DdhWalletReceipt(updated, summary, auditEntry, outboxEvent, false);
        store.commitTransition(
                updated,
                auditEntry,
                outboxEvent,
                new DdhMultiWalletStore.StoredDdhIdempotency(cmd.tenantId(), cmd.idempotencyKey(), fingerprint, receipt)
        );
        return receipt;
    }

    @Transactional(rollbackFor = Exception.class)
    public DdhWalletReceipt reverseOrCloseWallet(DdhWalletReverseCommand cmd) {
        if (cmd == null) {
            throw new DdhValidationException("COMMAND_NULL", "DdhWalletReverseCommand must not be null");
        }
        ensureFeatureEnabled();
        validateTenantAndHolder(cmd.tenantId(), cmd.holderId());
        if (cmd.walletId() == null || NIL_UUID.equals(cmd.walletId())) {
            throw new DdhValidationException("WALLET_ID_INVALID", "walletId must be a non-nil UUID");
        }
        if (cmd.expectedVersion() < 0) {
            throw new DdhValidationException("EXPECTED_VERSION_NEGATIVE", "expectedVersion must be >= 0");
        }
        if (cmd.reasonCode() == null || !SAFE_TOKEN_PATTERN.matcher(cmd.reasonCode().trim()).matches()) {
            throw new DdhValidationException("REASON_CODE_INVALID", "reasonCode must match safe token pattern");
        }
        validateActorAndTokens(cmd.actorRole(), cmd.idempotencyKey(), cmd.correlationId());

        String fingerprint = sha256("REVERSE|" + cmd.tenantId() + "|" + cmd.holderId() + "|" + cmd.walletId()
                + "|" + cmd.expectedVersion() + "|" + cmd.reasonCode().trim());
        Optional<DdhWalletReceipt> replay = checkIdempotency(cmd.tenantId(), cmd.idempotencyKey(), fingerprint);
        if (replay.isPresent()) {
            return replay.get();
        }

        List<DdhWalletRecord> holderWallets = store.findWalletsByHolder(
                cmd.tenantId(), cmd.holderId(), policy.maxQueryPageSize());
        DdhWalletRecord target = resolveHolderWalletOrThrow(cmd.tenantId(), cmd.holderId(), cmd.walletId(), holderWallets);

        if (target.status() == DdhWalletControlStatus.REVERSED) {
            throw new DdhHolderAccessRestrictedException(
                    "WALLET_ALREADY_REVERSED", "Wallet is already reversed: " + cmd.walletId());
        }
        if (target.version() != cmd.expectedVersion()) {
            throw new OptimisticLockingFailureException(
                    "Expected version " + cmd.expectedVersion() + " but found " + target.version()
                            + " for wallet " + cmd.walletId());
        }

        Instant now = clock.instant();
        BigDecimal sweptAmount = target.balance().negate().setScale(2, RoundingMode.HALF_EVEN);
        BigDecimal collectiveBefore = sumActiveBalance(holderWallets);
        BigDecimal collectiveAfter = collectiveBefore.subtract(target.balance()).setScale(2, RoundingMode.HALF_EVEN);
        BigDecimal limit = policy.collectiveLimitFor(target.holderType());

        DdhWalletRecord reversed = new DdhWalletRecord(
                target.tenantId(),
                target.walletId(),
                target.holderId(),
                target.holderType(),
                target.intermediaryCode(),
                target.walletLabel(),
                DDH_CURRENCY,
                zeroMoney(),
                DdhWalletControlStatus.REVERSED,
                target.version() + 1L,
                target.createdAt(),
                now
        );

        int remainingActiveCount = Math.max(0, countActiveWallets(holderWallets) - 1);
        DdhCollectiveHolderSummary summary = new DdhCollectiveHolderSummary(
                cmd.tenantId(),
                cmd.holderId(),
                target.holderType(),
                remainingActiveCount,
                policy.maxActiveWalletsPerHolder(),
                collectiveAfter,
                limit,
                limit.subtract(collectiveAfter).max(zeroMoney()),
                DDH_CURRENCY
        );

        DdhWalletAuditEntry auditEntry = buildAuditEntry(
                cmd.tenantId(),
                cmd.holderId(),
                target.walletId(),
                DdhWalletAction.CONTROL_REVERSE,
                target.status(),
                DdhWalletControlStatus.REVERSED,
                sweptAmount,
                collectiveAfter,
                cmd.actorRole().trim(),
                cmd.correlationId().trim(),
                now
        );

        DdhMultiWalletOutboxEvent outboxEvent = buildOutboxEvent(
                reversed, summary, DdhWalletAction.CONTROL_REVERSE, cmd.correlationId().trim(), now);

        DdhWalletReceipt receipt = new DdhWalletReceipt(reversed, summary, auditEntry, outboxEvent, false);
        store.commitTransition(
                reversed,
                auditEntry,
                outboxEvent,
                new DdhMultiWalletStore.StoredDdhIdempotency(cmd.tenantId(), cmd.idempotencyKey(), fingerprint, receipt)
        );
        return receipt;
    }

    @Transactional(readOnly = true)
    public DdhCollectiveLimitCheckResult checkCollectiveHoldingLimit(
            UUID tenantId,
            UUID holderId,
            BigDecimal requestedAmount
    ) {
        ensureFeatureEnabled();
        validateTenantAndHolder(tenantId, holderId);
        BigDecimal normalizedAmount = validateNonNegativeAmount(requestedAmount);

        List<DdhWalletRecord> holderWallets = store.findWalletsByHolder(
                tenantId, holderId, policy.maxQueryPageSize());
        if (holderWallets.isEmpty()) {
            throw new DdhValidationException("HOLDER_HAS_NO_WALLETS",
                    "No Digital Dirham wallets found for holder " + holderId);
        }

        DdhHolderType holderType = holderWallets.getFirst().holderType();
        int activeCount = countActiveWallets(holderWallets);
        BigDecimal collectiveBalance = sumActiveBalance(holderWallets);
        BigDecimal limit = policy.collectiveLimitFor(holderType);
        BigDecimal projected = collectiveBalance.add(normalizedAmount).setScale(2, RoundingMode.HALF_EVEN);
        BigDecimal remaining = limit.subtract(collectiveBalance).max(zeroMoney()).setScale(2, RoundingMode.HALF_EVEN);
        BigDecimal excess = projected.compareTo(limit) > 0
                ? projected.subtract(limit).setScale(2, RoundingMode.HALF_EVEN)
                : zeroMoney();
        boolean within = projected.compareTo(limit) <= 0;

        return new DdhCollectiveLimitCheckResult(
                tenantId,
                holderId,
                holderType,
                activeCount,
                collectiveBalance,
                normalizedAmount,
                projected,
                limit,
                remaining,
                excess,
                within
        );
    }

    @Transactional(readOnly = true)
    public List<DdhWalletRecord> listHolderWallets(UUID tenantId, UUID holderId) {
        validateTenantAndHolder(tenantId, holderId);
        return store.findWalletsByHolder(tenantId, holderId, policy.maxQueryPageSize());
    }

    @Transactional(readOnly = true)
    public DdhAuditVerificationReport verifyHolderAuditTrail(UUID tenantId, UUID holderId) {
        validateTenantAndHolder(tenantId, holderId);
        List<DdhWalletRecord> wallets = store.findWalletsByHolder(tenantId, holderId, policy.maxQueryPageSize());
        List<DdhWalletAuditEntry> entries = store.findAuditEntries(tenantId, holderId);

        String expectedPrev = DdhWalletAuditEntry.GENESIS_HASH;
        long expectedSeq = 1L;
        boolean chainIntact = true;
        BigDecimal auditedNet = zeroMoney();

        for (DdhWalletAuditEntry entry : entries) {
            String recomputed = computeAuditHash(
                    entry.tenantId(),
                    entry.holderId(),
                    entry.walletId(),
                    entry.sequenceNumber(),
                    entry.action(),
                    entry.fromStatus(),
                    entry.toStatus(),
                    entry.deltaAmount(),
                    entry.collectiveBalanceAfter(),
                    entry.actorRole(),
                    entry.correlationId(),
                    entry.previousHash(),
                    entry.recordedAt()
            );
            if (entry.sequenceNumber() != expectedSeq
                    || !expectedPrev.equals(entry.previousHash())
                    || !recomputed.equals(entry.entryHash())) {
                chainIntact = false;
            }
            auditedNet = auditedNet.add(entry.deltaAmount()).setScale(2, RoundingMode.HALF_EVEN);
            expectedPrev = entry.entryHash();
            expectedSeq++;
        }

        BigDecimal activeCollective = sumActiveBalance(wallets);
        BigDecimal variance = activeCollective.subtract(auditedNet).abs().setScale(2, RoundingMode.HALF_EVEN);
        boolean reconciled = chainIntact && variance.compareTo(BigDecimal.ZERO) == 0;

        return new DdhAuditVerificationReport(
                tenantId,
                holderId,
                entries.size(),
                countActiveWallets(wallets),
                chainIntact,
                reconciled,
                activeCollective,
                auditedNet,
                variance,
                expectedPrev
        );
    }

    private void ensureFeatureEnabled() {
        if (!policy.enabled()) {
            throw new DdhHolderAccessRestrictedException(
                    "DDH_MULTI_WALLET_FEATURE_DISABLED",
                    "Digital Dirham multi-wallet access feature flag is disabled");
        }
    }

    private DdhHolderType parseAndCheckHolderAccess(String rawHolderType, boolean kycVerified) {
        if (rawHolderType == null || rawHolderType.isBlank()) {
            throw new DdhValidationException("HOLDER_TYPE_MISSING", "holderType is required");
        }
        String normalized = rawHolderType.trim().toUpperCase(Locale.ROOT);
        DdhHolderType parsed;
        try {
            parsed = DdhHolderType.valueOf(normalized);
        } catch (IllegalArgumentException ex) {
            throw new DdhHolderAccessRestrictedException(
                    "HOLDER_TYPE_NOT_ALLOWED",
                    "Holder type is not allowed to hold Digital Dirham: " + normalized);
        }
        if (!parsed.isEligible()) {
            throw new DdhHolderAccessRestrictedException(
                    "HOLDER_TYPE_NOT_ALLOWED",
                    "Holder type is prohibited from opening a Digital Dirham wallet: " + parsed.name());
        }
        if (!kycVerified) {
            throw new DdhHolderAccessRestrictedException(
                    "KYC_VERIFICATION_REQUIRED",
                    "Verified LFI/SVF KYC is mandatory before opening a Digital Dirham wallet");
        }
        return parsed;
    }

    private static void ensureConsistentHolderType(List<DdhWalletRecord> existing, DdhHolderType requestedType) {
        if (!existing.isEmpty() && existing.getFirst().holderType() != requestedType) {
            throw new DdhValidationException(
                    "HOLDER_TYPE_MISMATCH",
                    "Holder already registered as " + existing.getFirst().holderType()
                            + ", cannot open wallet as " + requestedType);
        }
    }

    private DdhWalletRecord resolveHolderWalletOrThrow(
            UUID tenantId,
            UUID holderId,
            UUID walletId,
            List<DdhWalletRecord> holderWallets
    ) {
        for (DdhWalletRecord record : holderWallets) {
            if (record.walletId().equals(walletId)) {
                return record;
            }
        }
        if (store.existsWalletAnyTenant(walletId)) {
            throw new SecurityException("Cross-tenant or cross-holder access denied for wallet " + walletId);
        }
        throw new DdhValidationException("WALLET_NOT_FOUND", "Digital Dirham wallet not found: " + walletId);
    }

    private Optional<DdhWalletReceipt> checkIdempotency(UUID tenantId, String idempotencyKey, String fingerprint) {
        Optional<DdhMultiWalletStore.StoredDdhIdempotency> existing = store.findIdempotency(tenantId, idempotencyKey);
        if (existing.isEmpty()) {
            return Optional.empty();
        }
        DdhMultiWalletStore.StoredDdhIdempotency stored = existing.get();
        if (!stored.commandFingerprint().equals(fingerprint)) {
            throw new DdhIdempotencyConflictException(
                    "Idempotency key reused with conflicting payload: " + idempotencyKey);
        }
        return Optional.of(stored.receipt().asReplayed());
    }

    private DdhWalletAuditEntry buildAuditEntry(
            UUID tenantId,
            UUID holderId,
            UUID walletId,
            DdhWalletAction action,
            DdhWalletControlStatus fromStatus,
            DdhWalletControlStatus toStatus,
            BigDecimal deltaAmount,
            BigDecimal collectiveBalanceAfter,
            String actorRole,
            String correlationId,
            Instant now
    ) {
        List<DdhWalletAuditEntry> previous = store.findAuditEntries(tenantId, holderId);
        long nextSeq = previous.size() + 1L;
        String prevHash = previous.isEmpty()
                ? DdhWalletAuditEntry.GENESIS_HASH
                : previous.getLast().entryHash();
        String entryHash = computeAuditHash(
                tenantId,
                holderId,
                walletId,
                nextSeq,
                action,
                fromStatus,
                toStatus,
                deltaAmount,
                collectiveBalanceAfter,
                actorRole,
                correlationId,
                prevHash,
                now
        );
        return new DdhWalletAuditEntry(
                tenantId,
                UUID.randomUUID(),
                holderId,
                walletId,
                nextSeq,
                action,
                fromStatus,
                toStatus,
                deltaAmount,
                collectiveBalanceAfter,
                actorRole,
                correlationId,
                prevHash,
                entryHash,
                now
        );
    }

    private static DdhMultiWalletOutboxEvent buildOutboxEvent(
            DdhWalletRecord wallet,
            DdhCollectiveHolderSummary summary,
            DdhWalletAction action,
            String correlationId,
            Instant now
    ) {
        String payload = "{\"walletId\":\"" + wallet.walletId()
                + "\",\"holderId\":\"" + wallet.holderId()
                + "\",\"holderType\":\"" + wallet.holderType().name()
                + "\",\"action\":\"" + action.name()
                + "\",\"status\":\"" + wallet.status().name()
                + "\",\"walletBalance\":\"" + wallet.balance().toPlainString()
                + "\",\"collectiveBalance\":\"" + summary.collectiveBalance().toPlainString()
                + "\",\"collectiveLimit\":\"" + summary.collectiveHoldingLimit().toPlainString()
                + "\",\"activeWalletCount\":" + summary.activeWalletCount()
                + ",\"currency\":\"" + DDH_CURRENCY + "\"}";
        return new DdhMultiWalletOutboxEvent(
                wallet.tenantId(),
                UUID.randomUUID(),
                wallet.holderId(),
                wallet.walletId(),
                DdhMultiWalletOutboxEvent.EVENT_TYPE,
                payload,
                correlationId,
                now
        );
    }

    private void validateTenantAndHolder(UUID tenantId, UUID holderId) {
        if (tenantId == null || NIL_UUID.equals(tenantId)) {
            throw new DdhValidationException("TENANT_ID_INVALID", "tenantId must be a non-nil UUID");
        }
        if (holderId == null || NIL_UUID.equals(holderId)) {
            throw new DdhValidationException("HOLDER_ID_INVALID", "holderId must be a non-nil UUID");
        }
    }

    private static void validateCurrency(String currency) {
        if (currency == null || !DDH_CURRENCY.equals(currency.trim())) {
            throw new DdhValidationException(
                    "CURRENCY_NOT_AED",
                    "Digital Dirham wallets strictly require ISO 4217 AED currency; got: " + currency);
        }
    }

    private void validateActorAndTokens(String actorRole, String idempotencyKey, String correlationId) {
        if (actorRole == null || actorRole.isBlank() || !policy.allowedActorRoles().contains(actorRole.trim())) {
            throw new DdhValidationException("ACTOR_ROLE_UNAUTHORIZED",
                    "Unauthorized actorRole for Digital Dirham multi-wallet operation: " + actorRole);
        }
        if (idempotencyKey == null || !SAFE_TOKEN_PATTERN.matcher(idempotencyKey).matches()) {
            throw new DdhValidationException("IDEMPOTENCY_KEY_INVALID",
                    "idempotencyKey must be 4..128 safe characters without whitespace");
        }
        if (correlationId == null || !SAFE_TOKEN_PATTERN.matcher(correlationId).matches()) {
            throw new DdhValidationException("CORRELATION_ID_INVALID",
                    "correlationId must be 4..128 safe characters without whitespace");
        }
    }

    private static void validateIntermediaryAndLabel(String intermediaryCode, String walletLabel) {
        if (intermediaryCode == null || !INTERMEDIARY_PATTERN.matcher(intermediaryCode.trim()).matches()) {
            throw new DdhValidationException("INTERMEDIARY_CODE_INVALID",
                    "intermediaryCode must be 3..48 uppercase alphanumeric/hyphen characters");
        }
        if (walletLabel == null || walletLabel.trim().length() < 2 || walletLabel.trim().length() > 80) {
            throw new DdhValidationException("WALLET_LABEL_INVALID",
                    "walletLabel must be between 2 and 80 characters");
        }
    }

    private static BigDecimal validatePositiveAmount(BigDecimal amount) {
        if (amount == null || amount.scale() > 2 || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new DdhValidationException("AMOUNT_INVALID",
                    "Amount must be positive with scale <= 2");
        }
        return amount.setScale(2, RoundingMode.HALF_EVEN);
    }

    private static BigDecimal validateNonNegativeAmount(BigDecimal amount) {
        if (amount == null || amount.scale() > 2 || amount.compareTo(BigDecimal.ZERO) < 0) {
            throw new DdhValidationException("AMOUNT_INVALID",
                    "Amount must be non-negative with scale <= 2");
        }
        return amount.setScale(2, RoundingMode.HALF_EVEN);
    }

    private static int countActiveWallets(List<DdhWalletRecord> wallets) {
        int count = 0;
        for (DdhWalletRecord w : wallets) {
            if (w.status().isActiveForCollectiveLimit()) {
                count++;
            }
        }
        return count;
    }

    private static BigDecimal sumActiveBalance(List<DdhWalletRecord> wallets) {
        BigDecimal total = zeroMoney();
        for (DdhWalletRecord w : wallets) {
            if (w.status().isActiveForCollectiveLimit()) {
                total = total.add(w.balance());
            }
        }
        return total.setScale(2, RoundingMode.HALF_EVEN);
    }

    private static BigDecimal zeroMoney() {
        return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_EVEN);
    }

    private static String computeAuditHash(
            UUID tenantId,
            UUID holderId,
            UUID walletId,
            long sequenceNumber,
            DdhWalletAction action,
            DdhWalletControlStatus fromStatus,
            DdhWalletControlStatus toStatus,
            BigDecimal deltaAmount,
            BigDecimal collectiveBalanceAfter,
            String actorRole,
            String correlationId,
            String previousHash,
            Instant recordedAt
    ) {
        return sha256(tenantId + "|" + holderId + "|" + walletId + "|" + sequenceNumber + "|"
                + action.name() + "|" + fromStatus.name() + "|" + toStatus.name() + "|"
                + deltaAmount.toPlainString() + "|" + collectiveBalanceAfter.toPlainString() + "|"
                + actorRole + "|" + correlationId + "|" + previousHash + "|" + recordedAt);
    }

    private static String sha256(String raw) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }
}
