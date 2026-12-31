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
    private boolean ddhMultiWalletEnabled = true;
    private int ddhMaxWalletsPerHolder = 5;
    private int ddhMaxQueriesBudget = 3;
    private int ddhMaxLatencyBudgetMs = 25;
    private boolean ddhDirhamSymbolEnabled = true;
    private String ddhDefaultDirhamForm = "DIGITAL";
    private int ddhSymbolMaxStatementLines = 200;
    private int ddhSymbolMaxQueriesBudget = 3;
    private int ddhSymbolMaxLatencyBudgetMs = 25;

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
        if (ddhMaxWalletsPerHolder < 1 || ddhMaxWalletsPerHolder > 20) {
            throw new IllegalStateException("ddhMaxWalletsPerHolder must be between 1 and 20");
        }
        if (ddhMaxQueriesBudget < 1 || ddhMaxQueriesBudget > 5 || ddhMaxLatencyBudgetMs < 1 || ddhMaxLatencyBudgetMs > 50) {
            throw new IllegalStateException("DDH I/O budgets out of policy bounds");
        }
        if (ddhDefaultDirhamForm == null
                || (!"PHYSICAL".equalsIgnoreCase(ddhDefaultDirhamForm.trim())
                && !"DIGITAL".equalsIgnoreCase(ddhDefaultDirhamForm.trim()))) {
            throw new IllegalStateException("ddhDefaultDirhamForm must be PHYSICAL or DIGITAL");
        }
        if (ddhSymbolMaxStatementLines < 1 || ddhSymbolMaxStatementLines > 1000) {
            throw new IllegalStateException("ddhSymbolMaxStatementLines must be between 1 and 1000");
        }
        if (ddhSymbolMaxQueriesBudget < 1 || ddhSymbolMaxQueriesBudget > 5
                || ddhSymbolMaxLatencyBudgetMs < 1 || ddhSymbolMaxLatencyBudgetMs > 50) {
            throw new IllegalStateException("DDH Dirham symbol I/O budgets out of policy bounds");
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

    public boolean isDdhMultiWalletEnabled() {
        return ddhMultiWalletEnabled;
    }

    public void setDdhMultiWalletEnabled(boolean ddhMultiWalletEnabled) {
        this.ddhMultiWalletEnabled = ddhMultiWalletEnabled;
    }

    public int getDdhMaxWalletsPerHolder() {
        return ddhMaxWalletsPerHolder;
    }

    public void setDdhMaxWalletsPerHolder(int ddhMaxWalletsPerHolder) {
        this.ddhMaxWalletsPerHolder = ddhMaxWalletsPerHolder;
    }

    public int getDdhMaxQueriesBudget() {
        return ddhMaxQueriesBudget;
    }

    public void setDdhMaxQueriesBudget(int ddhMaxQueriesBudget) {
        this.ddhMaxQueriesBudget = ddhMaxQueriesBudget;
    }

    public int getDdhMaxLatencyBudgetMs() {
        return ddhMaxLatencyBudgetMs;
    }

    public void setDdhMaxLatencyBudgetMs(int ddhMaxLatencyBudgetMs) {
        this.ddhMaxLatencyBudgetMs = ddhMaxLatencyBudgetMs;
    }

    public boolean isDdhDirhamSymbolEnabled() {
        return ddhDirhamSymbolEnabled;
    }

    public void setDdhDirhamSymbolEnabled(boolean ddhDirhamSymbolEnabled) {
        this.ddhDirhamSymbolEnabled = ddhDirhamSymbolEnabled;
    }

    public String getDdhDefaultDirhamForm() {
        return ddhDefaultDirhamForm;
    }

    public void setDdhDefaultDirhamForm(String ddhDefaultDirhamForm) {
        this.ddhDefaultDirhamForm = ddhDefaultDirhamForm;
    }

    public int getDdhSymbolMaxStatementLines() {
        return ddhSymbolMaxStatementLines;
    }

    public void setDdhSymbolMaxStatementLines(int ddhSymbolMaxStatementLines) {
        this.ddhSymbolMaxStatementLines = ddhSymbolMaxStatementLines;
    }

    public int getDdhSymbolMaxQueriesBudget() {
        return ddhSymbolMaxQueriesBudget;
    }

    public void setDdhSymbolMaxQueriesBudget(int ddhSymbolMaxQueriesBudget) {
        this.ddhSymbolMaxQueriesBudget = ddhSymbolMaxQueriesBudget;
    }

    public int getDdhSymbolMaxLatencyBudgetMs() {
        return ddhSymbolMaxLatencyBudgetMs;
    }

    public void setDdhSymbolMaxLatencyBudgetMs(int ddhSymbolMaxLatencyBudgetMs) {
        this.ddhSymbolMaxLatencyBudgetMs = ddhSymbolMaxLatencyBudgetMs;
    }
}
