package com.loanmanagement.acceptance.support;

import com.loanmanagement.acceptance.application.LendContracts.PreContractDisclosureResponse;
import com.loanmanagement.acceptance.support.Fapi2DpopClient.HttpResult;
import com.loanmanagement.acceptance.support.OpenApiContractVerifier.ContractVerificationResult;
import io.cucumber.spring.ScenarioScope;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

@Component
@ScenarioScope
public class ScenarioContext {

    private HttpResult lastResponse;
    private String lastHttpMethod;
    private String lastHttpPath;
    private String lastHttpBody;
    private String lastIdempotencyKey;
    private String activeMandateId = "MND-LEND-MVP-01";
    private final Map<String, String> walletIdsByAlias = new HashMap<>();
    private final Map<String, String> offerIdsByBankAlias = new HashMap<>();
    private final Map<String, String> bankAliasByOfferBankCode = new HashMap<>(Map.of(
            "GARANTI", "bank-a",
            "YAPI_KREDI", "bank-b",
            "ISBANK", "bank-c"));
    private String lastOfferRequestId;
    private PreContractDisclosureResponse lastDisclosure;
    private String lastLoanId;
    private String lastBnplLimitId;
    private String lastBnplPurchaseId;
    private String lastBnplPurchaseFundingRef;
    private long expectedLoanRepaymentMinor;
    private String bnplFundingRef = "card-s-1";
    private String replayFirstResultBody;
    private int replayFirstStatus;
    private ContractVerificationResult lastContractVerification;

    public HttpResult lastResponse() {
        return lastResponse;
    }

    public void setLastRequest(String method, String path, String body, String idempotencyKey, HttpResult response) {
        this.lastHttpMethod = method;
        this.lastHttpPath = path;
        this.lastHttpBody = body;
        this.lastIdempotencyKey = idempotencyKey;
        this.lastResponse = response;
    }

    public String lastHttpMethod() {
        return lastHttpMethod;
    }

    public String lastHttpPath() {
        return lastHttpPath;
    }

    public String lastHttpBody() {
        return lastHttpBody;
    }

    public String lastIdempotencyKey() {
        return lastIdempotencyKey;
    }

    public String activeMandateId() {
        return activeMandateId;
    }

    public void putWalletId(String alias, String walletId) {
        walletIdsByAlias.put(alias, walletId);
    }

    public String walletId(String alias) {
        return walletIdsByAlias.getOrDefault(alias, alias);
    }

    public String lastOfferRequestId() {
        return lastOfferRequestId;
    }

    public void setLastOfferRequestId(String lastOfferRequestId) {
        this.lastOfferRequestId = lastOfferRequestId;
    }

    public Map<String, String> offerIdsByBankAlias() {
        return offerIdsByBankAlias;
    }

    public Map<String, String> bankAliasByOfferBankCode() {
        return bankAliasByOfferBankCode;
    }

    public PreContractDisclosureResponse lastDisclosure() {
        return lastDisclosure;
    }

    public void setLastDisclosure(PreContractDisclosureResponse lastDisclosure) {
        this.lastDisclosure = lastDisclosure;
    }

    public String lastLoanId() {
        return lastLoanId;
    }

    public void setLastLoanId(String lastLoanId) {
        this.lastLoanId = lastLoanId;
    }

    public long expectedLoanRepaymentMinor() {
        return expectedLoanRepaymentMinor;
    }

    public void setExpectedLoanRepaymentMinor(long expectedLoanRepaymentMinor) {
        this.expectedLoanRepaymentMinor = expectedLoanRepaymentMinor;
    }

    public String lastBnplLimitId() {
        return lastBnplLimitId;
    }

    public void setLastBnplLimitId(String lastBnplLimitId) {
        this.lastBnplLimitId = lastBnplLimitId;
    }

    public String lastBnplPurchaseId() {
        return lastBnplPurchaseId;
    }

    public void setLastBnplPurchaseId(String lastBnplPurchaseId) {
        this.lastBnplPurchaseId = lastBnplPurchaseId;
    }

    public String lastBnplPurchaseFundingRef() {
        return lastBnplPurchaseFundingRef;
    }

    public void setLastBnplPurchaseFundingRef(String lastBnplPurchaseFundingRef) {
        this.lastBnplPurchaseFundingRef = lastBnplPurchaseFundingRef;
    }

    public String bnplFundingRef() {
        return bnplFundingRef;
    }

    public void setBnplFundingRef(String bnplFundingRef) {
        this.bnplFundingRef = bnplFundingRef;
    }

    public void rememberReplayBaseline(int status, String body) {
        this.replayFirstStatus = status;
        this.replayFirstResultBody = body;
    }

    public int replayFirstStatus() {
        return replayFirstStatus;
    }

    public String replayFirstResultBody() {
        return replayFirstResultBody;
    }

    public ContractVerificationResult lastContractVerification() {
        return lastContractVerification;
    }

    public void setLastContractVerification(ContractVerificationResult lastContractVerification) {
        this.lastContractVerification = lastContractVerification;
    }
}
