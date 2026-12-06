package com.loanmanagement.acceptance.infrastructure;

import com.loanmanagement.acceptance.application.LendContracts.CheckoutPaymentRequest;
import com.loanmanagement.acceptance.application.LendContracts.CreateDisclosureRequest;
import com.loanmanagement.acceptance.application.LendContracts.DisburseLoanRequest;
import com.loanmanagement.acceptance.application.LendContracts.KycStatusRequest;
import com.loanmanagement.acceptance.application.LendContracts.LoanInstallmentView;
import com.loanmanagement.acceptance.application.LendContracts.LoanPaymentRequest;
import com.loanmanagement.acceptance.application.LendContracts.LoanSummaryView;
import com.loanmanagement.acceptance.application.LendContracts.OpenWalletRequest;
import com.loanmanagement.acceptance.application.LendContracts.PreContractDisclosureResponse;
import com.loanmanagement.acceptance.application.LendContracts.RefundWalletRequest;
import com.loanmanagement.acceptance.application.LendContracts.StandaloneAcceptOfferRequest;
import com.loanmanagement.acceptance.application.LendContracts.TopUpWalletRequest;
import com.loanmanagement.acceptance.application.LendContracts.WalletResponse;
import com.loanmanagement.acceptance.application.LendContracts.WalletStateRequest;
import com.loanmanagement.acceptance.application.LendContracts.WalletTransactionResponse;
import com.loanmanagement.acceptance.application.LendCoreService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1")
public class LendCoreController {

    private final LendCoreService lendCoreService;

    public LendCoreController(LendCoreService lendCoreService) {
        this.lendCoreService = lendCoreService;
    }

