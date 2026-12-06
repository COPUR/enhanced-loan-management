package com.loanmanagement.runtime.config;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;
import java.util.Locale;
import java.util.Set;

@ConfigurationProperties(prefix = "lend.runtime")
public class LendingRuntimeProperties {

    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "::1", "[::1]");

    private String environmentMode = "local";
    private String authMode = "local-issuer";
    private String publicBaseUrl = "";
    private String issuerUri = "";
    private String audience = "";
    private String operatorUsername = "";
    private String operatorPasswordSha256 = "";
    private long tokenTtlSeconds = 600;
    private String kafkaTopic = "lend.events.v1";
    private boolean dryRun = true;

    @PostConstruct
    public void validateGuardrails() {
        if ("local-issuer".equalsIgnoreCase(authMode) && "production".equalsIgnoreCase(environmentMode)) {
            URI uri = URI.create(publicBaseUrl == null ? "" : publicBaseUrl.trim());
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            if (!LOOPBACK_HOSTS.contains(host)) {
                throw new IllegalStateException(
                        "AUTH_MODE=local-issuer is forbidden in production on non-loopback origin: " + publicBaseUrl);
            }
        }
    }

    public String getEnvironmentMode() {
        return environmentMode;
    }

    public void setEnvironmentMode(String environmentMode) {
        this.environmentMode = environmentMode;
    }

    public String getAuthMode() {
        return authMode;
    }

    public void setAuthMode(String authMode) {
        this.authMode = authMode;
    }

    public String getPublicBaseUrl() {
        return publicBaseUrl;
    }

    public void setPublicBaseUrl(String publicBaseUrl) {
        this.publicBaseUrl = publicBaseUrl;
    }

    public String getIssuerUri() {
        return issuerUri;
    }

    public void setIssuerUri(String issuerUri) {
        this.issuerUri = issuerUri;
    }

    public String getAudience() {
        return audience;
    }

    public void setAudience(String audience) {
        this.audience = audience;
    }

    public String getOperatorUsername() {
        return operatorUsername;
    }

    public void setOperatorUsername(String operatorUsername) {
        this.operatorUsername = operatorUsername;
    }

    public String getOperatorPasswordSha256() {
        return operatorPasswordSha256;
    }

    public void setOperatorPasswordSha256(String operatorPasswordSha256) {
        this.operatorPasswordSha256 = operatorPasswordSha256;
    }

    public long getTokenTtlSeconds() {
        return tokenTtlSeconds;
    }

    public void setTokenTtlSeconds(long tokenTtlSeconds) {
        this.tokenTtlSeconds = tokenTtlSeconds;
    }

    public String getKafkaTopic() {
        return kafkaTopic;
    }

    public void setKafkaTopic(String kafkaTopic) {
        this.kafkaTopic = kafkaTopic;
    }

    public boolean isDryRun() {
        return dryRun;
    }

    public void setDryRun(boolean dryRun) {
        this.dryRun = dryRun;
    }
}
