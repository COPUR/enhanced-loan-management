package com.loanmanagement.runtime.repayment.validation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Deterministic, fail-closed input validator for loan repayment reconciliation commands.
 * Collects all field-level and cross-field principal/interest split violations in a single pass
 * before any schedule, ledger, idempotency, audit trail, or outbox state is touched.
 */
public class RepaymentInputValidator {

    private static final UUID NIL_UUID = new UUID(0L, 0L);
    private static final Pattern SAFE_TOKEN_PATTERN = Pattern.compile("^[A-Za-z0-9._:-]+$");
    private static final Pattern STRICT_DECIMAL_PATTERN = Pattern.compile("^[+-]?[0-9]+(\\.[0-9]+)?$");
    private static final Pattern STRICT_ISO_CURRENCY = Pattern.compile("^[A-Z]{3}$");
    private static final Pattern STRICT_CHANNEL_PATTERN = Pattern.compile("^[A-Z][A-Z0-9_]{2,31}$");
    private static final Pattern STRICT_ROLE_PATTERN = Pattern.compile("^[a-z][a-z0-9-]{1,63}$");
    private static final Pattern ANY_WHITESPACE = Pattern.compile(".*\\s+.*", Pattern.DOTALL);
    private static final int MIN_CORRELATION_LENGTH = 4;
    private static final int MAX_CORRELATION_LENGTH = 128;

    private final RepaymentValidationPolicy policy;
    private final Clock clock;

