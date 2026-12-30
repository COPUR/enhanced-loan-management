package com.loanmanagement.acceptance.infrastructure;

import com.loanmanagement.acceptance.application.LendDomainExceptions.DisclosureRequiredException;
import com.loanmanagement.acceptance.application.LendDomainExceptions.ExcessiveRefundException;
import com.loanmanagement.acceptance.application.LendDomainExceptions.InsufficientWalletFundsException;
import com.loanmanagement.acceptance.application.LendDomainExceptions.KycRequiredException;
import com.loanmanagement.acceptance.application.LendDomainExceptions.LendIdempotencyConflictException;
import com.loanmanagement.acceptance.application.LendDomainExceptions.LendNotFoundException;
import com.loanmanagement.acceptance.application.LendDomainExceptions.OverpaymentNotAllowedException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.net.URI;

@RestControllerAdvice(assignableTypes = LendCoreController.class)
public class LendCoreProblemAdvice {

    @ExceptionHandler(KycRequiredException.class)
    public ResponseEntity<ProblemDetail> handleKycRequired(KycRequiredException ex) {
        return problem(HttpStatus.FORBIDDEN, "kyc-required", "KYC_REQUIRED", ex.getMessage());
    }

    @ExceptionHandler(InsufficientWalletFundsException.class)
    public ResponseEntity<ProblemDetail> handleInsufficientFunds(InsufficientWalletFundsException ex) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, "insufficient-funds", "INSUFFICIENT_FUNDS", ex.getMessage());
    }

    @ExceptionHandler(ExcessiveRefundException.class)
    public ResponseEntity<ProblemDetail> handleExcessiveRefund(ExcessiveRefundException ex) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, "refund-exceeds-order", "REFUND_EXCEEDS_ORDER", ex.getMessage());
    }

    @ExceptionHandler(OverpaymentNotAllowedException.class)
    public ResponseEntity<ProblemDetail> handleOverpayment(OverpaymentNotAllowedException ex) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, "overpayment-not-allowed", "OVERPAYMENT_NOT_ALLOWED", ex.getMessage());
    }

    @ExceptionHandler(DisclosureRequiredException.class)
    public ResponseEntity<ProblemDetail> handleDisclosureRequired(DisclosureRequiredException ex) {
        return problem(HttpStatus.CONFLICT, "disclosure-required", "DISCLOSURE_REQUIRED", ex.getMessage());
    }

    @ExceptionHandler(LendIdempotencyConflictException.class)
    public ResponseEntity<ProblemDetail> handleIdempotencyConflict(LendIdempotencyConflictException ex) {
        return problem(HttpStatus.CONFLICT, "idempotency-conflict", "IDEMPOTENCY_CONFLICT", ex.getMessage());
    }

    @ExceptionHandler(LendNotFoundException.class)
    public ResponseEntity<ProblemDetail> handleNotFound(LendNotFoundException ex) {
        return problem(HttpStatus.NOT_FOUND, "not-found", "NOT_FOUND", ex.getMessage());
    }

    private static ResponseEntity<ProblemDetail> problem(
            HttpStatus status,
            String typeSlug,
            String code,
            String detail) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setType(URI.create("https://errors.fintechbankx.internal/" + typeSlug));
        pd.setTitle(code);
        pd.setProperty("code", code);
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(pd);
    }
}
