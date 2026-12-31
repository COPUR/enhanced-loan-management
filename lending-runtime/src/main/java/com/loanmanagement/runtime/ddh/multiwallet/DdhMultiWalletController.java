package com.loanmanagement.runtime.ddh.multiwallet;

import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/**
 * FAPI 2.0 DPoP + RBAC protected REST controller for ELMS-70:
 * Digital Dirham multiple wallets per user and holder access restrictions.
 *
 * <p>Uses strongly typed request/response records only (zero generic Map payloads).</p>
 */
@RestController
@RequestMapping("/api/v1/lend/ddh")
public class DdhMultiWalletController {

    private final DdhMultiWalletAccessService service;

    public DdhMultiWalletController(DdhMultiWalletAccessService service) {
        this.service = service;
    }

    @PostMapping("/holders/{holderId}/wallets")
    @PreAuthorize("hasAuthority('SCOPE_lend.wallet.write')")
    public ResponseEntity<DdhWalletReceipt> openHolderWallet(
            Authentication authentication,
            @PathVariable("holderId") UUID holderId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "X-FAPI-Interaction-ID", required = false) String interactionId,
            @RequestBody OpenDdhWalletHttpRequest request
    ) {
        if (request == null) {
            throw new DdhValidationException("REQUEST_BODY_MISSING", "Request body is required");
        }
        DdhWalletReceipt receipt = service.openWallet(new DdhWalletOpenCommand(
                resolveTenantUuid(authentication),
                holderId,
                request.holderType(),
                Boolean.TRUE.equals(request.kycVerified()),
                request.intermediaryCode(),
                request.walletLabel(),
                request.currency(),
                idempotencyKey,
                resolveActorRole(authentication),
                resolveCorrelationId(interactionId)
        ));
        HttpStatus status = receipt.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
        return ResponseEntity.status(status).body(receipt);
    }

    @PostMapping("/holders/{holderId}/wallets/{walletId}/credits")
    @PreAuthorize("hasAuthority('SCOPE_lend.wallet.write')")
    public ResponseEntity<DdhWalletReceipt> creditHolderWallet(
            Authentication authentication,
            @PathVariable("holderId") UUID holderId,
            @PathVariable("walletId") UUID walletId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "X-FAPI-Interaction-ID", required = false) String interactionId,
            @RequestBody CreditDdhWalletHttpRequest request
    ) {
        if (request == null) {
            throw new DdhValidationException("REQUEST_BODY_MISSING", "Request body is required");
        }
        DdhWalletReceipt receipt = service.creditWallet(new DdhWalletCreditCommand(
                resolveTenantUuid(authentication),
                holderId,
                walletId,
                request.amount(),
                request.currency(),
                request.expectedVersion(),
                idempotencyKey,
                resolveActorRole(authentication),
                resolveCorrelationId(interactionId)
        ));
        return ResponseEntity.ok(receipt);
    }

    @PostMapping("/holders/{holderId}/wallets/{walletId}/reversals")
    @PreAuthorize("hasAuthority('SCOPE_lend.wallet.write')")
    public ResponseEntity<DdhWalletReceipt> reverseHolderWallet(
            Authentication authentication,
            @PathVariable("holderId") UUID holderId,
            @PathVariable("walletId") UUID walletId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "X-FAPI-Interaction-ID", required = false) String interactionId,
            @RequestBody ReverseDdhWalletHttpRequest request
    ) {
        if (request == null) {
            throw new DdhValidationException("REQUEST_BODY_MISSING", "Request body is required");
        }
        DdhWalletReceipt receipt = service.reverseOrCloseWallet(new DdhWalletReverseCommand(
                resolveTenantUuid(authentication),
                holderId,
                walletId,
                request.expectedVersion(),
                request.reasonCode(),
                idempotencyKey,
                resolveActorRole(authentication),
                resolveCorrelationId(interactionId)
        ));
        return ResponseEntity.ok(receipt);
    }

    @GetMapping("/holders/{holderId}/collective-limit-check")
    @PreAuthorize("hasAnyAuthority('SCOPE_lend.wallet.read', 'SCOPE_lend.dashboard.read')")
    public ResponseEntity<DdhCollectiveLimitCheckResult> checkCollectiveLimit(
            Authentication authentication,
            @PathVariable("holderId") UUID holderId,
            @RequestParam(name = "requestedAmount", defaultValue = "0.00") BigDecimal requestedAmount
    ) {
        return ResponseEntity.ok(
                service.checkCollectiveHoldingLimit(resolveTenantUuid(authentication), holderId, requestedAmount));
    }

    @GetMapping("/holders/{holderId}/wallets")
    @PreAuthorize("hasAnyAuthority('SCOPE_lend.wallet.read', 'SCOPE_lend.dashboard.read')")
    public ResponseEntity<DdhHolderWalletListResponse> listHolderWallets(
            Authentication authentication,
            @PathVariable("holderId") UUID holderId
    ) {
        UUID tenantUuid = resolveTenantUuid(authentication);
        List<DdhWalletRecord> items = service.listHolderWallets(tenantUuid, holderId);
        return ResponseEntity.ok(new DdhHolderWalletListResponse(holderId, items.size(), items));
    }

    @ExceptionHandler(DdhHolderAccessRestrictedException.class)
    public ResponseEntity<ProblemDetail> handleAccessRestricted(DdhHolderAccessRestrictedException ex) {
        HttpStatus status = "DDH_MULTI_WALLET_FEATURE_DISABLED".equals(ex.reasonCode())
                ? HttpStatus.SERVICE_UNAVAILABLE
                : HttpStatus.FORBIDDEN;
        return problem(status, ex.reasonCode(), ex.getMessage());
    }

    @ExceptionHandler(DdhCollectiveLimitExceededException.class)
    public ResponseEntity<ProblemDetail> handleCollectiveLimitExceeded(DdhCollectiveLimitExceededException ex) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_ENTITY, ex.getMessage());
        pd.setTitle("COLLECTIVE_HOLDING_LIMIT_EXCEEDED");
        pd.setProperty("code", "COLLECTIVE_HOLDING_LIMIT_EXCEEDED");
        pd.setProperty("collectiveBalance", ex.collectiveBalance().toPlainString());
        pd.setProperty("collectiveLimit", ex.collectiveLimit().toPlainString());
        pd.setProperty("excessAmount", ex.excessAmount().toPlainString());
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(pd);
    }

    @ExceptionHandler(DdhIdempotencyConflictException.class)
    public ResponseEntity<ProblemDetail> handleIdempotencyConflict(DdhIdempotencyConflictException ex) {
        return problem(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", ex.getMessage());
    }

    @ExceptionHandler(DdhValidationException.class)
    public ResponseEntity<ProblemDetail> handleValidation(DdhValidationException ex) {
        return problem(HttpStatus.BAD_REQUEST, ex.violationCode(), ex.getMessage());
    }

    @ExceptionHandler(OptimisticLockingFailureException.class)
    public ResponseEntity<ProblemDetail> handleOptimisticLock(OptimisticLockingFailureException ex) {
        return problem(HttpStatus.CONFLICT, "OPTIMISTIC_LOCK_CONFLICT", ex.getMessage());
    }

    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<ProblemDetail> handleSecurity(SecurityException ex) {
        return problem(HttpStatus.FORBIDDEN, "TENANT_OR_HOLDER_FORBIDDEN", ex.getMessage());
    }

    static UUID resolveTenantUuid(Authentication authentication) {
        String rawTenant = AuthenticatedCaller.DEFAULT_TENANT;
        if (authentication != null && authentication.getPrincipal() instanceof AuthenticatedCaller caller) {
            rawTenant = caller.tenantId();
        }
        try {
            return UUID.fromString(rawTenant);
        } catch (IllegalArgumentException ignored) {
            return UUID.nameUUIDFromBytes(("ddh-tenant:" + rawTenant).getBytes(StandardCharsets.UTF_8));
        }
    }

    static String resolveActorRole(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof AuthenticatedCaller caller) {
            String sub = caller.subject();
            if (sub != null && DdhMultiWalletPolicy.DEFAULT_ALLOWED_ROLES.contains(sub.trim())) {
                return sub.trim();
            }
        }
        return "wallet-operator";
    }

    private static String resolveCorrelationId(String interactionId) {
        if (interactionId != null && interactionId.trim().matches("^[A-Za-z0-9._:-]{4,128}$")) {
            return interactionId.trim();
        }
        return "corr-" + UUID.randomUUID();
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String code, String detail) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setTitle(code);
        pd.setProperty("code", code);
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(pd);
    }

    public record OpenDdhWalletHttpRequest(
            String holderType,
            Boolean kycVerified,
            String intermediaryCode,
            String walletLabel,
            String currency
    ) {
    }

    public record CreditDdhWalletHttpRequest(
            BigDecimal amount,
            String currency,
            long expectedVersion
    ) {
    }

    public record ReverseDdhWalletHttpRequest(
            long expectedVersion,
            String reasonCode
    ) {
    }

    public record DdhHolderWalletListResponse(
            UUID holderId,
            int totalCount,
            List<DdhWalletRecord> items
    ) {
    }
}