    public RepaymentInputValidator(RepaymentValidationPolicy policy, Clock clock) {
        this.policy = Objects.requireNonNull(policy, "policy must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public ValidatedRepaymentCommand validate(RawRepaymentCommand raw) {
        if (raw == null) {
            throw new RepaymentInputValidationException(List.of(
                    new RepaymentValidationViolation("command", "COMMAND_NULL", "Repayment command must not be null")
            ));
        }

        List<RepaymentValidationViolation> violations = new ArrayList<>();

        UUID tenantId = validateUuid(raw.tenantId(), "tenantId", "TENANT_ID", violations);
        UUID loanId = validateUuid(raw.loanId(), "loanId", "LOAN_ID", violations);
        validateIdempotencyKey(raw.idempotencyKey(), violations);
        BigDecimal paymentAmount = validatePaymentAmount(raw.paymentAmount(), violations);
        SplitPortions splitPortions = validateOptionalSplitPortions(
                raw.expectedPrincipalPortion(),
                raw.expectedInterestPortion(),
                paymentAmount,
                violations
        );
        validateCurrency(raw.currency(), violations);
        validatePaymentChannel(raw.paymentChannel(), violations);
        validateActorRole(raw.actorRole(), violations);
        validateCorrelationId(raw.correlationId(), violations);
        validateValueDate(raw.paymentValueDate(), violations);
        validateExpectedVersion(raw.expectedVersion(), violations);

        if (!violations.isEmpty()) {
            throw new RepaymentInputValidationException(violations);
        }

        BigDecimal normalizedAmount = paymentAmount.setScale(policy.maxMonetaryScale(), RoundingMode.HALF_EVEN);
        BigDecimal normalizedPrincipal = splitPortions.principal() == null
                ? null
                : splitPortions.principal().setScale(policy.maxMonetaryScale(), RoundingMode.HALF_EVEN);
        BigDecimal normalizedInterest = splitPortions.interest() == null
                ? null
                : splitPortions.interest().setScale(policy.maxMonetaryScale(), RoundingMode.HALF_EVEN);

        String fingerprint = computeCommandFingerprint(
                tenantId,
                loanId,
                normalizedAmount,
                normalizedPrincipal,
                normalizedInterest,
                raw.currency(),
                raw.paymentChannel(),
                raw.actorRole(),
                raw.paymentValueDate()
        );

        return new ValidatedRepaymentCommand(
                tenantId,
                loanId,
                raw.idempotencyKey(),
                normalizedAmount,
                normalizedPrincipal,
                normalizedInterest,
                raw.currency(),
                raw.paymentChannel(),
                raw.actorRole(),
                raw.correlationId(),
                raw.paymentValueDate(),
                raw.expectedVersion(),
                fingerprint
        );
    }

    private UUID validateUuid(
            String rawValue,
            String field,
            String codePrefix,
            List<RepaymentValidationViolation> violations
    ) {
        if (rawValue == null || rawValue.isBlank()) {
            violations.add(new RepaymentValidationViolation(field, codePrefix + "_MISSING", field + " is required"));
            return null;
        }
        if (!rawValue.equals(rawValue.trim()) || rawValue.length() != 36) {
            violations.add(new RepaymentValidationViolation(
                    field, codePrefix + "_INVALID_UUID", field + " must be a canonical 36-char UUID"));
            return null;
        }
        try {
            UUID parsed = UUID.fromString(rawValue);
            if (NIL_UUID.equals(parsed)) {
                violations.add(new RepaymentValidationViolation(
                        field, codePrefix + "_NIL_UUID", field + " must not be the nil UUID"));
                return null;
            }
            return parsed;
        } catch (IllegalArgumentException ex) {
            violations.add(new RepaymentValidationViolation(
                    field, codePrefix + "_INVALID_UUID", field + " is not a valid UUID"));
            return null;
        }
    }

    private void validateIdempotencyKey(String key, List<RepaymentValidationViolation> violations) {
        if (key == null || key.isBlank()) {
            violations.add(new RepaymentValidationViolation(
                    "idempotencyKey", "IDEMPOTENCY_KEY_MISSING", "idempotencyKey is required"));
            return;
        }
        if (ANY_WHITESPACE.matcher(key).matches()) {
            violations.add(new RepaymentValidationViolation(
                    "idempotencyKey", "IDEMPOTENCY_KEY_WHITESPACE", "idempotencyKey must not contain whitespace"));
            return;
        }
        if (key.length() < policy.minIdempotencyKeyLength() || key.length() > policy.maxIdempotencyKeyLength()) {
            violations.add(new RepaymentValidationViolation(
                    "idempotencyKey",
                    "IDEMPOTENCY_KEY_LENGTH",
                    "idempotencyKey length must be between " + policy.minIdempotencyKeyLength()
                            + " and " + policy.maxIdempotencyKeyLength()));
            return;
        }
        if (!SAFE_TOKEN_PATTERN.matcher(key).matches()) {
            violations.add(new RepaymentValidationViolation(
                    "idempotencyKey",
                    "IDEMPOTENCY_KEY_FORMAT",
                    "idempotencyKey contains disallowed characters"));
        }
    }

    private BigDecimal validatePaymentAmount(String rawAmount, List<RepaymentValidationViolation> violations) {
        if (rawAmount == null || rawAmount.isBlank()) {
            violations.add(new RepaymentValidationViolation(
                    "paymentAmount", "AMOUNT_MISSING", "paymentAmount is required"));
            return null;
        }
        if (ANY_WHITESPACE.matcher(rawAmount).matches()) {
            violations.add(new RepaymentValidationViolation(
                    "paymentAmount", "AMOUNT_WHITESPACE", "paymentAmount must not contain whitespace"));
            return null;
        }
        if (!STRICT_DECIMAL_PATTERN.matcher(rawAmount).matches()) {
            violations.add(new RepaymentValidationViolation(
                    "paymentAmount",
                    "AMOUNT_FORMAT",
                    "paymentAmount must be a plain base-10 decimal number"));
            return null;
        }
        BigDecimal parsed = new BigDecimal(rawAmount);
        if (parsed.compareTo(BigDecimal.ZERO) <= 0) {
            violations.add(new RepaymentValidationViolation(
                    "paymentAmount", "AMOUNT_NOT_POSITIVE", "paymentAmount must be strictly positive"));
            return null;
        }
        if (parsed.scale() > policy.maxMonetaryScale()) {
            violations.add(new RepaymentValidationViolation(
                    "paymentAmount",
                    "AMOUNT_SCALE_EXCEEDED",
                    "paymentAmount exceeds maximum monetary scale of " + policy.maxMonetaryScale()));
            return null;
        }
        if (parsed.compareTo(policy.minPaymentAmount()) < 0) {
            violations.add(new RepaymentValidationViolation(
                    "paymentAmount",
                    "AMOUNT_BELOW_MINIMUM",
                    "paymentAmount is below policy minimum " + policy.minPaymentAmount()));
            return null;
        }
        if (parsed.compareTo(policy.maxSingleRepaymentAmount()) > 0) {
            violations.add(new RepaymentValidationViolation(
                    "paymentAmount",
                    "AMOUNT_EXCEEDS_POLICY_CAP",
                    "paymentAmount exceeds policy cap " + policy.maxSingleRepaymentAmount()));
            return null;
        }
        return parsed;
    }

    private SplitPortions validateOptionalSplitPortions(
            String rawPrincipal,
            String rawInterest,
            BigDecimal paymentAmount,
            List<RepaymentValidationViolation> violations
    ) {
        boolean hasPrincipal = rawPrincipal != null && !rawPrincipal.isBlank();
        boolean hasInterest = rawInterest != null && !rawInterest.isBlank();
        if (!hasPrincipal && !hasInterest) {
            return new SplitPortions(null, null);
        }
        if (hasPrincipal != hasInterest) {
            violations.add(new RepaymentValidationViolation(
                    "expectedSplit",
                    "SPLIT_PAIR_INCOMPLETE",
                    "expectedPrincipalPortion and expectedInterestPortion must both be provided or both omitted"));
            return new SplitPortions(null, null);
        }

        BigDecimal principal = validateNonNegativePortion(
                rawPrincipal, "expectedPrincipalPortion", "SPLIT_PRINCIPAL", violations);
        BigDecimal interest = validateNonNegativePortion(
                rawInterest, "expectedInterestPortion", "SPLIT_INTEREST", violations);

        if (principal != null && interest != null && paymentAmount != null
                && principal.add(interest).compareTo(paymentAmount) != 0) {
            violations.add(new RepaymentValidationViolation(
                    "expectedSplit",
                    "SPLIT_SUM_MISMATCH",
                    "expectedPrincipalPortion + expectedInterestPortion must equal paymentAmount"));
        }
        return new SplitPortions(principal, interest);
    }

    private BigDecimal validateNonNegativePortion(
            String rawValue,
            String field,
            String codePrefix,
            List<RepaymentValidationViolation> violations
    ) {
        if (ANY_WHITESPACE.matcher(rawValue).matches()) {
            violations.add(new RepaymentValidationViolation(
                    field, codePrefix + "_WHITESPACE", field + " must not contain whitespace"));
            return null;
        }
        if (!STRICT_DECIMAL_PATTERN.matcher(rawValue).matches()) {
            violations.add(new RepaymentValidationViolation(
                    field, codePrefix + "_FORMAT", field + " must be a plain base-10 decimal number"));
            return null;
        }
        BigDecimal parsed = new BigDecimal(rawValue);
        if (parsed.compareTo(BigDecimal.ZERO) < 0) {
            violations.add(new RepaymentValidationViolation(
                    field, codePrefix + "_NEGATIVE", field + " must not be negative"));
            return null;
        }
        if (parsed.scale() > policy.maxMonetaryScale()) {
            violations.add(new RepaymentValidationViolation(
                    field,
                    codePrefix + "_SCALE_EXCEEDED",
                    field + " exceeds maximum monetary scale of " + policy.maxMonetaryScale()));
            return null;
        }
        return parsed;
    }

    private void validateCurrency(String currency, List<RepaymentValidationViolation> violations) {
        if (currency == null || currency.isBlank()) {
            violations.add(new RepaymentValidationViolation("currency", "CURRENCY_MISSING", "currency is required"));
            return;
        }
        if (!STRICT_ISO_CURRENCY.matcher(currency).matches()) {
            violations.add(new RepaymentValidationViolation(
                    "currency", "CURRENCY_FORMAT", "currency must be an uppercase 3-letter ISO-4217 code"));
            return;
        }
        if (!policy.allowedCurrencies().contains(currency)) {
            violations.add(new RepaymentValidationViolation(
                    "currency", "CURRENCY_NOT_ALLOWED", "currency is not allowed by repayment policy"));
        }
    }

    private void validatePaymentChannel(String channel, List<RepaymentValidationViolation> violations) {
        if (channel == null || channel.isBlank()) {
            violations.add(new RepaymentValidationViolation(
                    "paymentChannel", "PAYMENT_CHANNEL_MISSING", "paymentChannel is required"));
            return;
        }
        if (!STRICT_CHANNEL_PATTERN.matcher(channel).matches()) {
            violations.add(new RepaymentValidationViolation(
                    "paymentChannel",
                    "PAYMENT_CHANNEL_FORMAT",
                    "paymentChannel must be an uppercase underscore-separated identifier"));
            return;
        }
        if (!policy.allowedPaymentChannels().contains(channel)) {
            violations.add(new RepaymentValidationViolation(
                    "paymentChannel",
                    "PAYMENT_CHANNEL_NOT_ALLOWED",
                    "paymentChannel is not allowed by repayment policy"));
        }
    }

    private void validateActorRole(String actorRole, List<RepaymentValidationViolation> violations) {
        if (actorRole == null || actorRole.isBlank()) {
            violations.add(new RepaymentValidationViolation("actorRole", "ACTOR_ROLE_MISSING", "actorRole is required"));
            return;
        }
        if (!STRICT_ROLE_PATTERN.matcher(actorRole).matches()) {
            violations.add(new RepaymentValidationViolation(
                    "actorRole", "ACTOR_ROLE_FORMAT", "actorRole must be a lowercase kebab-case role identifier"));
            return;
        }
        if (!policy.allowedActorRoles().contains(actorRole)) {
            violations.add(new RepaymentValidationViolation(
                    "actorRole", "ACTOR_ROLE_UNAUTHORIZED", "actorRole is not authorized for repayment"));
        }
    }

    private void validateCorrelationId(String correlationId, List<RepaymentValidationViolation> violations) {
        if (correlationId == null || correlationId.isBlank()) {
            violations.add(new RepaymentValidationViolation(
                    "correlationId", "CORRELATION_ID_MISSING", "correlationId is required"));
            return;
        }
        if (ANY_WHITESPACE.matcher(correlationId).matches()) {
            violations.add(new RepaymentValidationViolation(
                    "correlationId", "CORRELATION_ID_WHITESPACE", "correlationId must not contain whitespace"));
            return;
        }
        if (correlationId.length() < MIN_CORRELATION_LENGTH || correlationId.length() > MAX_CORRELATION_LENGTH) {
            violations.add(new RepaymentValidationViolation(
                    "correlationId",
                    "CORRELATION_ID_LENGTH",
                    "correlationId length must be between " + MIN_CORRELATION_LENGTH
                            + " and " + MAX_CORRELATION_LENGTH));
            return;
        }
        if (!SAFE_TOKEN_PATTERN.matcher(correlationId).matches()) {
            violations.add(new RepaymentValidationViolation(
                    "correlationId", "CORRELATION_ID_FORMAT", "correlationId contains disallowed characters"));
        }
    }

    private void validateValueDate(LocalDate paymentValueDate, List<RepaymentValidationViolation> violations) {
        if (paymentValueDate == null) {
            violations.add(new RepaymentValidationViolation(
                    "paymentValueDate", "VALUE_DATE_MISSING", "paymentValueDate is required"));
            return;
        }
        LocalDate today = LocalDate.now(clock);
        LocalDate earliest = today.minusDays(policy.maxBackdateDays());
        LocalDate latest = today.plusDays(policy.maxFutureDays());
        if (paymentValueDate.isBefore(earliest)) {
            violations.add(new RepaymentValidationViolation(
                    "paymentValueDate", "VALUE_DATE_TOO_OLD", "paymentValueDate is older than policy window"));
        } else if (paymentValueDate.isAfter(latest)) {
            violations.add(new RepaymentValidationViolation(
                    "paymentValueDate",
                    "VALUE_DATE_TOO_FAR_FUTURE",
                    "paymentValueDate exceeds policy future horizon"));
        }
    }

    private void validateExpectedVersion(Long expectedVersion, List<RepaymentValidationViolation> violations) {
        if (expectedVersion == null) {
            violations.add(new RepaymentValidationViolation(
                    "expectedVersion", "EXPECTED_VERSION_MISSING", "expectedVersion is required"));
            return;
        }
        if (expectedVersion < 0L) {
            violations.add(new RepaymentValidationViolation(
                    "expectedVersion", "EXPECTED_VERSION_NEGATIVE", "expectedVersion must not be negative"));
        }
    }

    static String computeCommandFingerprint(
            UUID tenantId,
            UUID loanId,
            BigDecimal normalizedAmount,
            BigDecimal normalizedPrincipal,
            BigDecimal normalizedInterest,
            String currency,
            String paymentChannel,
            String actorRole,
            LocalDate paymentValueDate
    ) {
        String canonical = String.join(
                "|",
                tenantId.toString(),
                loanId.toString(),
                normalizedAmount.toPlainString(),
                normalizedPrincipal == null ? "-" : normalizedPrincipal.toPlainString(),
                normalizedInterest == null ? "-" : normalizedInterest.toPlainString(),
                currency,
                paymentChannel,
                actorRole,
                paymentValueDate.toString()
        );
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private record SplitPortions(BigDecimal principal, BigDecimal interest) {
    }
}
