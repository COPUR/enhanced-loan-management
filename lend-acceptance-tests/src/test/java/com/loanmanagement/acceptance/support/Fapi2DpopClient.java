package com.loanmanagement.acceptance.support;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.Map;
import java.util.UUID;

public final class Fapi2DpopClient {

    public static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final String ISSUER = "https://auth.fintechbankx.internal";
    private static final String AUDIENCE = "https://api.fintechbankx.internal";
    private static final String ALL_LEND_SCOPES =
            "lend.marketplace.read lend.marketplace.write "
                    + "lend.bnpl.read lend.bnpl.write lend.bnpl.collect "
                    + "lend.wallet.read lend.wallet.write "
                    + "lend.compliance.read lend.compliance.write "
                    + "lend.loan.read lend.loan.write";

    private final ECKey issuerEcKey;
    private final ECKey clientDpopKey;
    private final HttpClient httpClient;

    public Fapi2DpopClient(ECKey issuerEcKey) {
        this.issuerEcKey = issuerEcKey;
        this.clientDpopKey = generateDpopKey();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public record HttpResult(int status, String body) {
    }

    public HttpResult request(
            String method,
            String baseUrl,
            String path,
            String jsonBody,
            String idempotencyKey,
            String mandateId) {
        try {
            String fullUrl = baseUrl + path;
            String accessToken = issueAccessToken();
            String dpopProof = createDpopProof(method, fullUrl, accessToken);
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(fullUrl))
                    .timeout(Duration.ofSeconds(30))
                    .header("Authorization", "DPoP " + accessToken)
                    .header("DPoP", dpopProof)
                    .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                    .header("traceparent", TRACEPARENT);
            if (idempotencyKey != null && !idempotencyKey.isBlank()) {
                builder.header("Idempotency-Key", idempotencyKey);
            }
            if (mandateId != null && !mandateId.isBlank()) {
                builder.header("X-Agent-Mandate-ID", mandateId);
            }
            if ("GET".equalsIgnoreCase(method)) {
                builder.GET();
            } else {
                builder.header("Content-Type", "application/json")
                        .method(method, HttpRequest.BodyPublishers.ofString(jsonBody != null ? jsonBody : "{}"));
            }
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            return new HttpResult(response.statusCode(), response.body());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted calling " + method + " " + path, ex);
        } catch (Exception ex) {
            throw new IllegalStateException("HTTP call failed for " + method + " " + path, ex);
        }
    }

    private String issueAccessToken() throws Exception {
        Instant now = Instant.now();
        JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.ES256)
                .keyID(issuerEcKey.getKeyID())
                .type(new JOSEObjectType("at+jwt"))
                .build();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .audience(AUDIENCE)
                .subject("lend-acceptance-agent")
                .claim("scope", ALL_LEND_SCOPES)
                .claim("cnf", Map.of("jkt", clientDpopKey.computeThumbprint().toString()))
                .issueTime(Date.from(now))
                .notBeforeTime(Date.from(now.minusSeconds(5)))
                .expirationTime(Date.from(now.plusSeconds(300)))
                .build();
        SignedJWT jwt = new SignedJWT(header, claims);
        jwt.sign(new ECDSASigner(issuerEcKey.toECPrivateKey()));
        return jwt.serialize();
    }

    private String createDpopProof(String htm, String htu, String accessToken) throws Exception {
        Instant now = Instant.now();
        byte[] hash = MessageDigest.getInstance("SHA-256")
                .digest(accessToken.getBytes(StandardCharsets.US_ASCII));
        String ath = Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.ES256)
                .type(new JOSEObjectType("dpop+jwt"))
                .jwk(clientDpopKey.toPublicJWK())
                .build();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .jwtID(UUID.randomUUID().toString())
                .claim("htm", htm)
                .claim("htu", htu)
                .claim("ath", ath)
                .issueTime(Date.from(now))
                .build();
        SignedJWT jwt = new SignedJWT(header, claims);
        jwt.sign(new ECDSASigner(clientDpopKey.toECPrivateKey()));
        return jwt.serialize();
    }

    private static ECKey generateDpopKey() {
        try {
            return new ECKeyGenerator(Curve.P_256)
                    .keyID("lend-acc-client-dpop")
                    .algorithm(JWSAlgorithm.ES256)
                    .generate();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to generate DPoP EC key", ex);
        }
    }
}
