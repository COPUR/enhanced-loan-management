package com.loanmanagement.dashboard.infrastructure.adapter.in.web;

import com.loanmanagement.dashboard.application.command.HitlOfferDecisionCommand;
import com.loanmanagement.dashboard.application.service.LendingDashboardService;
import com.loanmanagement.dashboard.application.view.HitlApprovalListResponse;
import com.loanmanagement.dashboard.application.view.HitlOfferApprovalView;
import com.loanmanagement.dashboard.application.view.LendingDashboardSummaryView;
import com.loanmanagement.dashboard.application.view.LendingMetricsView;
import com.loanmanagement.dashboard.application.view.LoanListResponse;
import com.loanmanagement.dashboard.application.view.WalletListResponse;
import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import com.loanmanagement.dashboard.domain.model.HitlApprovalStatus;
import com.loanmanagement.dashboard.domain.model.LoanStatus;
import com.loanmanagement.dashboard.domain.model.WalletStatus;
import com.loanmanagement.dashboard.infrastructure.security.LendingDashboardSecurityConfig;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class LendingDashboardController {

    private final LendingDashboardService dashboardService;

    public LendingDashboardController(LendingDashboardService dashboardService) {
        this.dashboardService = dashboardService;
    }

    @GetMapping("/api/v1/lend/metrics")
    @PreAuthorize("hasAuthority('SCOPE_lend.dashboard.read')")
    public ResponseEntity<LendingMetricsView> getLendingOperationalMetrics(
            Authentication authentication,
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent) {
        AuthenticatedCaller caller = resolveCaller(authentication);
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(dashboardService.getOperationalMetrics(caller));
    }

    @GetMapping("/api/v1/lend/dashboard/summary")
    @PreAuthorize("hasAuthority('SCOPE_lend.dashboard.read')")
    public ResponseEntity<LendingDashboardSummaryView> getLendingDashboardSummary(
            Authentication authentication,
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent) {
        AuthenticatedCaller caller = resolveCaller(authentication);
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(dashboardService.getDashboardSummary(caller));
    }

    @GetMapping("/api/v1/wallets")
    @PreAuthorize("hasAuthority('SCOPE_lend.dashboard.read')")
    public ResponseEntity<WalletListResponse> listWallets(
            Authentication authentication,
            @RequestParam(value = "status", required = false) WalletStatus status,
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent) {
        AuthenticatedCaller caller = resolveCaller(authentication);
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(dashboardService.listWallets(caller, status));
    }

    @GetMapping("/api/v1/loans")
    @PreAuthorize("hasAuthority('SCOPE_lend.dashboard.read')")
    public ResponseEntity<LoanListResponse> listLoans(
            Authentication authentication,
            @RequestParam(value = "status", required = false) LoanStatus status,
            @RequestParam(value = "customerRef", required = false) String customerRef,
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent) {
        AuthenticatedCaller caller = resolveCaller(authentication);
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(dashboardService.listLoans(caller, status, customerRef));
    }

    @GetMapping("/api/v1/lend/mcp/hitl-approvals")
    @PreAuthorize("hasAuthority('SCOPE_lend.dashboard.read')")
    public ResponseEntity<HitlApprovalListResponse> listHitlOfferApprovals(
            Authentication authentication,
            @RequestParam(value = "status", required = false) HitlApprovalStatus status,
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent) {
        AuthenticatedCaller caller = resolveCaller(authentication);
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(dashboardService.listHitlOffers(caller, status));
    }

    @PostMapping("/api/v1/lend/mcp/hitl-approvals/{approvalId}/decide")
    @PreAuthorize("hasAuthority('SCOPE_lend.hitl.write')")
    public ResponseEntity<HitlOfferApprovalView> decideHitlOfferApproval(
            Authentication authentication,
            @PathVariable("approvalId") String approvalId,
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody HitlOfferDecisionCommand command) {
        AuthenticatedCaller caller = resolveCaller(authentication);
        HitlOfferApprovalView updated = dashboardService.decideHitlOffer(
                approvalId, command, idempotencyKey, traceparent, caller);
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(updated);
    }

    private static AuthenticatedCaller resolveCaller(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new AccessDeniedException("Verified FAPI2 authentication is required");
        }
        Object principal = authentication.getPrincipal();
        if (principal instanceof AuthenticatedCaller caller) {
            return caller;
        }
        String name = authentication.getName();
        if (name == null || name.isBlank()) {
            throw new AccessDeniedException("Authenticated principal subject is missing");
        }
        return new AuthenticatedCaller(name.trim(), AuthenticatedCaller.DEFAULT_TENANT);
    }

    private static HttpHeaders tracingHeaders(String interactionId, String traceparent) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-FAPI-Interaction-ID", interactionId);
        headers.set("traceparent", traceparent);
        headers.set("Content-Security-Policy", LendingDashboardSecurityConfig.STRICT_CSP);
        headers.set("X-Frame-Options", "DENY");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("Cache-Control", "no-store");
        return headers;
    }
}
