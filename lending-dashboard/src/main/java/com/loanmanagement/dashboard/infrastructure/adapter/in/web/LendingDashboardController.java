package com.loanmanagement.dashboard.infrastructure.adapter.in.web;

import com.loanmanagement.dashboard.application.command.HitlOfferDecisionCommand;
import com.loanmanagement.dashboard.application.service.LendingDashboardService;
import com.loanmanagement.dashboard.application.view.HitlApprovalListResponse;
import com.loanmanagement.dashboard.application.view.HitlOfferApprovalView;
import com.loanmanagement.dashboard.application.view.LendingDashboardSummaryView;
import com.loanmanagement.dashboard.application.view.LendingMetricsView;
import com.loanmanagement.dashboard.application.view.LoanListResponse;
import com.loanmanagement.dashboard.application.view.WalletListResponse;
import com.loanmanagement.dashboard.domain.model.HitlApprovalStatus;
import com.loanmanagement.dashboard.domain.model.LoanStatus;
import com.loanmanagement.dashboard.domain.model.WalletStatus;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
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
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent) {
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(dashboardService.getOperationalMetrics());
    }

    @GetMapping("/api/v1/lend/dashboard/summary")
    @PreAuthorize("hasAuthority('SCOPE_lend.dashboard.read')")
    public ResponseEntity<LendingDashboardSummaryView> getLendingDashboardSummary(
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent) {
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(dashboardService.getDashboardSummary());
    }

    @GetMapping("/api/v1/wallets")
    @PreAuthorize("hasAuthority('SCOPE_lend.dashboard.read')")
    public ResponseEntity<WalletListResponse> listWallets(
            @RequestParam(value = "status", required = false) WalletStatus status,
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent) {
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(dashboardService.listWallets(status));
    }

    @GetMapping("/api/v1/loans")
    @PreAuthorize("hasAuthority('SCOPE_lend.dashboard.read')")
    public ResponseEntity<LoanListResponse> listLoans(
            @RequestParam(value = "status", required = false) LoanStatus status,
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent) {
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(dashboardService.listLoans(status));
    }

    @GetMapping("/api/v1/lend/mcp/hitl-approvals")
    @PreAuthorize("hasAuthority('SCOPE_lend.dashboard.read')")
    public ResponseEntity<HitlApprovalListResponse> listHitlOfferApprovals(
            @RequestParam(value = "status", required = false) HitlApprovalStatus status,
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent) {
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(dashboardService.listHitlOffers(status));
    }

    @PostMapping("/api/v1/lend/mcp/hitl-approvals/{approvalId}/decide")
    @PreAuthorize("hasAuthority('SCOPE_lend.hitl.write')")
    public ResponseEntity<HitlOfferApprovalView> decideHitlOfferApproval(
            @PathVariable("approvalId") String approvalId,
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody HitlOfferDecisionCommand command) {
        HitlOfferApprovalView updated = dashboardService.decideHitlOffer(approvalId, command, idempotencyKey);
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(updated);
    }

    private static HttpHeaders tracingHeaders(String interactionId, String traceparent) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-FAPI-Interaction-ID", interactionId);
        headers.set("traceparent", traceparent);
        return headers;
    }
}
