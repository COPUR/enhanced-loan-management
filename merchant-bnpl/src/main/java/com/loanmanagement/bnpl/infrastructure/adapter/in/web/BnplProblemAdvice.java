package com.loanmanagement.bnpl.infrastructure.adapter.in.web;

import com.loanmanagement.bnpl.application.exception.BnplLimitNotFoundException;
import com.loanmanagement.bnpl.application.exception.ConsentRequiredException;
import com.loanmanagement.bnpl.application.exception.IdempotencyConflictException;
import com.loanmanagement.bnpl.application.exception.InsufficientBnplLimitException;
import com.loanmanagement.bnpl.application.exception.MandateViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = BnplController.class)
public class BnplProblemAdvice {

    @ExceptionHandler(BnplLimitNotFoundException.class)
    public ResponseEntity<ProblemDetail> handleNotFound(BnplLimitNotFoundException ex) {
        return problem(HttpStatus.NOT_FOUND, "BNPL_LIMIT_NOT_FOUND", ex.getMessage());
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

    @ExceptionHandler(InsufficientBnplLimitException.class)
    public ResponseEntity<ProblemDetail> handleInsufficientLimit(InsufficientBnplLimitException ex) {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, "INSUFFICIENT_BNPL_LIMIT", ex.getMessage());
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class, MissingRequestHeaderException.class})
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
