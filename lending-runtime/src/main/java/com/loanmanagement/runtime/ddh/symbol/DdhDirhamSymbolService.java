package com.loanmanagement.runtime.ddh.symbol;

import com.loanmanagement.runtime.config.LendingRuntimeProperties;
import com.loanmanagement.runtime.ddh.multiwallet.DdhMultiWalletPolicy;
import com.loanmanagement.runtime.ddh.multiwallet.DdhMultiWalletStore;
import com.loanmanagement.runtime.ddh.multiwallet.DdhWalletRecord;
import com.loanmanagement.runtime.ddh.multiwallet.InMemoryDdhMultiWalletStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Application and domain service for ELMS-71:
 * [DDH] Official Dirham symbol support in wallets, statements and APIs.
 *
 * <p>Implements CBUAE official Dirham symbol rendering (Unicode 18.0 U+20C3 for physical and
 * circular Digital Dirham CBDC forms, left-placed with non-breaking space, mutually exclusive
 * with AED, clean AED/Arabic fallback when unsupported) while strictly preserving ISO 4217
 * {@code AED} in all API payloads, database records, audit trails, and outbox events.</p>
 */
@Service
public class DdhDirhamSymbolService {

    private static final UUID NIL_UUID = new UUID(0L, 0L);
    private static final Pattern SAFE_TOKEN_PATTERN = Pattern.compile("^[A-Za-z0-9._:-]{4,128}$");
    private static final Pattern PERIOD_PATTERN = Pattern.compile("^20\\d{2}-(0[1-9]|1[0-2])$");
    private static final Pattern ENTRY_REF_PATTERN = Pattern.compile("^[A-Za-z0-9._:-]{4,64}$");

    private final DdhDirhamSymbolStore store;
    private final DdhMultiWalletStore walletStore;
    private final DdhDirhamSymbolPolicy policy;
    private final DdhMultiWalletPolicy multiWalletPolicy;
    private final Clock clock;

    @Autowired
    public DdhDirhamSymbolService(
            DdhDirhamSymbolStore store,
            DdhMultiWalletStore walletStore,
            LendingRuntimeProperties properties
    ) {
        this(store, walletStore, DdhDirhamSymbolPolicy.fromProperties(properties), DdhMultiWalletPolicy.defaults(),
                Clock.systemUTC());
    }

    public DdhDirhamSymbolService(
            DdhDirhamSymbolStore store,
            DdhMultiWalletStore walletStore,
            DdhDirhamSymbolPolicy policy,
            Clock clock
    ) {
        this(store, walletStore, policy, DdhMultiWalletPolicy.defaults(), clock);
    }

    public DdhDirhamSymbolService(
            DdhDirhamSymbolStore store,
            DdhDirhamSymbolPolicy policy,
            Clock clock
    ) {
        this(store, new InMemoryDdhMultiWalletStore(), policy, DdhMultiWalletPolicy.defaults(), clock);
    }

