package com.loanmanagement.runtime.ddh.symbol;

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
 * FAPI 2.0 DPoP + RBAC protected REST controller for ELMS-71:
 * [DDH] Official Dirham symbol support in wallets, statements and APIs.
 *
 * <p>Uses strongly typed request/response records only (zero generic Map payloads) and enforces
 * ISO 4217 {@code AED} in all API payloads while negotiating client Dirham symbol rendering.</p>
 */
@RestController
@RequestMapping("/api/v1/lend/ddh/symbol")
public class DdhDirhamSymbolController {

    public static final String CLIENT_CAPABILITY_HEADER = "X-Client-Dirham-Symbol-Support";

    private final DdhDirhamSymbolService service;

    public DdhDirhamSymbolController(DdhDirhamSymbolService service) {
        this.service = service;
    }

    @PostMapping("/format-preview")
    @PreAuthorize("hasAnyAuthority('SCOPE_lend.wallet.read', 'SCOPE_lend.dashboard.read')")
    public ResponseEntity<DirhamRenderedAmount> formatPreview(
            @RequestHeader(value = CLIENT_CAPABILITY_HEADER, required = false) String capabilityHeader,
            @RequestBody FormatDirhamAmountHttpRequest request
    ) {
        if (request == null) {
            throw new DdhSymbolValidationException("REQUEST_BODY_MISSING", "Request body is required");
        }
        DirhamForm form = request.dirhamForm() == null || request.dirhamForm().isBlank()
                ? service.policy().defaultDirhamForm()
                : DirhamForm.parse(request.dirhamForm());
        String rawCap = request.clientCapability() != null && !request.clientCapability().isBlank()
                ? request.clientCapability()
                : capabilityHeader;
        ClientSymbolSupport capability = ClientSymbolSupport.parseOrDefault(
                rawCap, service.policy().defaultClientCapability());
        return ResponseEntity.ok(service.formatAmount(request.amount(), request.currency(), form, capability));
    }

    @GetMapping("/wallets/{holderId}/{walletId}/display")
    @PreAuthorize("hasAnyAuthority('SCOPE_lend.wallet.read', 'SCOPE_lend.dashboard.read')")
    public ResponseEntity<DdhWalletDisplayView> renderWalletDisplay(
            Authentication authentication,
            @PathVariable("holderId") UUID holderId,
            @PathVariable("walletId") UUID walletId,
            @RequestParam(name = "dirhamForm", required = false) String dirhamForm,
            @RequestHeader(value = CLIENT_CAPABILITY_HEADER, required = false) String capabilityHeader
    ) {
        DirhamForm form = dirhamForm == null || dirhamForm.isBlank()
                ? service.policy().defaultDirhamForm()
                : DirhamForm.parse(dirhamForm);
        ClientSymbolSupport capability = ClientSymbolSupport.parseOrDefault(
                capabilityHeader, service.policy().defaultClientCapability());
        return ResponseEntity.ok(service.renderWalletDisplay(
                resolveTenantUuid(authentication), holderId, walletId, form, capability));
    }

