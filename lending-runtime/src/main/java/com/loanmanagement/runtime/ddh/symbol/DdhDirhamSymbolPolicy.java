package com.loanmanagement.runtime.ddh.symbol;

import com.loanmanagement.runtime.config.LendingRuntimeProperties;

import java.util.Objects;
import java.util.Set;

/**
 * Single validated policy and per-endpoint I/O budget configuration for ELMS-71:
 * Official Dirham symbol support in wallets, statements and APIs.
 */
public record DdhDirhamSymbolPolicy(
        boolean enabled,
        DirhamForm defaultDirhamForm,
        ClientSymbolSupport defaultClientCapability,
        int maxStatementLines,
        Set<String> allowedActorRoles,
        int maxQueriesPerRequest,
        int maxLatencyBudgetMs,
        int maxQueryPageSize
) {

    public static final Set<String> DEFAULT_ALLOWED_ROLES = Set.of(
            "owner",
            "lend-operator",
            "lending-operator",
            "treasury-officer",
            "wallet-operator",
            "cbdc-compliance-officer"
    );

    public DdhDirhamSymbolPolicy {
        Objects.requireNonNull(defaultDirhamForm, "defaultDirhamForm must not be null");
        Objects.requireNonNull(defaultClientCapability, "defaultClientCapability must not be null");
        if (maxStatementLines < 1 || maxStatementLines > 1000) {
            throw new IllegalArgumentException("maxStatementLines must be between 1 and 1000");
        }
        if (allowedActorRoles == null || allowedActorRoles.isEmpty()) {
            throw new IllegalArgumentException("allowedActorRoles must not be empty");
        }
        allowedActorRoles = Set.copyOf(allowedActorRoles);
        if (maxQueriesPerRequest < 1 || maxQueriesPerRequest > 5) {
            throw new IllegalArgumentException("maxQueriesPerRequest must be between 1 and 5");
        }
        if (maxLatencyBudgetMs < 1 || maxLatencyBudgetMs > 50) {
            throw new IllegalArgumentException("maxLatencyBudgetMs must be between 1 and 50");
        }
        if (maxQueryPageSize < 1 || maxQueryPageSize > 100) {
            throw new IllegalArgumentException("maxQueryPageSize must be between 1 and 100");
        }
    }

    public static DdhDirhamSymbolPolicy defaults() {
        return new DdhDirhamSymbolPolicy(
                true,
                DirhamForm.DIGITAL,
                ClientSymbolSupport.LEGACY_FALLBACK,
                200,
                DEFAULT_ALLOWED_ROLES,
                3,
                25,
                25
        );
    }

    public static DdhDirhamSymbolPolicy fromProperties(LendingRuntimeProperties properties) {
        Objects.requireNonNull(properties, "properties must not be null");
        return new DdhDirhamSymbolPolicy(
                properties.isDdhDirhamSymbolEnabled(),
                DirhamForm.parse(properties.getDdhDefaultDirhamForm()),
                ClientSymbolSupport.LEGACY_FALLBACK,
                properties.getDdhSymbolMaxStatementLines(),
                DEFAULT_ALLOWED_ROLES,
                properties.getDdhSymbolMaxQueriesBudget(),
                properties.getDdhSymbolMaxLatencyBudgetMs(),
                25
        );
    }

    public DdhDirhamSymbolPolicy withEnabled(boolean nextEnabled) {
        return new DdhDirhamSymbolPolicy(
                nextEnabled,
                defaultDirhamForm,
                defaultClientCapability,
                maxStatementLines,
                allowedActorRoles,
                maxQueriesPerRequest,
                maxLatencyBudgetMs,
                maxQueryPageSize
        );
    }
}
