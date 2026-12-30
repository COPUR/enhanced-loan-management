package com.loanmanagement.dashboard.infrastructure.adapter.in.web;

import com.loanmanagement.dashboard.application.exception.DashboardIdempotencyConflictException;
import com.loanmanagement.dashboard.application.exception.HitlApprovalNotFoundException;
import com.loanmanagement.dashboard.application.exception.HumanConfirmationRequiredException;
import com.loanmanagement.dashboard.application.exception.OfferAlreadyDecidedException;
import com.loanmanagement.dashboard.application.exception.ReviewerPrincipalMismatchException;
import com.loanmanagement.dashboard.infrastructure.security.LendingDashboardSecurityConfig;
import org.springframework.http.HttpHeaders;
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
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.stream.Collectors;

@RestControllerAdvice(assignableTypes = LendingDashboardController.class)
public class LendingDashboardProblemAdvice {

    @ExceptionHandler(HitlApprovalNotFoundException.class)
    public ResponseEntity<ProblemDetail> handleNotFound(HitlApprovalNotFoundException ex) {
        return problem(HttpStatus.NOT_FOUND, "HITL_APPROVAL_NOT_FOUND", ex.getMessage());
    }

    @ExceptionHandler(OfferAlreadyDecidedException.class)
    public ResponseEntity<ProblemDetail> handleAlreadyDecided(OfferAlreadyDecidedException ex) {
        return problem(HttpStatus.CONFLICT, "OFFER_ALREADY_DECIDED", ex.getMessage());
    }

    @ExceptionHandler(DashboardIdempotencyConflictException.class)
    public ResponseEntity<ProblemDetail> handleIdempotencyConflict(DashboardIdempotencyConflictException ex) {
        return problem(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", ex.getMessage());
    }

    @ExceptionHandler(HumanConfirmationRequiredException.class)
    public ResponseEntity<ProblemDetail> handleHumanConfirmation(HumanConfirmationRequiredException ex) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, "HUMAN_CONFIRMATION_REQUIRED", ex.getMessage());
    }

    @ExceptionHandler(ReviewerPrincipalMismatchException.class)
    public ResponseEntity<ProblemDetail> handlePrincipalMismatch(ReviewerPrincipalMismatchException ex) {
        return problem(HttpStatus.FORBIDDEN, "REVIEWER_PRINCIPAL_MISMATCH", ex.getMessage());
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ProblemDetail> handleAccessDenied(AccessDeniedException ex) {
        return problem(HttpStatus.FORBIDDEN, "FORBIDDEN", ex.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> handleValidation(MethodArgumentNotValidException ex) {
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .map(err -> err.getField() + ": " + err.getDefaultMessage())
                .collect(Collectors.joining("; "));
        if (detail.isBlank()) {
            detail = "Request validation failed";
        }
        return problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }

    @ExceptionHandler({
            IllegalArgumentException.class,
            MissingRequestHeaderException.class,
            HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class
    })
    public ResponseEntity<ProblemDetail> handleBadRequest(Exception ex) {
        return problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", ex.getMessage());
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String code, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(code);
        problem.setProperty("code", code);
        HttpHeaders headers = new HttpHeaders();
        headers.set("Content-Security-Policy", LendingDashboardSecurityConfig.STRICT_CSP);
        headers.set("X-Frame-Options", "DENY");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("Cache-Control", "no-store");
        return ResponseEntity.status(status)
                .headers(headers)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }
}