    @PutMapping("/acceptance/customers/{customerRef}/kyc")
    @PreAuthorize("hasAuthority('SCOPE_lend.wallet.write')")
    public ResponseEntity<Void> setKyc(
            @PathVariable("customerRef") String customerRef,
            @RequestBody KycStatusRequest req) {
        lendCoreService.setCustomerKyc(customerRef, req.kycPassed());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/wallets")
    @PreAuthorize("hasAuthority('SCOPE_lend.wallet.write')")
    public ResponseEntity<WalletResponse> openWallet(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestHeader(value = "X-Agent-Mandate-ID", required = false) String mandateId,
            @Valid @RequestBody OpenWalletRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(lendCoreService.openWallet(req, idempotencyKey, traceparent, mandateId));
    }

    @GetMapping("/wallets/{walletId}")
    @PreAuthorize("hasAuthority('SCOPE_lend.wallet.read')")
    public ResponseEntity<WalletResponse> getWallet(@PathVariable("walletId") String walletId) {
        return ResponseEntity.ok(lendCoreService.getWallet(walletId));
    }

    @PatchMapping("/acceptance/wallets/{walletId}/state")
    @PreAuthorize("hasAuthority('SCOPE_lend.wallet.write')")
    public ResponseEntity<WalletResponse> updateWalletState(
            @PathVariable("walletId") String walletId,
            @Valid @RequestBody WalletStateRequest req) {
        return ResponseEntity.ok(lendCoreService.updateWalletState(walletId, req.status()));
    }

    @PostMapping("/wallets/{walletId}/top-ups")
    @PreAuthorize("hasAuthority('SCOPE_lend.wallet.write')")
    public ResponseEntity<WalletTransactionResponse> topUpWallet(
            @PathVariable("walletId") String walletId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestHeader(value = "X-Agent-Mandate-ID", required = false) String mandateId,
            @Valid @RequestBody TopUpWalletRequest req) {
        return ResponseEntity.ok(lendCoreService.topUpWallet(walletId, req, idempotencyKey, traceparent, mandateId));
    }

    @PostMapping("/wallets/{walletId}/checkout-payments")
    @PreAuthorize("hasAuthority('SCOPE_lend.wallet.write')")
    public ResponseEntity<WalletTransactionResponse> checkoutPayment(
            @PathVariable("walletId") String walletId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestHeader(value = "X-Agent-Mandate-ID", required = false) String mandateId,
            @Valid @RequestBody CheckoutPaymentRequest req) {
        return ResponseEntity.ok(lendCoreService.checkoutPayment(walletId, req, idempotencyKey, traceparent, mandateId));
    }

    @PostMapping("/wallets/{walletId}/refunds")
    @PreAuthorize("hasAuthority('SCOPE_lend.wallet.write')")
    public ResponseEntity<WalletTransactionResponse> refundToWallet(
            @PathVariable("walletId") String walletId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestHeader(value = "X-Agent-Mandate-ID", required = false) String mandateId,
            @Valid @RequestBody RefundWalletRequest req) {
        return ResponseEntity.ok(lendCoreService.refundToWallet(walletId, req, idempotencyKey, traceparent, mandateId));
    }

    @PostMapping("/credit-compliance/disclosures")
    @PreAuthorize("hasAuthority('SCOPE_lend.compliance.write')")
    public ResponseEntity<PreContractDisclosureResponse> createDisclosure(
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestHeader(value = "X-Agent-Mandate-ID", required = false) String mandateId,
            @Valid @RequestBody CreateDisclosureRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(lendCoreService.createDisclosure(req, idempotencyKey, traceparent, mandateId));
    }

    @GetMapping("/credit-compliance/disclosures/{disclosureId}")
    @PreAuthorize("hasAuthority('SCOPE_lend.compliance.read')")
    public ResponseEntity<PreContractDisclosureResponse> getDisclosure(
            @PathVariable("disclosureId") String disclosureId) {
        return ResponseEntity.ok(lendCoreService.getDisclosure(disclosureId));
    }

    @PostMapping("/acceptance/offers/{offerId}/accept")
    @PreAuthorize("hasAuthority('SCOPE_lend.marketplace.write')")
    public ResponseEntity<String> acceptStandaloneOffer(
            @PathVariable("offerId") String offerId,
            @Valid @RequestBody StandaloneAcceptOfferRequest req) {
        return ResponseEntity.ok(lendCoreService.acceptStandaloneOfferWithDisclosureCheck(offerId));
    }

    @PostMapping("/acceptance/loans")
    @PreAuthorize("hasAuthority('SCOPE_lend.loan.write')")
    public ResponseEntity<LoanSummaryView> disburseLoan(@Valid @RequestBody DisburseLoanRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(lendCoreService.disburseLoan(req));
    }

    @GetMapping("/loans")
    @PreAuthorize("hasAnyAuthority('SCOPE_lend.loan.read', 'SCOPE_lend.dashboard.read')")
    public ResponseEntity<AcceptanceLoanListResponse> listLoans(
            @RequestParam(value = "customerRef", required = false) String customerRef,
            @RequestParam(value = "status", required = false) String status) {
        List<LoanSummaryView> items = lendCoreService.listLoans(customerRef, status);
        return ResponseEntity.ok(new AcceptanceLoanListResponse(items, items.size()));
    }

    @GetMapping("/loans/{loanId}")
    @PreAuthorize("hasAuthority('SCOPE_lend.loan.read')")
    public ResponseEntity<LoanSummaryView> getLoan(@PathVariable("loanId") String loanId) {
        return ResponseEntity.ok(lendCoreService.getLoan(loanId));
    }

    @GetMapping("/loans/{loanId}/installments")
    @PreAuthorize("hasAuthority('SCOPE_lend.loan.read')")
    public ResponseEntity<List<LoanInstallmentView>> getInstallments(@PathVariable("loanId") String loanId) {
        return ResponseEntity.ok(lendCoreService.getLoan(loanId).installments());
    }

    @PostMapping("/loans/{loanId}/payments")
    @PreAuthorize("hasAuthority('SCOPE_lend.loan.write')")
    public ResponseEntity<LoanSummaryView> payLoan(
            @PathVariable("loanId") String loanId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestHeader(value = "X-Agent-Mandate-ID", required = false) String mandateId,
            @Valid @RequestBody LoanPaymentRequest req) {
        return ResponseEntity.ok(lendCoreService.payLoan(loanId, req, idempotencyKey, traceparent, mandateId));
    }

    public record AcceptanceLoanListResponse(List<LoanSummaryView> items, int totalCount) {
    }
}
