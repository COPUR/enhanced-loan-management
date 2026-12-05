package com.loanmanagement.marketplace.infrastructure.adapter.in.web;

import com.loanmanagement.marketplace.application.command.AcceptOfferCommand;
import com.loanmanagement.marketplace.application.command.CreateOfferRequestCommand;
import com.loanmanagement.marketplace.application.service.LoanMarketplaceService;
import com.loanmanagement.marketplace.application.view.DisbursementView;
import com.loanmanagement.marketplace.application.view.ExpirySweepView;
import com.loanmanagement.marketplace.application.view.OfferMarketplaceSessionView;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/v1/loan-marketplace/offer-requests")
public class LoanMarketplaceController {

    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private final LoanMarketplaceService marketplaceService;

    public LoanMarketplaceController(LoanMarketplaceService marketplaceService) {
        this.marketplaceService = marketplaceService;
    }

    @PostMapping
    @PreAuthorize("hasAuthority('SCOPE_lend.marketplace.write')")
    public ResponseEntity<OfferMarketplaceSessionView> createOfferRequest(
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestHeader(value = "X-Agent-Mandate-ID", required = false) String mandateId,
            @Valid @RequestBody CreateOfferRequestCommand command) {
        String validInteractionId = requireValidInteractionId(interactionId);
        String resolvedTraceparent = LoanMarketplaceService.resolveTraceparent(traceparent);
        OfferMarketplaceSessionView session = marketplaceService.requestOffers(
                command, idempotencyKey, resolvedTraceparent, mandateId);
        return ResponseEntity.status(HttpStatus.CREATED)
                .headers(tracingHeaders(validInteractionId, resolvedTraceparent))
                .body(session);
    }

    @GetMapping("/{requestId}")
    @PreAuthorize("hasAuthority('SCOPE_lend.marketplace.read')")
    public ResponseEntity<OfferMarketplaceSessionView> getOfferSession(
            @PathVariable("requestId") String requestId,
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader(value = "traceparent", required = false) String traceparent) {
        String validInteractionId = requireValidInteractionId(interactionId);
        String resolvedTraceparent = LoanMarketplaceService.resolveTraceparent(traceparent);
        OfferMarketplaceSessionView session = marketplaceService.getOfferSession(requestId);
        return ResponseEntity.ok()
                .headers(tracingHeaders(validInteractionId, resolvedTraceparent))
                .body(session);
    }

    @PostMapping("/expire")
    @PreAuthorize("hasAuthority('SCOPE_lend.marketplace.write')")
    public ResponseEntity<ExpirySweepView> expireStaleOffers(
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent) {
        String validInteractionId = requireValidInteractionId(interactionId);
        String resolvedTraceparent = LoanMarketplaceService.resolveTraceparent(traceparent);
        ExpirySweepView view = marketplaceService.expireStaleOffers(idempotencyKey, resolvedTraceparent);
        return ResponseEntity.ok()
                .headers(tracingHeaders(validInteractionId, resolvedTraceparent))
                .body(view);
    }

    @PostMapping("/{requestId}/offers/{offerId}/accept")
    @PreAuthorize("hasAuthority('SCOPE_lend.marketplace.write')")
    public ResponseEntity<DisbursementView> acceptOfferAndDisburse(
            @PathVariable("requestId") String requestId,
            @PathVariable("offerId") String offerId,
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestHeader(value = "X-Agent-Mandate-ID", required = false) String mandateId,
            @Valid @RequestBody AcceptOfferCommand command) {
        String validInteractionId = requireValidInteractionId(interactionId);
        String resolvedTraceparent = LoanMarketplaceService.resolveTraceparent(traceparent);
        DisbursementView view = marketplaceService.acceptOfferAndDisburse(
                requestId, offerId, command, idempotencyKey, resolvedTraceparent, mandateId);
        return ResponseEntity.ok()
                .headers(tracingHeaders(validInteractionId, resolvedTraceparent))
                .body(view);
    }

    private static String requireValidInteractionId(String interactionId) {
        if (interactionId == null || !UUID_PATTERN.matcher(interactionId.trim()).matches()) {
            throw new IllegalArgumentException("X-FAPI-Interaction-ID must be a valid UUID");
        }
        return UUID.fromString(interactionId.trim()).toString();
    }

    private static HttpHeaders tracingHeaders(String interactionId, String traceparent) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-FAPI-Interaction-ID", interactionId);
        if (traceparent != null && !traceparent.isBlank()) {
            headers.set("traceparent", traceparent);
        }
        return headers;
    }
}
