package com.loanmanagement.runtime.wallet;

import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.AmountRequest;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.CreateDisclosureRequest;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.DisburseLoanRequest;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.DisclosureView;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.KycStatusRequest;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.LoanDetailView;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.LoanDisbursementView;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.LoanInstalmentView;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.LoanPaymentRequest;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.OpenWalletRequest;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.OrderPaymentRequest;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.WalletDomainException;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.WalletStateRequest;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.WalletTxnView;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.WalletView;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class LendWalletLoanController {

    private final LendWalletLoanService service;

    public LendWalletLoanController(LendWalletLoanService service) {
        this.service = service;
    }

    @PutMapping("/acceptance/customers/{customerRef}/kyc")
    public ResponseEntity<Void> setKyc(
            @PathVariable("customerRef") String customerRef,
            @RequestBody KycStatusRequest req) {
        service.setCustomerKyc(customerRef, req.kycPassed());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/wallets")
    public ResponseEntity<WalletView> openWallet(
            Authentication authentication,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestBody OpenWalletRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(service.openWallet(req, idempotencyKey, traceparent, tenantOf(authentication)));
    }

    @GetMapping("/wallets/{walletId}")
    public ResponseEntity<WalletView> getWallet(@PathVariable("walletId") String walletId) {
        return ResponseEntity.ok(service.getWallet(walletId));
    }

    @PatchMapping("/acceptance/wallets/{walletId}/state")
    @PreAuthorize("hasAuthority('SCOPE_lend.wallet.write')")
    public ResponseEntity<WalletView> updateWalletState(
            @PathVariable("walletId") String walletId,
            @RequestBody WalletStateRequest req) {
        return ResponseEntity.ok(service.updateWalletState(walletId, req != null ? req.status() : null));
    }

    @PostMapping("/wallets/{walletId}/top-ups")
    public ResponseEntity<WalletTxnView> topUpWallet(
            Authentication authentication,
            @PathVariable("walletId") String walletId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestBody AmountRequest req) {
        return ResponseEntity.ok(service.topUpWallet(walletId, req, idempotencyKey, traceparent, tenantOf(authentication)));
    }

    @PostMapping("/wallets/{walletId}/checkout-payments")
    public ResponseEntity<WalletTxnView> checkoutPayment(
            Authentication authentication,
            @PathVariable("walletId") String walletId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestBody OrderPaymentRequest req) {
        return ResponseEntity.ok(service.checkoutPayment(walletId, req, idempotencyKey, traceparent, tenantOf(authentication)));
    }

    @PostMapping("/wallets/{walletId}/refunds")
    public ResponseEntity<WalletTxnView> refundToWallet(
            Authentication authentication,
            @PathVariable("walletId") String walletId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestBody OrderPaymentRequest req) {
        return ResponseEntity.ok(service.refundToWallet(walletId, req, idempotencyKey, traceparent, tenantOf(authentication)));
    }

    @PostMapping("/credit-compliance/disclosures")
    public ResponseEntity<DisclosureView> createDisclosure(
            Authentication authentication,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestBody CreateDisclosureRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(service.createDisclosure(req, idempotencyKey, traceparent, tenantOf(authentication)));
    }

    @GetMapping("/credit-compliance/disclosures/{disclosureId}")
    public ResponseEntity<DisclosureView> getDisclosure(@PathVariable("disclosureId") String disclosureId) {
        return ResponseEntity.ok(service.getDisclosure(disclosureId));
    }

    @PostMapping("/loans/disbursements")
    public ResponseEntity<LoanDisbursementView> disburseLoan(
            Authentication authentication,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestBody DisburseLoanRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(service.disburseLoan(req, idempotencyKey, traceparent, tenantOf(authentication)));
    }

    @GetMapping("/loans/{loanId}/instalments")
    public ResponseEntity<List<LoanInstalmentView>> getLoanInstalments(@PathVariable("loanId") String loanId) {
        return ResponseEntity.ok(service.getLoanInstalments(loanId));
    }

    @GetMapping("/loans/{loanId}")
    @PreAuthorize("hasAnyAuthority('SCOPE_lend.loan.read', 'SCOPE_lend.dashboard.read')")
    public ResponseEntity<LoanDetailView> getLoanDetail(
            Authentication authentication,
            @PathVariable("loanId") String loanId) {
        return ResponseEntity.ok(service.getLoanDetail(loanId, tenantOf(authentication)));
    }

    @PostMapping("/loans/{loanId}/payments")
    @PreAuthorize("hasAuthority('SCOPE_lend.loan.write')")
    public ResponseEntity<LoanDetailView> payLoan(
            Authentication authentication,
            @PathVariable("loanId") String loanId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestBody LoanPaymentRequest req) {
        return ResponseEntity.ok(service.payLoan(loanId, req, idempotencyKey, traceparent, tenantOf(authentication)));
    }

    @ExceptionHandler(WalletDomainException.class)
    public ResponseEntity<ProblemDetail> handleDomainError(WalletDomainException ex) {
        HttpStatus status = HttpStatus.valueOf(ex.getStatus());
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, ex.getMessage());
        pd.setTitle(ex.getCode());
        pd.setProperty("code", ex.getCode());
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(pd);
    }

    private static String tenantOf(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof AuthenticatedCaller caller) {
            return caller.tenantId();
        }
        return AuthenticatedCaller.DEFAULT_TENANT;
    }
}
