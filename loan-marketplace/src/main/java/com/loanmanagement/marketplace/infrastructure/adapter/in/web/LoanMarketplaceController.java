package com.loanmanagement.marketplace.infrastructure.adapter.in.web;

import com.loanmanagement.marketplace.application.command.AcceptOfferCommand;
import com.loanmanagement.marketplace.application.command.CreateOfferRequestCommand;
import com.loanmanagement.marketplace.application.service.LoanMarketplaceService;
import com.loanmanagement.marketplace.application.view.DisbursementView;
import com.loanmanagement.marketplace.application.view.ExpirySweepView;
import com.loanmanagement.marketplace.application.view.OfferMarketplaceSessionView;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/loan-marketplace/offer-requests")
public class LoanMarketplaceController {

    private final LoanMarketplaceService marketplaceService;

    public LoanMarketplaceController(LoanMarketplaceService marketplaceService) {
        this.marketplaceService = marketplaceService;
    }

    @PostMapping
    public ResponseEntity<OfferMarketplaceSessionView> createOfferRequest(
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestHeader(value = "X-Agent-Mandate-ID", required = false) String mandateId,
            @RequestBody CreateOfferRequestCommand command) {
        OfferMarketplaceSessionView session = marketplaceService.requestOffers(
                command, idempotencyKey, traceparent, mandateId);
        return ResponseEntity.status(HttpStatus.CREATED)
                .headers(tracingHeaders(interactionId, traceparent))
                .body(session);
    }

    @GetMapping("/{requestId}")
    public ResponseEntity<OfferMarketplaceSessionView> getOfferSession(
            @PathVariable("requestId") String requestId,
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader(value = "traceparent", required = false) String traceparent) {
        OfferMarketplaceSessionView session = marketplaceService.getOfferSession(requestId);
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(session);
    }

    @PostMapping("/expire")
    public ResponseEntity<ExpirySweepView> expireStaleOffers(
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent) {
        ExpirySweepView view = marketplaceService.expireStaleOffers(idempotencyKey, traceparent);
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(view);
    }

    @PostMapping("/{requestId}/offers/{offerId}/accept")
    public ResponseEntity<DisbursementView> acceptOfferAndDisburse(
            @PathVariable("requestId") String requestId,
            @PathVariable("offerId") String offerId,
            @RequestHeader("X-FAPI-Interaction-ID") String interactionId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestHeader(value = "X-Agent-Mandate-ID", required = false) String mandateId,
            @RequestBody AcceptOfferCommand command) {
        DisbursementView view = marketplaceService.acceptOfferAndDisburse(
                requestId, offerId, command, idempotencyKey, traceparent, mandateId);
        return ResponseEntity.ok()
                .headers(tracingHeaders(interactionId, traceparent))
                .body(view);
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
