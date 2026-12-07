package com.loanmanagement.bnpl.infrastructure.adapter.in.web;

import com.loanmanagement.bnpl.application.command.AssignBnplLimitCommand;
import com.loanmanagement.bnpl.application.command.CreateBnplPurchaseCommand;
import com.loanmanagement.bnpl.application.command.RunDueCollectionsCommand;
import com.loanmanagement.bnpl.application.command.UpdateBnplFundingSourceCommand;
import com.loanmanagement.bnpl.application.service.MerchantBnplService;
import com.loanmanagement.bnpl.application.view.BnplLimitView;
import com.loanmanagement.bnpl.application.view.BnplPurchaseListView;
import com.loanmanagement.bnpl.application.view.BnplPurchaseView;
import com.loanmanagement.bnpl.application.view.CollectionSweepView;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/bnpl")
public class BnplController {

    private final MerchantBnplService bnplService;

    public BnplController(MerchantBnplService bnplService) {
        this.bnplService = bnplService;
    }

    @PostMapping("/limits")
    @PreAuthorize("hasAuthority('SCOPE_lend.bnpl.write')")
    public ResponseEntity<BnplLimitView> assignLimit(
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "X-Agent-Mandate-ID", required = false) String mandateId,
            @Valid @RequestBody AssignBnplLimitCommand command) {
        BnplLimitView view = bnplService.assignLimit(command, idempotencyKey, traceparent, mandateId);
        return ResponseEntity.status(HttpStatus.CREATED)
                .headers(tracingHeaders(interactionId, traceparent))
                .body(view);
    }

    @GetMapping("/limits/{limitId}")
    @PreAuthorize("hasAuthority('SCOPE_lend.bnpl.read')")
    public ResponseEntity<BnplLimitView> getLimit(
            @PathVariable("limitId") String limitId,
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent) {
        BnplLimitView view = bnplService.getLimit(limitId);
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(view);
    }

    @PostMapping("/purchases")
    @PreAuthorize("hasAuthority('SCOPE_lend.bnpl.write')")
    public ResponseEntity<BnplPurchaseView> createPurchase(
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "X-Agent-Mandate-ID", required = false) String mandateId,
            @Valid @RequestBody CreateBnplPurchaseCommand command) {
        BnplPurchaseView view = bnplService.createPurchase(command, idempotencyKey, traceparent, mandateId);
        return ResponseEntity.status(HttpStatus.CREATED)
                .headers(tracingHeaders(interactionId, traceparent))
                .body(view);
    }

    @GetMapping("/purchases")
    @PreAuthorize("hasAuthority('SCOPE_lend.bnpl.read')")
    public ResponseEntity<BnplPurchaseListView> listPurchases(
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent,
            @RequestParam(value = "customerRef", required = false) String customerRef,
            @RequestParam(value = "limitId", required = false) String limitId) {
        BnplPurchaseListView view = bnplService.listPurchases(customerRef, limitId);
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(view);
    }

    @GetMapping("/purchases/{purchaseId}")
    @PreAuthorize("hasAuthority('SCOPE_lend.bnpl.read')")
    public ResponseEntity<BnplPurchaseView> getPurchase(
            @PathVariable("purchaseId") String purchaseId,
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent) {
        BnplPurchaseView view = bnplService.getPurchase(purchaseId);
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(view);
    }

    @PatchMapping("/purchases/{purchaseId}/funding-source")
    @PreAuthorize("hasAuthority('SCOPE_lend.bnpl.write')")
    public ResponseEntity<BnplPurchaseView> updateFundingSource(
            @PathVariable("purchaseId") String purchaseId,
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "X-Agent-Mandate-ID", required = false) String mandateId,
            @Valid @RequestBody UpdateBnplFundingSourceCommand command) {
        BnplPurchaseView view = bnplService.updateFundingSource(purchaseId, command, idempotencyKey, traceparent, mandateId);
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(view);
    }

    @PostMapping("/purchases/{purchaseId}/dunning/retry")
    @PreAuthorize("hasAuthority('SCOPE_lend.bnpl.collect')")
    public ResponseEntity<CollectionSweepView> retryDunning(
            @PathVariable("purchaseId") String purchaseId,
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "X-Agent-Mandate-ID", required = false) String mandateId) {
        CollectionSweepView view = bnplService.retryDunning(purchaseId, idempotencyKey, traceparent, mandateId);
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(view);
    }

    @PostMapping("/collections/run")
    @PreAuthorize("hasAuthority('SCOPE_lend.bnpl.collect')")
    public ResponseEntity<CollectionSweepView> collectDueInstalments(
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("traceparent") String traceparent,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "X-Agent-Mandate-ID", required = false) String mandateId,
            @Valid @RequestBody RunDueCollectionsCommand command) {
        CollectionSweepView view = bnplService.collectDueInstalments(command, idempotencyKey, traceparent, mandateId);
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(view);
    }

    private static HttpHeaders tracingHeaders(String interactionId, String traceparent) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-FAPI-Interaction-ID", interactionId);
        headers.set("traceparent", traceparent);
        return headers;
    }
}
