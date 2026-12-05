package com.loanmanagement.bnpl.application.port;

public interface BnplMandatePort {

    void verifyAllowed(String mandateId, String operation, long amountMinorUnits);
}
