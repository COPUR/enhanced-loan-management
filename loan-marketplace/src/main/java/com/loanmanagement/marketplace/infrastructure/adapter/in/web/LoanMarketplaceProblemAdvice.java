package com.loanmanagement.marketplace.infrastructure.adapter.in.web;

import com.loanmanagement.marketplace.application.exception.ConsentRequiredException;
import com.loanmanagement.marketplace.application.exception.DisclosureRequiredException;
import com.loanmanagement.marketplace.application.exception.HumanApprovalRequiredException;
import com.loanmanagement.marketplace.application.exception.IdempotencyConflictException;
import com.loanmanagement.marketplace.application.exception.MandateViolationException;
import com.loanmanagement.marketplace.application.exception.OfferConflictException;
import com.loanmanagement.marketplace.application.exception.OfferExpiredException;
import com.loanmanagement.marketplace.application.exception.OfferNotFoundException;
import com.loanmanagement.marketplace.application.exception.OfferSessionNotFoundException;
import com.loanmanagement.marketplace.application.exception.WalletDisbursementCompensationException;
import jakarta.validation.ConstraintViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.stream.Collectors;

@RestControllerAdvice(assignableTypes = LoanMarketplaceController.class)
public class LoanMarketplaceProblemAdvice {

    @ExceptionHandler(OfferSessionNotFoundException.class)
    public ResponseEntity<ProblemDetail> handleSessionNotFound(OfferSessionNotFoundException ex) {
        return problem(HttpStatus.NOT_FOUND, "OFFER_SESSION_NOT_FOUND", ex.getMessage());
    }

    @ExceptionHandler(OfferNotFoundException.class)
    public ResponseEntity<ProblemDetail> handleOfferNotFound(OfferNotFoundException ex) {
        return problem(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", ex.getMessage());
    }

    @ExceptionHandler(IdempotencyConflictException.class)
    public ResponseEntity<ProblemDetail> handleConflict(IdempotencyConflictException ex) {
        return problem(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", ex.getMessage());
    }

    @ExceptionHandler(ConsentRequiredException.class)
    public ResponseEntity<ProblemDetail> handleConsentRequired(ConsentRequiredException ex) {
        return problem(HttpStatus.FORBIDDEN, "CONSENT_REQUIRED", ex.getMessage());
    }

    @ExceptionHandler(MandateViolationException.class)
    public ResponseEntity<ProblemDetail> handleMandateViolation(MandateViolationException ex) {
        return problem(HttpStatus.FORBIDDEN, "MANDATE_VIOLATION", ex.getMessage());
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ProblemDetail> handleAccessDenied(AccessDeniedException ex) {
        return problem(HttpStatus.FORBIDDEN, "FORBIDDEN", ex.getMessage());
    }

    @ExceptionHandler(HumanApprovalRequiredException.class)
    public ResponseEntity<ProblemDetail> handleHitlRequired(HumanApprovalRequiredException ex) {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "HUMAN_APPROVAL_REQUIRED", ex.getMessage());
    }

    @ExceptionHandler(DisclosureRequiredException.class)
    public ResponseEntity<ProblemDetail> handleDisclosureRequired(DisclosureRequiredException ex) {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "DISCLOSURE_REQUIRED", ex.getMessage());
    }

    @ExceptionHandler(OfferExpiredException.class)
    public ResponseEntity<ProblemDetail> handleOfferExpired(OfferExpiredException ex) {
        return problem(HttpStatus.CONFLICT, "OFFER_EXPIRED", ex.getMessage());
    }

    @ExceptionHandler(OfferConflictException.class)
    public ResponseEntity<ProblemDetail> handleOfferConflict(OfferConflictException ex) {
        return problem(HttpStatus.CONFLICT, "OFFER_ALREADY_ACCEPTED_CONFLICT", ex.getMessage());
    }

    @ExceptionHandler(WalletDisbursementCompensationException.class)
    public ResponseEntity<ProblemDetail> handleCompensation(WalletDisbursementCompensationException ex) {
        ProblemDetail detail = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_ENTITY, ex.getMessage());
        detail.setTitle("WALLET_CREDIT_FAILED_COMPENSATED");
        detail.setProperty("code", "WALLET_CREDIT_FAILED_COMPENSATED");
        detail.setProperty("disbursementId", ex.getDisbursementId());
        detail.setProperty("compensationRef", ex.getCompensationRef());
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(detail);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> handleMethodArgumentNotValid(MethodArgumentNotValidException ex) {
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .map(err -> err.getField() + ": " + err.getDefaultMessage())
                .collect(Collectors.joining("; "));
        return problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail.isBlank() ? "Validation failed" : detail);
    }

    @ExceptionHandler({
            IllegalArgumentException.class,
            IllegalStateException.class,
            MissingRequestHeaderException.class,
            ConstraintViolationException.class,
            HttpMessageNotReadableException.class
    })
    public ResponseEntity<ProblemDetail> handleBadRequest(Exception ex) {
        return problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", ex.getMessage());
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String code, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(code);
        problem.setProperty("code", code);
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }
}
