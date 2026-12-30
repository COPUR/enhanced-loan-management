package com.loanmanagement.runtime.disbursement.validation;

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
 * Deterministic, fail-closed input validator for loan disbursement commands.
 * Collects all field-level violations in a single pass before any ledger, idempotency,
 * audit trail, or outbox state is touched.
 */
public class DisbursementInputValidator {

    private static final UUID NIL_UUID = new UUID(0L, 0L);
    private static final Pattern SAFE_TOKEN_PATTERN = Pattern.compile("^[A-Za-z0-9._:-]+$");
    private static final Pattern STRICT_DECIMAL_PATTERN = Pattern.compile("^[+-]?[0-9]+(\\.[0-9]+)?$");
    private static final Pattern STRICT_ISO_CURRENCY = Pattern.compile("^[A-Z]{3}$");
    private static final Pattern STRICT_ROLE_PATTERN = Pattern.compile("^[a-z][a-z0-9-]{1,63}$");
    private static final Pattern ANY_WHITESPACE = Pattern.compile(".*\\s+.*", Pattern.DOTALL);
    private static final int MIN_CORRELATION_LENGTH = 4;
    private static final int MAX_CORRELATION_LENGTH = 128;

    private final DisbursementValidationPolicy policy;
    private final Clock clock;

    public DisbursementInputValidator(DisbursementValidationPolicy policy, Clock clock) {
        this.policy = Objects.requireNonNull(policy, "policy must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public ValidatedDisbursementCommand validate(RawDisbursementCommand raw) {
        if (raw == null) {
            throw new DisbursementInputValidationException(List.of(
                    new ValidationViolation("command", "COMMAND_NULL", "Disbursement command must not be null")
            ));
        }

        List<ValidationViolation> violations = new ArrayList<>();

        UUID tenantId = validateUuid(raw.tenantId(), "tenantId", "TENANT_ID", violations);
        UUID loanId = validateUuid(raw.loanId(), "loanId", "LOAN_ID", violations);
        validateIdempotencyKey(raw.idempotencyKey(), violations);
        BigDecimal principalAmount = validatePrincipalAmount(raw.principalAmount(), violations);
        validateCurrency(raw.currency(), violations);
        validateBeneficiaryIban(raw.beneficiaryIban(), violations);
        validateActorRole(raw.actorRole(), violations);
        validateCorrelationId(raw.correlationId(), violations);
        validateValueDate(raw.requestedValueDate(), violations);
        validateExpectedVersion(raw.expectedVersion(), violations);

        if (!violations.isEmpty()) {
            throw new DisbursementInputValidationException(violations);
        }

        BigDecimal normalizedAmount = principalAmount.setScale(policy.maxMonetaryScale(), RoundingMode.HALF_EVEN);
        String fingerprint = computeCommandFingerprint(
                tenantId,
                loanId,
                normalizedAmount,
                raw.currency(),
                raw.beneficiaryIban(),
                raw.actorRole(),
                raw.requestedValueDate()
        );

        return new ValidatedDisbursementCommand(
                tenantId,
                loanId,
                raw.idempotencyKey(),
                normalizedAmount,
                raw.currency(),
                raw.beneficiaryIban(),
                raw.actorRole(),
                raw.correlationId(),
                raw.requestedValueDate(),
                raw.expectedVersion(),
                fingerprint
        );
    }

    private UUID validateUuid(
            String rawValue,
            String field,
            String codePrefix,
            List<ValidationViolation> violations
    ) {
        if (rawValue == null || rawValue.isBlank()) {
            violations.add(new ValidationViolation(field, codePrefix + "_MISSING", field + " is required"));
            return null;
        }
        if (!rawValue.equals(rawValue.trim()) || rawValue.length() != 36) {
            violations.add(new ValidationViolation(
                    field, codePrefix + "_INVALID_UUID", field + " must be a canonical 36-char UUID"));
            return null;
        }
        try {
            UUID parsed = UUID.fromString(rawValue);
            if (NIL_UUID.equals(parsed)) {
                violations.add(new ValidationViolation(
                        field, codePrefix + "_NIL_UUID", field + " must not be the nil UUID"));
                return null;
            }
            return parsed;
        } catch (IllegalArgumentException ex) {
            violations.add(new ValidationViolation(
                    field, codePrefix + "_INVALID_UUID", field + " is not a valid UUID"));
            return null;
        }
    }

    private void validateIdempotencyKey(String key, List<ValidationViolation> violations) {
        if (key == null || key.isBlank()) {
            violations.add(new ValidationViolation(
                    "idempotencyKey", "IDEMPOTENCY_KEY_MISSING", "idempotencyKey is required"));
            return;
        }
        if (ANY_WHITESPACE.matcher(key).matches()) {
            violations.add(new ValidationViolation(
                    "idempotencyKey", "IDEMPOTENCY_KEY_WHITESPACE", "idempotencyKey must not contain whitespace"));
            return;
        }
        if (key.length() < policy.minIdempotencyKeyLength() || key.length() > policy.maxIdempotencyKeyLength()) {
            violations.add(new ValidationViolation(
                    "idempotencyKey",
                    "IDEMPOTENCY_KEY_LENGTH",
                    "idempotencyKey length must be between " + policy.minIdempotencyKeyLength()
                            + " and " + policy.maxIdempotencyKeyLength()));
            return;
        }
        if (!SAFE_TOKEN_PATTERN.matcher(key).matches()) {
            violations.add(new ValidationViolation(
                    "idempotencyKey",
                    "IDEMPOTENCY_KEY_FORMAT",
                    "idempotencyKey contains disallowed characters"));
        }
    }

    private BigDecimal validatePrincipalAmount(String rawAmount, List<ValidationViolation> violations) {
        if (rawAmount == null || rawAmount.isBlank()) {
            violations.add(new ValidationViolation(
                    "principalAmount", "AMOUNT_MISSING", "principalAmount is required"));
            return null;
        }
        if (ANY_WHITESPACE.matcher(rawAmount).matches()) {
            violations.add(new ValidationViolation(
                    "principalAmount", "AMOUNT_WHITESPACE", "principalAmount must not contain whitespace"));
            return null;
        }
        if (!STRICT_DECIMAL_PATTERN.matcher(rawAmount).matches()) {
            violations.add(new ValidationViolation(
                    "principalAmount",
                    "AMOUNT_FORMAT",
                    "principalAmount must be a plain base-10 decimal number"));
            return null;
        }
        BigDecimal parsed = new BigDecimal(rawAmount);
        if (parsed.compareTo(BigDecimal.ZERO) <= 0) {
            violations.add(new ValidationViolation(
                    "principalAmount", "AMOUNT_NOT_POSITIVE", "principalAmount must be strictly positive"));
            return null;
        }
        if (parsed.scale() > policy.maxMonetaryScale()) {
            violations.add(new ValidationViolation(
                    "principalAmount",
                    "AMOUNT_SCALE_EXCEEDED",
                    "principalAmount exceeds maximum monetary scale of " + policy.maxMonetaryScale()));
            return null;
        }
        if (parsed.compareTo(policy.minPrincipalAmount()) < 0) {
            violations.add(new ValidationViolation(
                    "principalAmount",
                    "AMOUNT_BELOW_MINIMUM",
                    "principalAmount is below policy minimum " + policy.minPrincipalAmount()));
            return null;
        }
        if (parsed.compareTo(policy.maxSingleDisbursementAmount()) > 0) {
            violations.add(new ValidationViolation(
                    "principalAmount",
                    "AMOUNT_EXCEEDS_POLICY_CAP",
                    "principalAmount exceeds policy cap " + policy.maxSingleDisbursementAmount()));
            return null;
        }
        return parsed;
    }

    private void validateCurrency(String currency, List<ValidationViolation> violations) {
        if (currency == null || currency.isBlank()) {
            violations.add(new ValidationViolation("currency", "CURRENCY_MISSING", "currency is required"));
            return;
        }
        if (!STRICT_ISO_CURRENCY.matcher(currency).matches()) {
            violations.add(new ValidationViolation(
                    "currency", "CURRENCY_FORMAT", "currency must be an uppercase 3-letter ISO-4217 code"));
            return;
        }
        if (!policy.allowedCurrencies().contains(currency)) {
            violations.add(new ValidationViolation(
                    "currency", "CURRENCY_NOT_ALLOWED", "currency is not allowed by disbursement policy"));
        }
    }

    private void validateBeneficiaryIban(String iban, List<ValidationViolation> violations) {
        if (iban == null || iban.isBlank()) {
            violations.add(new ValidationViolation(
                    "beneficiaryIban", "IBAN_MISSING", "beneficiaryIban is required"));
            return;
        }
        if (!IbanValidator.isValidIban(iban)) {
            violations.add(new ValidationViolation(
                    "beneficiaryIban", "IBAN_INVALID", "beneficiaryIban failed ISO 13616 / MOD-97 validation"));
        }
    }

    private void validateActorRole(String actorRole, List<ValidationViolation> violations) {
        if (actorRole == null || actorRole.isBlank()) {
            violations.add(new ValidationViolation("actorRole", "ACTOR_ROLE_MISSING", "actorRole is required"));
            return;
        }
        if (!STRICT_ROLE_PATTERN.matcher(actorRole).matches()) {
            violations.add(new ValidationViolation(
                    "actorRole", "ACTOR_ROLE_FORMAT", "actorRole must be a lowercase kebab-case role identifier"));
            return;
        }
        if (!policy.allowedActorRoles().contains(actorRole)) {
            violations.add(new ValidationViolation(
                    "actorRole", "ACTOR_ROLE_UNAUTHORIZED", "actorRole is not authorized for disbursement"));
        }
    }

    private void validateCorrelationId(String correlationId, List<ValidationViolation> violations) {
        if (correlationId == null || correlationId.isBlank()) {
            violations.add(new ValidationViolation(
                    "correlationId", "CORRELATION_ID_MISSING", "correlationId is required"));
            return;
        }
        if (ANY_WHITESPACE.matcher(correlationId).matches()) {
            violations.add(new ValidationViolation(
                    "correlationId", "CORRELATION_ID_WHITESPACE", "correlationId must not contain whitespace"));
            return;
        }
        if (correlationId.length() < MIN_CORRELATION_LENGTH || correlationId.length() > MAX_CORRELATION_LENGTH) {
            violations.add(new ValidationViolation(
                    "correlationId",
                    "CORRELATION_ID_LENGTH",
                    "correlationId length must be between " + MIN_CORRELATION_LENGTH
                            + " and " + MAX_CORRELATION_LENGTH));
            return;
        }
        if (!SAFE_TOKEN_PATTERN.matcher(correlationId).matches()) {
            violations.add(new ValidationViolation(
                    "correlationId", "CORRELATION_ID_FORMAT", "correlationId contains disallowed characters"));
        }
    }

    private void validateValueDate(LocalDate requestedValueDate, List<ValidationViolation> violations) {
        if (requestedValueDate == null) {
            violations.add(new ValidationViolation(
                    "requestedValueDate", "VALUE_DATE_MISSING", "requestedValueDate is required"));
            return;
        }
        LocalDate today = LocalDate.now(clock);
        LocalDate earliest = today.minusDays(policy.maxBackdateDays());
        LocalDate latest = today.plusDays(policy.maxFutureDays());
        if (requestedValueDate.isBefore(earliest)) {
            violations.add(new ValidationViolation(
                    "requestedValueDate", "VALUE_DATE_TOO_OLD", "requestedValueDate is older than policy window"));
        } else if (requestedValueDate.isAfter(latest)) {
            violations.add(new ValidationViolation(
                    "requestedValueDate",
                    "VALUE_DATE_TOO_FAR_FUTURE",
                    "requestedValueDate exceeds policy future horizon"));
        }
    }

    private void validateExpectedVersion(Long expectedVersion, List<ValidationViolation> violations) {
        if (expectedVersion == null) {
            violations.add(new ValidationViolation(
                    "expectedVersion", "EXPECTED_VERSION_MISSING", "expectedVersion is required"));
            return;
        }
        if (expectedVersion < 0L) {
            violations.add(new ValidationViolation(
                    "expectedVersion", "EXPECTED_VERSION_NEGATIVE", "expectedVersion must not be negative"));
        }
    }

    static String computeCommandFingerprint(
            UUID tenantId,
            UUID loanId,
            BigDecimal normalizedAmount,
            String currency,
            String beneficiaryIban,
            String actorRole,
            LocalDate requestedValueDate
    ) {
        String canonical = String.join(
                "|",
                tenantId.toString(),
                loanId.toString(),
                normalizedAmount.toPlainString(),
                currency,
                beneficiaryIban,
                actorRole,
                requestedValueDate.toString()
        );
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }
}
