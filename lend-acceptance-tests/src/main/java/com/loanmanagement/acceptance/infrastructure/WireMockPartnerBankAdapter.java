package com.loanmanagement.acceptance.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.marketplace.domain.model.BankCode;
import com.loanmanagement.marketplace.domain.port.PartnerBankAdapterPort;
import com.loanmanagement.marketplace.domain.port.PartnerBankApprovalResult;
import com.loanmanagement.marketplace.domain.port.PartnerBankQuote;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

public class WireMockPartnerBankAdapter implements PartnerBankAdapterPort {

    private final BankCode bankCode;
    private final String baseUrl;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    public WireMockPartnerBankAdapter(BankCode bankCode, String baseUrl, ObjectMapper objectMapper) {
        this.bankCode = Objects.requireNonNull(bankCode, "bankCode must not be null");
        this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    @Override
    public BankCode bankCode() {
        return bankCode;
    }

    @Override
    public PartnerBankQuote requestQuote(String customerRef, long amountMinorUnits, String currency, int termMonths) {
        String body = postJson("/partner-banks/" + bankCode.name() + "/quotes", new QuoteRequest(
                customerRef, amountMinorUnits, currency, termMonths));
        try {
            QuoteResponse resp = objectMapper.readValue(body, QuoteResponse.class);
            return new PartnerBankQuote(
                    bankCode,
                    resp.bankName(),
                    amountMinorUnits,
                    currency,
                    termMonths,
                    resp.nominalAnnualRateBps(),
                    resp.bsmvRateBps(),
                    resp.kkdfRateBps());
        } catch (IOException ex) {
            throw new IllegalStateException("Failed parsing partner bank quote for " + bankCode, ex);
        }
    }

    @Override
    public PartnerBankApprovalResult approveAndDisburse(
            String requestId,
            String offerId,
            String customerRef,
            long amountMinorUnits,
            String currency) {
        String body = postJson("/partner-banks/" + bankCode.name() + "/approve", new ApproveRequest(
                requestId, offerId, customerRef, amountMinorUnits, currency));
        try {
            ApproveResponse resp = objectMapper.readValue(body, ApproveResponse.class);
            return new PartnerBankApprovalResult(resp.bankChannelRef(), Instant.now());
        } catch (IOException ex) {
            throw new IllegalStateException("Failed parsing approval from " + bankCode, ex);
        }
    }

    @Override
    public String returnDisbursedFunds(
            String disbursementId,
            String bankChannelRef,
            long amountMinorUnits,
            String currency,
            String reasonCode) {
        String body = postJson("/partner-banks/" + bankCode.name() + "/return-funds", new ReturnRequest(
                disbursementId, bankChannelRef, amountMinorUnits, currency, reasonCode));
        try {
            ReturnResponse resp = objectMapper.readValue(body, ReturnResponse.class);
            return resp.compensationRef();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed parsing compensation ref from " + bankCode, ex);
        }
    }

    private String postJson(String path, Object payload) {
        try {
            String json = objectMapper.writeValueAsString(payload);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(3))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("Partner bank " + bankCode + " HTTP status " + response.statusCode());
            }
            return response.body();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted calling partner bank " + bankCode, ex);
        } catch (IOException ex) {
            throw new IllegalStateException("I/O error calling partner bank " + bankCode, ex);
        }
    }

    private record QuoteRequest(String customerRef, long amountMinorUnits, String currency, int termMonths) {}
    private record QuoteResponse(String bankName, int nominalAnnualRateBps, int bsmvRateBps, int kkdfRateBps) {}
    private record ApproveRequest(String requestId, String offerId, String customerRef, long amountMinorUnits, String currency) {}
    private record ApproveResponse(String bankChannelRef) {}
    private record ReturnRequest(String disbursementId, String bankChannelRef, long amountMinorUnits, String currency, String reasonCode) {}
    private record ReturnResponse(String compensationRef) {}
}