    private DdhDirhamSymbolService(
            DdhDirhamSymbolStore store,
            DdhMultiWalletStore walletStore,
            DdhDirhamSymbolPolicy policy,
            DdhMultiWalletPolicy multiWalletPolicy,
            Clock clock
    ) {
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.walletStore = Objects.requireNonNull(walletStore, "walletStore must not be null");
        this.policy = Objects.requireNonNull(policy, "policy must not be null");
        this.multiWalletPolicy = Objects.requireNonNull(multiWalletPolicy, "multiWalletPolicy must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public DdhDirhamSymbolPolicy policy() {
        return policy;
    }

    @Transactional(readOnly = true)
    public DirhamRenderedAmount formatAmount(
            BigDecimal amount,
            String currency,
            DirhamForm dirhamForm,
            ClientSymbolSupport clientCapability
    ) {
        ensureFeatureEnabled();
        validateIso4217Aed(currency);
        BigDecimal normalized = validateMoneyAmount(amount);
        DirhamForm resolvedForm = dirhamForm == null ? policy.defaultDirhamForm() : dirhamForm;
        ClientSymbolSupport resolvedCapability = clientCapability == null
                ? policy.defaultClientCapability()
                : clientCapability;
        return renderNormalizedAed(normalized, resolvedForm, resolvedCapability);
    }

    @Transactional(readOnly = true)
    public DdhWalletDisplayView renderWalletDisplay(
            UUID tenantId,
            UUID holderId,
            UUID walletId,
            DirhamForm dirhamForm,
            ClientSymbolSupport clientCapability
    ) {
        ensureFeatureEnabled();
        validateTenantAndHolder(tenantId, holderId);
        validateWalletId(walletId);

        DirhamForm resolvedForm = dirhamForm == null ? policy.defaultDirhamForm() : dirhamForm;
        ClientSymbolSupport resolvedCapability = clientCapability == null
                ? policy.defaultClientCapability()
                : clientCapability;

        // Single bounded holder batch query (zero N+1)
        List<DdhWalletRecord> holderWallets = walletStore.findWalletsByHolder(
                tenantId, holderId, policy.maxQueryPageSize());
        DdhWalletRecord target = resolveWalletOrThrow(walletId, holderWallets);
        validateIso4217Aed(target.currency());

        BigDecimal collectiveBalance = zeroMoney();
        for (DdhWalletRecord wallet : holderWallets) {
            if (wallet.status().isActiveForCollectiveLimit()) {
                collectiveBalance = collectiveBalance.add(wallet.balance());
            }
        }
        collectiveBalance = collectiveBalance.setScale(2, RoundingMode.HALF_EVEN);
        BigDecimal collectiveLimit = multiWalletPolicy.collectiveLimitFor(target.holderType());

        return new DdhWalletDisplayView(
                tenantId,
                holderId,
                target.walletId(),
                target.walletLabel(),
                target.balance().setScale(2, RoundingMode.HALF_EVEN),
                DirhamSymbolConstants.ISO_4217_AED,
                renderNormalizedAed(target.balance(), resolvedForm, resolvedCapability),
                collectiveBalance,
                renderNormalizedAed(collectiveBalance, resolvedForm, resolvedCapability),
                collectiveLimit,
                renderNormalizedAed(collectiveLimit, resolvedForm, resolvedCapability),
                clock.instant()
        );
    }

    @Transactional(rollbackFor = Exception.class)
    public DdhStatementReceipt issueStatement(DdhIssueStatementCommand cmd) {
        if (cmd == null) {
            throw new DdhSymbolValidationException("COMMAND_NULL", "DdhIssueStatementCommand must not be null");
        }
        ensureFeatureEnabled();
        validateTenantAndHolder(cmd.tenantId(), cmd.holderId());
        validateWalletId(cmd.walletId());
        validateStatementPeriod(cmd.statementPeriod());
        validateIso4217Aed(cmd.currency());
        BigDecimal opening = validateNonNegativeMoney(cmd.openingBalance(), "OPENING_BALANCE_INVALID");
        BigDecimal closing = validateNonNegativeMoney(cmd.closingBalance(), "CLOSING_BALANCE_INVALID");
        DirhamForm form = DirhamForm.parse(cmd.dirhamForm());
        ClientSymbolSupport capability = ClientSymbolSupport.parseStrict(cmd.clientCapability());
        validateActorAndTokens(cmd.actorRole(), cmd.idempotencyKey(), cmd.correlationId());

        if (cmd.lines() == null || cmd.lines().isEmpty()) {
            throw new DdhSymbolValidationException("STATEMENT_LINES_EMPTY", "At least one statement line is required");
        }
        if (cmd.lines().size() > policy.maxStatementLines()) {
            throw new DdhSymbolValidationException(
                    "STATEMENT_LINES_LIMIT_EXCEEDED",
                    "Statement line count " + cmd.lines().size() + " exceeds budget " + policy.maxStatementLines());
        }

        List<DdhStatementLineView> renderedLines = new ArrayList<>(cmd.lines().size());
        BigDecimal running = opening;
        StringBuilder linesCanonical = new StringBuilder();
        int lineNumber = 1;
        for (DdhStatementLineInput input : cmd.lines()) {
            if (input == null) {
                throw new DdhSymbolValidationException("STATEMENT_LINE_NULL", "Statement line item must not be null");
            }
            validateLineInput(input);
            BigDecimal amt = input.signedAmount().setScale(2, RoundingMode.HALF_EVEN);
            running = running.add(amt).setScale(2, RoundingMode.HALF_EVEN);
            DirhamRenderedAmount renderedLineAmt = renderNormalizedAed(amt, form, capability);
            renderedLines.add(new DdhStatementLineView(
                    lineNumber++,
                    input.entryRef().trim(),
                    input.description().trim(),
                    amt,
                    DirhamSymbolConstants.ISO_4217_AED,
                    renderedLineAmt,
                    input.postedAt()
            ));
            linesCanonical.append(input.entryRef().trim())
                    .append('|').append(amt.toPlainString())
                    .append('|').append(input.postedAt())
                    .append(';');
        }

        if (running.compareTo(closing) != 0) {
            throw new DdhSymbolValidationException(
                    "STATEMENT_BALANCE_RECONCILIATION_MISMATCH",
                    "Statement reconciliation failed: opening(" + opening.toPlainString()
                            + ") + lines = " + running.toPlainString()
                            + " != closing(" + closing.toPlainString() + ")");
        }

        String fingerprint = sha256("ISSUE_STMT|" + cmd.tenantId() + "|" + cmd.holderId() + "|" + cmd.walletId()
                + "|" + cmd.statementPeriod().trim() + "|" + DirhamSymbolConstants.ISO_4217_AED
                + "|" + opening.toPlainString() + "|" + closing.toPlainString()
                + "|" + form.name() + "|" + capability.name() + "|" + linesCanonical);

        Optional<DdhStatementReceipt> replay = checkIdempotency(cmd.tenantId(), cmd.idempotencyKey(), fingerprint);
        if (replay.isPresent()) {
            return replay.get();
        }

        Instant now = clock.instant();
        UUID statementId = UUID.randomUUID();
        DdhStatementRecord record = new DdhStatementRecord(
                cmd.tenantId(),
                statementId,
                cmd.holderId(),
                cmd.walletId(),
                cmd.statementPeriod().trim(),
                DirhamSymbolConstants.ISO_4217_AED,
                form,
                capability,
                opening,
                closing,
                renderNormalizedAed(opening, form, capability),
                renderNormalizedAed(closing, form, capability),
                renderedLines,
                DdhStatementControlStatus.SETTLED,
                0L,
                now,
                now
        );

        DdhSymbolAuditEntry auditEntry = buildAuditEntry(
                cmd.tenantId(),
                cmd.holderId(),
                statementId,
                DdhStatementAction.INITIATE_STATEMENT,
                DdhStatementControlStatus.INITIATED,
                DdhStatementControlStatus.SETTLED,
                closing,
                form,
                capability,
                cmd.actorRole().trim(),
                cmd.correlationId().trim(),
                now
        );

        DdhSymbolOutboxEvent outboxEvent = buildOutboxEvent(
                record, DdhStatementAction.INITIATE_STATEMENT, cmd.correlationId().trim(), now);

        DdhStatementReceipt receipt = new DdhStatementReceipt(record, auditEntry, outboxEvent, false);
        store.commitTransition(
                record,
                auditEntry,
                outboxEvent,
                new DdhDirhamSymbolStore.StoredSymbolIdempotency(cmd.tenantId(), cmd.idempotencyKey(), fingerprint, receipt)
        );
        return receipt;
    }

    @Transactional(readOnly = true)
    public DdhStatementRecord getStatement(
            UUID tenantId,
            UUID holderId,
            UUID statementId,
            ClientSymbolSupport clientOverride
    ) {
        ensureFeatureEnabled();
        validateTenantAndHolder(tenantId, holderId);
        validateStatementId(statementId);

        Optional<DdhStatementRecord> found = store.findStatement(tenantId, statementId);
        if (found.isEmpty()) {
            if (store.existsStatementAnyTenant(statementId)) {
                throw new SecurityException("Cross-tenant access denied for statement " + statementId);
            }
            throw new DdhSymbolValidationException("STATEMENT_NOT_FOUND", "Statement not found: " + statementId);
        }
        DdhStatementRecord record = found.get();
        if (!record.holderId().equals(holderId)) {
            throw new SecurityException("Cross-holder access denied for statement " + statementId);
        }
        if (clientOverride == null || clientOverride == record.clientCapability()) {
            return record;
        }
        return rerenderForCapability(record, clientOverride);
    }

    @Transactional(readOnly = true)
    public List<DdhStatementRecord> listHolderStatements(UUID tenantId, UUID holderId, int limit) {
        ensureFeatureEnabled();
        validateTenantAndHolder(tenantId, holderId);
        int effectiveLimit = Math.min(Math.max(1, limit), policy.maxQueryPageSize());
        return store.findStatementsByHolder(tenantId, holderId, effectiveLimit);
    }

    @Transactional(rollbackFor = Exception.class)
    public DdhStatementReceipt voidStatement(DdhVoidStatementCommand cmd) {
        if (cmd == null) {
            throw new DdhSymbolValidationException("COMMAND_NULL", "DdhVoidStatementCommand must not be null");
        }
        ensureFeatureEnabled();
        validateTenantAndHolder(cmd.tenantId(), cmd.holderId());
        validateStatementId(cmd.statementId());
        if (cmd.expectedVersion() < 0) {
            throw new DdhSymbolValidationException("EXPECTED_VERSION_NEGATIVE", "expectedVersion must be >= 0");
        }
        if (cmd.reasonCode() == null || !SAFE_TOKEN_PATTERN.matcher(cmd.reasonCode().trim()).matches()) {
            throw new DdhSymbolValidationException("REASON_CODE_INVALID", "reasonCode must match safe token pattern");
        }
        validateActorAndTokens(cmd.actorRole(), cmd.idempotencyKey(), cmd.correlationId());

        String fingerprint = sha256("VOID_STMT|" + cmd.tenantId() + "|" + cmd.holderId() + "|" + cmd.statementId()
                + "|" + cmd.expectedVersion() + "|" + cmd.reasonCode().trim());
        Optional<DdhStatementReceipt> replay = checkIdempotency(cmd.tenantId(), cmd.idempotencyKey(), fingerprint);
        if (replay.isPresent()) {
            return replay.get();
        }

        Optional<DdhStatementRecord> found = store.findStatement(cmd.tenantId(), cmd.statementId());
        if (found.isEmpty()) {
            if (store.existsStatementAnyTenant(cmd.statementId())) {
                throw new SecurityException("Cross-tenant void denied for statement " + cmd.statementId());
            }
            throw new DdhSymbolValidationException("STATEMENT_NOT_FOUND", "Statement not found: " + cmd.statementId());
        }
        DdhStatementRecord current = found.get();
        if (!current.holderId().equals(cmd.holderId())) {
            throw new SecurityException("Cross-holder void denied for statement " + cmd.statementId());
        }
        if (current.status() == DdhStatementControlStatus.REVERSED) {
            throw new DdhSymbolValidationException(
                    "STATEMENT_ALREADY_REVERSED", "Statement is already reversed: " + cmd.statementId());
        }
        if (current.version() != cmd.expectedVersion()) {
            throw new OptimisticLockingFailureException(
                    "Expected statement version " + cmd.expectedVersion() + " but found " + current.version());
        }

        Instant now = clock.instant();
        DdhStatementRecord voided = new DdhStatementRecord(
                current.tenantId(),
                current.statementId(),
                current.holderId(),
                current.walletId(),
                current.statementPeriod(),
                DirhamSymbolConstants.ISO_4217_AED,
                current.dirhamForm(),
                current.clientCapability(),
                current.openingBalance(),
                current.closingBalance(),
                current.openingBalanceDisplay(),
                current.closingBalanceDisplay(),
                current.lines(),
                DdhStatementControlStatus.REVERSED,
                current.version() + 1L,
                current.issuedAt(),
                now
        );

        DdhSymbolAuditEntry auditEntry = buildAuditEntry(
                cmd.tenantId(),
                cmd.holderId(),
                current.statementId(),
                DdhStatementAction.CONTROL_VOID,
                current.status(),
                DdhStatementControlStatus.REVERSED,
                current.closingBalance(),
                current.dirhamForm(),
                current.clientCapability(),
                cmd.actorRole().trim(),
                cmd.correlationId().trim(),
                now
        );

        DdhSymbolOutboxEvent outboxEvent = buildOutboxEvent(
                voided, DdhStatementAction.CONTROL_VOID, cmd.correlationId().trim(), now);

        DdhStatementReceipt receipt = new DdhStatementReceipt(voided, auditEntry, outboxEvent, false);
        store.commitTransition(
                voided,
                auditEntry,
                outboxEvent,
                new DdhDirhamSymbolStore.StoredSymbolIdempotency(cmd.tenantId(), cmd.idempotencyKey(), fingerprint, receipt)
        );
        return receipt;
    }

    @Transactional(readOnly = true)
    public DdhSymbolAuditVerificationReport verifyStatementAuditTrail(UUID tenantId, UUID holderId) {
        validateTenantAndHolder(tenantId, holderId);
        List<DdhStatementRecord> statements = store.findStatementsByHolder(tenantId, holderId, policy.maxQueryPageSize());
        List<DdhSymbolAuditEntry> entries = store.findAuditEntries(tenantId, holderId);

        String expectedPrev = DdhSymbolAuditEntry.GENESIS_HASH;
        long expectedSeq = 1L;
        boolean chainIntact = true;
        boolean isoAedPreserved = true;

        for (DdhSymbolAuditEntry entry : entries) {
            if (!DirhamSymbolConstants.ISO_4217_AED.equals(entry.currency())) {
                isoAedPreserved = false;
            }
            String recomputed = computeAuditHash(
                    entry.tenantId(),
                    entry.holderId(),
                    entry.statementId(),
                    entry.sequenceNumber(),
                    entry.action(),
                    entry.fromStatus(),
                    entry.toStatus(),
                    entry.closingBalance(),
                    entry.currency(),
                    entry.dirhamForm(),
                    entry.clientCapability(),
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
            expectedPrev = entry.entryHash();
            expectedSeq++;
        }

        int activeCount = 0;
        for (DdhStatementRecord statement : statements) {
            if (!DirhamSymbolConstants.ISO_4217_AED.equals(statement.currency())) {
                isoAedPreserved = false;
            }
            if (statement.status().isActive()) {
                activeCount++;
            }
        }

        return new DdhSymbolAuditVerificationReport(
                tenantId,
                holderId,
                entries.size(),
                activeCount,
                chainIntact,
                isoAedPreserved,
                expectedPrev
        );
    }

    private static DirhamRenderedAmount renderNormalizedAed(
            BigDecimal amount,
            DirhamForm form,
            ClientSymbolSupport capability
    ) {
        BigDecimal normalized = amount.setScale(2, RoundingMode.HALF_EVEN);
        boolean negative = normalized.signum() < 0;
        BigDecimal abs = normalized.abs();
        String numericPart = formatUsDecimal(abs);

        String symbol = switch (capability) {
            case UNICODE_U20C3, VECTOR_SVG_BADGE -> DirhamSymbolConstants.OFFICIAL_UNICODE_SYMBOL;
            case LEGACY_FALLBACK -> DirhamSymbolConstants.ISO_4217_AED;
            case ARABIC_FALLBACK -> DirhamSymbolConstants.ARABIC_FALLBACK_SYMBOL;
        };
        String formatted = (negative ? "-" : "")
                + symbol + DirhamSymbolConstants.NON_BREAKING_SPACE + numericPart;

        return new DirhamRenderedAmount(
                normalized,
                DirhamSymbolConstants.ISO_4217_AED,
                form,
                capability,
                symbol,
                DirhamSymbolConstants.OFFICIAL_CODE_POINT,
                formatted,
                capability.supportsOfficialSymbol(),
                capability.fallbackApplied(),
                form.assetId(),
                DirhamSymbolConstants.MIN_DIGITAL_SIZE_PX,
                DirhamSymbolConstants.MIN_PRINT_SIZE_PT,
                DirhamSymbolConstants.STANDALONE_CLEARSPACE_RATIO
        );
    }

    private static DdhStatementRecord rerenderForCapability(
            DdhStatementRecord source,
            ClientSymbolSupport capability
    ) {
        List<DdhStatementLineView> updatedLines = new ArrayList<>(source.lines().size());
        for (DdhStatementLineView line : source.lines()) {
            updatedLines.add(new DdhStatementLineView(
                    line.lineNumber(),
                    line.entryRef(),
                    line.description(),
                    line.amount(),
                    DirhamSymbolConstants.ISO_4217_AED,
                    renderNormalizedAed(line.amount(), source.dirhamForm(), capability),
                    line.postedAt()
            ));
        }
        return new DdhStatementRecord(
                source.tenantId(),
                source.statementId(),
                source.holderId(),
                source.walletId(),
                source.statementPeriod(),
                DirhamSymbolConstants.ISO_4217_AED,
                source.dirhamForm(),
                capability,
                source.openingBalance(),
                source.closingBalance(),
                renderNormalizedAed(source.openingBalance(), source.dirhamForm(), capability),
                renderNormalizedAed(source.closingBalance(), source.dirhamForm(), capability),
                updatedLines,
                source.status(),
                source.version(),
                source.issuedAt(),
                source.updatedAt()
        );
    }

    private static String formatUsDecimal(BigDecimal absAmount) {
        DecimalFormatSymbols symbols = DecimalFormatSymbols.getInstance(Locale.US);
        DecimalFormat df = new DecimalFormat("#,##0.00", symbols);
        df.setRoundingMode(RoundingMode.HALF_EVEN);
        return df.format(absAmount);
    }

    private DdhWalletRecord resolveWalletOrThrow(UUID walletId, List<DdhWalletRecord> holderWallets) {
        for (DdhWalletRecord record : holderWallets) {
            if (record.walletId().equals(walletId)) {
                return record;
            }
        }
        if (walletStore.existsWalletAnyTenant(walletId)) {
            throw new SecurityException("Cross-tenant or cross-holder access denied for wallet " + walletId);
        }
        throw new DdhSymbolValidationException("WALLET_NOT_FOUND", "Digital Dirham wallet not found: " + walletId);
    }

    private void ensureFeatureEnabled() {
        if (!policy.enabled()) {
            throw new DdhSymbolFeatureDisabledException(
                    "DDH_DIRHAM_SYMBOL_FEATURE_DISABLED",
                    "Official Dirham symbol support feature flag is disabled");
        }
    }

    private Optional<DdhStatementReceipt> checkIdempotency(UUID tenantId, String idempotencyKey, String fingerprint) {
        Optional<DdhDirhamSymbolStore.StoredSymbolIdempotency> existing =
                store.findIdempotency(tenantId, idempotencyKey);
        if (existing.isEmpty()) {
            return Optional.empty();
        }
        DdhDirhamSymbolStore.StoredSymbolIdempotency stored = existing.get();
        if (!stored.commandFingerprint().equals(fingerprint)) {
            throw new DdhSymbolIdempotencyConflictException(
                    "Idempotency key reused with conflicting statement payload: " + idempotencyKey);
        }
        return Optional.of(stored.receipt().asReplayed());
    }

    private DdhSymbolAuditEntry buildAuditEntry(
            UUID tenantId,
            UUID holderId,
            UUID statementId,
            DdhStatementAction action,
            DdhStatementControlStatus fromStatus,
            DdhStatementControlStatus toStatus,
            BigDecimal closingBalance,
            DirhamForm form,
            ClientSymbolSupport capability,
            String actorRole,
            String correlationId,
            Instant now
    ) {
        List<DdhSymbolAuditEntry> previous = store.findAuditEntries(tenantId, holderId);
        long nextSeq = previous.size() + 1L;
        String prevHash = previous.isEmpty()
                ? DdhSymbolAuditEntry.GENESIS_HASH
                : previous.getLast().entryHash();
        String entryHash = computeAuditHash(
                tenantId,
                holderId,
                statementId,
                nextSeq,
                action,
                fromStatus,
                toStatus,
                closingBalance,
                DirhamSymbolConstants.ISO_4217_AED,
                form.name(),
                capability.name(),
                actorRole,
                correlationId,
                prevHash,
                now
        );
        return new DdhSymbolAuditEntry(
                tenantId,
                UUID.randomUUID(),
                holderId,
                statementId,
                nextSeq,
                action,
                fromStatus,
                toStatus,
                closingBalance,
                DirhamSymbolConstants.ISO_4217_AED,
                form.name(),
                capability.name(),
                actorRole,
                correlationId,
                prevHash,
                entryHash,
                now
        );
    }

    private static DdhSymbolOutboxEvent buildOutboxEvent(
            DdhStatementRecord statement,
            DdhStatementAction action,
            String correlationId,
            Instant now
    ) {
        String payload = "{\"statementId\":\"" + statement.statementId()
                + "\",\"holderId\":\"" + statement.holderId()
                + "\",\"walletId\":\"" + statement.walletId()
                + "\",\"period\":\"" + statement.statementPeriod()
                + "\",\"action\":\"" + action.name()
                + "\",\"status\":\"" + statement.status().name()
                + "\",\"openingBalance\":\"" + statement.openingBalance().toPlainString()
                + "\",\"closingBalance\":\"" + statement.closingBalance().toPlainString()
                + "\",\"dirhamForm\":\"" + statement.dirhamForm().name()
                + "\",\"clientCapability\":\"" + statement.clientCapability().name()
                + "\",\"currency\":\"" + DirhamSymbolConstants.ISO_4217_AED + "\"}";
        return new DdhSymbolOutboxEvent(
                statement.tenantId(),
                UUID.randomUUID(),
                statement.holderId(),
                statement.statementId(),
                DdhSymbolOutboxEvent.EVENT_TYPE,
                payload,
                correlationId,
                now
        );
    }

    private static void validateIso4217Aed(String currency) {
        if (currency == null || !DirhamSymbolConstants.ISO_4217_AED.equals(currency.trim())) {
            throw new DdhSymbolValidationException(
                    "CURRENCY_CODE_NOT_ISO_AED",
                    "API payloads must strictly use ISO 4217 currency code AED (never symbol glyphs); got: " + currency);
        }
    }

    private static BigDecimal validateMoneyAmount(BigDecimal amount) {
        if (amount == null || amount.scale() > 2) {
            throw new DdhSymbolValidationException("AMOUNT_INVALID", "amount must be non-null with scale <= 2");
        }
        return amount.setScale(2, RoundingMode.HALF_EVEN);
    }

    private static BigDecimal validateNonNegativeMoney(BigDecimal amount, String code) {
        if (amount == null || amount.scale() > 2 || amount.compareTo(BigDecimal.ZERO) < 0) {
            throw new DdhSymbolValidationException(code, "Balance must be non-negative with scale <= 2");
        }
        return amount.setScale(2, RoundingMode.HALF_EVEN);
    }

    private static void validateLineInput(DdhStatementLineInput input) {
        if (input.entryRef() == null || !ENTRY_REF_PATTERN.matcher(input.entryRef().trim()).matches()) {
            throw new DdhSymbolValidationException("ENTRY_REF_INVALID", "entryRef must be 4..64 safe characters");
        }
        if (input.description() == null || input.description().trim().length() < 2
                || input.description().trim().length() > 120) {
            throw new DdhSymbolValidationException("DESCRIPTION_INVALID", "description must be 2..120 characters");
        }
        validateIso4217Aed(input.currency());
        if (input.signedAmount() == null || input.signedAmount().scale() > 2
                || input.signedAmount().compareTo(BigDecimal.ZERO) == 0) {
            throw new DdhSymbolValidationException("LINE_AMOUNT_INVALID", "signedAmount must be non-zero with scale <= 2");
        }
        if (input.postedAt() == null) {
            throw new DdhSymbolValidationException("POSTED_AT_REQUIRED", "postedAt is required");
        }
    }

    private static void validateTenantAndHolder(UUID tenantId, UUID holderId) {
        if (tenantId == null || NIL_UUID.equals(tenantId)) {
            throw new DdhSymbolValidationException("TENANT_ID_INVALID", "tenantId must be a non-nil UUID");
        }
        if (holderId == null || NIL_UUID.equals(holderId)) {
            throw new DdhSymbolValidationException("HOLDER_ID_INVALID", "holderId must be a non-nil UUID");
        }
    }

    private static void validateWalletId(UUID walletId) {
        if (walletId == null || NIL_UUID.equals(walletId)) {
            throw new DdhSymbolValidationException("WALLET_ID_INVALID", "walletId must be a non-nil UUID");
        }
    }

    private static void validateStatementId(UUID statementId) {
        if (statementId == null || NIL_UUID.equals(statementId)) {
            throw new DdhSymbolValidationException("STATEMENT_ID_INVALID", "statementId must be a non-nil UUID");
        }
    }

    private static void validateStatementPeriod(String period) {
        if (period == null || !PERIOD_PATTERN.matcher(period.trim()).matches()) {
            throw new DdhSymbolValidationException("STATEMENT_PERIOD_INVALID", "statementPeriod must match YYYY-MM");
        }
    }

    private void validateActorAndTokens(String actorRole, String idempotencyKey, String correlationId) {
        if (actorRole == null || actorRole.isBlank() || !policy.allowedActorRoles().contains(actorRole.trim())) {
            throw new DdhSymbolValidationException("ACTOR_ROLE_UNAUTHORIZED",
                    "Unauthorized actorRole for Digital Dirham statement operation: " + actorRole);
        }
        if (idempotencyKey == null || !SAFE_TOKEN_PATTERN.matcher(idempotencyKey).matches()) {
            throw new DdhSymbolValidationException("IDEMPOTENCY_KEY_INVALID",
                    "idempotencyKey must be 4..128 safe characters without whitespace");
        }
        if (correlationId == null || !SAFE_TOKEN_PATTERN.matcher(correlationId).matches()) {
            throw new DdhSymbolValidationException("CORRELATION_ID_INVALID",
                    "correlationId must be 4..128 safe characters without whitespace");
        }
    }

    private static BigDecimal zeroMoney() {
        return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_EVEN);
    }

    private static String computeAuditHash(
            UUID tenantId,
            UUID holderId,
            UUID statementId,
            long sequenceNumber,
            DdhStatementAction action,
            DdhStatementControlStatus fromStatus,
            DdhStatementControlStatus toStatus,
            BigDecimal closingBalance,
            String currency,
            String dirhamForm,
            String clientCapability,
            String actorRole,
            String correlationId,
            String previousHash,
            Instant recordedAt
    ) {
        return sha256(tenantId + "|" + holderId + "|" + statementId + "|" + sequenceNumber + "|"
                + action.name() + "|" + fromStatus.name() + "|" + toStatus.name() + "|"
                + closingBalance.toPlainString() + "|" + currency + "|" + dirhamForm + "|"
                + clientCapability + "|" + actorRole + "|" + correlationId + "|"
                + previousHash + "|" + recordedAt);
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
