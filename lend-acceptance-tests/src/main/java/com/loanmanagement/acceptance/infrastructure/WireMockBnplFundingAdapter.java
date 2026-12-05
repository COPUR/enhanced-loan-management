package com.loanmanagement.acceptance.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.bnpl.domain.model.BnplFundingRail;
import com.loanmanagement.bnpl.domain.port.BnplFundingCollectionPort;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;

public class WireMockBnplFundingAdapter implements BnplFundingCollectionPort {

    private final String baseUrl;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    public WireMockBnplFundingAdapter(String baseUrl, ObjectMapper objectMapper) {
        this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    @Override
    public String collectInstalment(
            BnplFundingRail rail,
            String fundingRef,
            String purchaseId,
            int instalmentNumber,
            long amountMinorUnits,
            String currency) {
        try {
            String json = objectMapper.writeValueAsString(new CollectRequest(
                    rail.name(), fundingRef, purchaseId, instalmentNumber, amountMinorUnits, currency));
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/funding/collect/" + fundingRef))
                    .timeout(Duration.ofSeconds(3))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 402 || response.statusCode() == 422) {
                throw new FundingCollectionException(
                        "FUNDING_RAIL_DECLINED",
                        "Funding rail " + rail + " declined collection for " + fundingRef);
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new FundingCollectionException(
                        "FUNDING_RAIL_ERROR",
                        "Funding rail error " + response.statusCode());
            }
            CollectResponse body = objectMapper.readValue(response.body(), CollectResponse.class);
            return body.collectionRef();
        } catch (FundingCollectionException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted during funding collection", ex);
        } catch (IOException ex) {
            throw new IllegalStateException("I/O error during funding collection", ex);
        }
    }

    private record CollectRequest(
            String rail, String fundingRef, String purchaseId, int instalmentNumber, long amountMinorUnits, String currency) {}

    private record CollectResponse(String collectionRef) {}
}