    @PostMapping("/holders/{holderId}/statements")
    @PreAuthorize("hasAuthority('SCOPE_lend.wallet.write')")
    public ResponseEntity<DdhStatementReceipt> issueStatement(
            Authentication authentication,
            @PathVariable("holderId") UUID holderId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "X-FAPI-Interaction-ID", required = false) String interactionId,
            @RequestHeader(value = CLIENT_CAPABILITY_HEADER, required = false) String capabilityHeader,
            @RequestBody IssueDdhStatementHttpRequest request
    ) {
        if (request == null) {
            throw new DdhSymbolValidationException("REQUEST_BODY_MISSING", "Request body is required");
        }
        String rawCap = request.clientCapability() != null && !request.clientCapability().isBlank()
                ? request.clientCapability()
                : (capabilityHeader != null && !capabilityHeader.isBlank()
                        ? capabilityHeader
                        : service.policy().defaultClientCapability().name());
        String rawForm = request.dirhamForm() != null && !request.dirhamForm().isBlank()
                ? request.dirhamForm()
                : service.policy().defaultDirhamForm().name();

        DdhStatementReceipt receipt = service.issueStatement(new DdhIssueStatementCommand(
                resolveTenantUuid(authentication),
                holderId,
                request.walletId(),
                request.statementPeriod(),
                request.currency(),
                request.openingBalance(),
                request.closingBalance(),
                request.lines(),
                rawForm,
                rawCap,
                idempotencyKey,
                resolveActorRole(authentication),
                resolveCorrelationId(interactionId)
        ));
        HttpStatus status = receipt.replayed() ? HttpStatus.OK : HttpStatus.CREATED;
        return ResponseEntity.status(status).body(receipt);
    }

    @GetMapping("/holders/{holderId}/statements/{statementId}")
    @PreAuthorize("hasAnyAuthority('SCOPE_lend.wallet.read', 'SCOPE_lend.dashboard.read')")
    public ResponseEntity<DdhStatementRecord> getStatement(
            Authentication authentication,
            @PathVariable("holderId") UUID holderId,
            @PathVariable("statementId") UUID statementId,
            @RequestHeader(value = CLIENT_CAPABILITY_HEADER, required = false) String capabilityHeader
    ) {
        ClientSymbolSupport override = capabilityHeader == null || capabilityHeader.isBlank()
                ? null
                : ClientSymbolSupport.parseStrict(capabilityHeader);
        return ResponseEntity.ok(service.getStatement(
                resolveTenantUuid(authentication), holderId, statementId, override));
    }

    @GetMapping("/holders/{holderId}/statements")
    @PreAuthorize("hasAnyAuthority('SCOPE_lend.wallet.read', 'SCOPE_lend.dashboard.read')")
    public ResponseEntity<DdhStatementListResponse> listHolderStatements(
            Authentication authentication,
            @PathVariable("holderId") UUID holderId,
            @RequestParam(name = "limit", defaultValue = "25") int limit
    ) {
        List<DdhStatementRecord> items = service.listHolderStatements(
                resolveTenantUuid(authentication), holderId, limit);
        return ResponseEntity.ok(new DdhStatementListResponse(
                holderId, DirhamSymbolConstants.ISO_4217_AED, items.size(), items));
    }

    @PostMapping("/holders/{holderId}/statements/{statementId}/voids")
    @PreAuthorize("hasAuthority('SCOPE_lend.wallet.write')")
    public ResponseEntity<DdhStatementReceipt> voidStatement(
            Authentication authentication,
            @PathVariable("holderId") UUID holderId,
            @PathVariable("statementId") UUID statementId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "X-FAPI-Interaction-ID", required = false) String interactionId,
            @RequestBody VoidDdhStatementHttpRequest request
    ) {
        if (request == null) {
            throw new DdhSymbolValidationException("REQUEST_BODY_MISSING", "Request body is required");
        }
        DdhStatementReceipt receipt = service.voidStatement(new DdhVoidStatementCommand(
                resolveTenantUuid(authentication),
                holderId,
                statementId,
                request.expectedVersion(),
                request.reasonCode(),
                idempotencyKey,
                resolveActorRole(authentication),
                resolveCorrelationId(interactionId)
        ));
        return ResponseEntity.ok(receipt);
    }

    @ExceptionHandler(DdhSymbolFeatureDisabledException.class)
    public ResponseEntity<ProblemDetail> handleFeatureDisabled(DdhSymbolFeatureDisabledException ex) {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, ex.reasonCode(), ex.getMessage());
    }

    @ExceptionHandler(DdhSymbolValidationException.class)
    public ResponseEntity<ProblemDetail> handleValidation(DdhSymbolValidationException ex) {
        HttpStatus status = "STATEMENT_NOT_FOUND".equals(ex.violationCode())
                || "WALLET_NOT_FOUND".equals(ex.violationCode())
                ? HttpStatus.NOT_FOUND
                : HttpStatus.BAD_REQUEST;
        return problem(status, ex.violationCode(), ex.getMessage());
    }

    @ExceptionHandler(DdhSymbolIdempotencyConflictException.class)
    public ResponseEntity<ProblemDetail> handleIdempotencyConflict(DdhSymbolIdempotencyConflictException ex) {
        return problem(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", ex.getMessage());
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
            if (sub != null && DdhDirhamSymbolPolicy.DEFAULT_ALLOWED_ROLES.contains(sub.trim())) {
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

    public record FormatDirhamAmountHttpRequest(
            BigDecimal amount,
            String currency,
            String dirhamForm,
            String clientCapability
    ) {
    }

    public record IssueDdhStatementHttpRequest(
            UUID walletId,
            String statementPeriod,
            String currency,
            BigDecimal openingBalance,
            BigDecimal closingBalance,
            List<DdhStatementLineInput> lines,
            String dirhamForm,
            String clientCapability
    ) {
    }

    public record VoidDdhStatementHttpRequest(
            long expectedVersion,
            String reasonCode
    ) {
    }

    public record DdhStatementListResponse(
            UUID holderId,
            String currency,
            int totalCount,
            List<DdhStatementRecord> items
    ) {
    }
}
