package com.loanmanagement.acceptance.support;

import com.loanmanagement.marketplace.application.command.AcceptOfferCommand;
import com.loanmanagement.marketplace.application.command.CreateOfferRequestCommand;

public final class LoanOfferBuilder {

    private String customerRef = "s-1";
    private String walletId = "WL-1";
    private long principalMinorUnits = 2_000_000L;
    private String currency = "TRY";
    private int termMonths = 12;
    private boolean consentGranted = true;
    private boolean humanApproved = true;
    private String approverRef = "shopper-s-1";

    private LoanOfferBuilder() {
    }

    public static LoanOfferBuilder anOfferRequest() {
        return new LoanOfferBuilder();
    }

    public LoanOfferBuilder withCustomerRef(String customerRef) {
        this.customerRef = customerRef;
        return this;
    }

    public LoanOfferBuilder withWalletId(String walletId) {
        this.walletId = walletId;
        return this;
    }

    public LoanOfferBuilder withPrincipalMinorUnits(long principalMinorUnits) {
        this.principalMinorUnits = principalMinorUnits;
        return this;
    }

    public LoanOfferBuilder withCurrency(String currency) {
        this.currency = currency;
        return this;
    }

    public LoanOfferBuilder withTermMonths(int termMonths) {
        this.termMonths = termMonths;
        return this;
    }

    public LoanOfferBuilder withConsentGranted(boolean consentGranted) {
        this.consentGranted = consentGranted;
        return this;
    }

    public LoanOfferBuilder withHumanApproved(boolean humanApproved) {
        this.humanApproved = humanApproved;
        return this;
    }

    public LoanOfferBuilder withApproverRef(String approverRef) {
        this.approverRef = approverRef;
        return this;
    }

    public CreateOfferRequestCommand buildCreateCommand() {
        return new CreateOfferRequestCommand(
                customerRef,
                walletId,
                principalMinorUnits,
                currency,
                termMonths,
                consentGranted,
                false);
    }

    public AcceptOfferCommand buildAcceptCommand() {
        return new AcceptOfferCommand(humanApproved, approverRef);
    }
}
