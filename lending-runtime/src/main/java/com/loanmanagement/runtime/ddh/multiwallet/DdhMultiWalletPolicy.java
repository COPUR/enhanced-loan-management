package com.loanmanagement.runtime.ddh.multiwallet;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Set;

/**
 * Validated policy and per-endpoint I/O budget configuration for ELMS-70:
 * Digital Dirham multiple wallets per user, holder access restrictions, and collective holding limits.
 */
public record DdhMultiWalletPolicy(
        boolean enabled,
        int maxActiveWalletsPerHolder,
        BigDecimal residentCollectiveLimit,
        BigDecimal corporateCollectiveLimit,
        BigDecimal touristCollectiveLimit,
        BigDecimal governmentCollectiveLimit,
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

    public DdhMultiWalletPolicy {
        if (maxActiveWalletsPerHolder < 1 || maxActiveWalletsPerHolder > 20) {
            throw new IllegalArgumentException("maxActiveWalletsPerHolder must be between 1 and 20");
        }
        residentCollectiveLimit = requirePositiveMoney(residentCollectiveLimit, "residentCollectiveLimit");
        corporateCollectiveLimit = requirePositiveMoney(corporateCollectiveLimit, "corporateCollectiveLimit");
        touristCollectiveLimit = requirePositiveMoney(touristCollectiveLimit, "touristCollectiveLimit");
        governmentCollectiveLimit = requirePositiveMoney(governmentCollectiveLimit, "governmentCollectiveLimit");
        if (touristCollectiveLimit.compareTo(residentCollectiveLimit) > 0) {
            throw new IllegalArgumentException("touristCollectiveLimit must not exceed residentCollectiveLimit");
        }
        if (allowedActorRoles == null || allowedActorRoles.isEmpty()) {
            throw new IllegalArgumentException("allowedActorRoles must not be empty");
        }
        allowedActorRoles = Set.copyOf(allowedActorRoles);
        if (maxQueriesPerRequest < 1 || maxQueriesPerRequest > 5) {
            throw new IllegalArgumentException("maxQueriesPerRequest budget must be between 1 and 5");
        }
        if (maxLatencyBudgetMs < 1 || maxLatencyBudgetMs > 50) {
            throw new IllegalArgumentException("maxLatencyBudgetMs budget must be between 1 and 50");
        }
        if (maxQueryPageSize < 1 || maxQueryPageSize > 100) {
            throw new IllegalArgumentException("maxQueryPageSize must be between 1 and 100");
        }
    }

    public static DdhMultiWalletPolicy defaults() {
        return new DdhMultiWalletPolicy(
                true,
                5,
                new BigDecimal("25000.00"),
                new BigDecimal("250000.00"),
                new BigDecimal("10000.00"),
                new BigDecimal("10000000.00"),
                DEFAULT_ALLOWED_ROLES,
                3,
                25,
                25
        );
    }

    public DdhMultiWalletPolicy withEnabled(boolean nextEnabled) {
        return new DdhMultiWalletPolicy(
                nextEnabled,
                maxActiveWalletsPerHolder,
                residentCollectiveLimit,
                corporateCollectiveLimit,
                touristCollectiveLimit,
                governmentCollectiveLimit,
                allowedActorRoles,
                maxQueriesPerRequest,
                maxLatencyBudgetMs,
                maxQueryPageSize
        );
    }

    public BigDecimal collectiveLimitFor(DdhHolderType holderType) {
        if (holderType == null || !holderType.isEligible()) {
            throw new IllegalArgumentException("Ineligible holderType has no collective holding limit: " + holderType);
        }
        return switch (holderType) {
            case RESIDENT_INDIVIDUAL -> residentCollectiveLimit;
            case UAE_CORPORATE -> corporateCollectiveLimit;
            case TOURIST_VISITOR -> touristCollectiveLimit;
            case GOVERNMENT_ENTITY -> governmentCollectiveLimit;
            default -> throw new IllegalArgumentException("Unsupported eligible holderType: " + holderType);
        };
    }

    private static BigDecimal requirePositiveMoney(BigDecimal value, String field) {
        if (value == null || value.scale() > 2 || value.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException(field + " must be positive with scale <= 2");
        }
        return value.setScale(2, RoundingMode.HALF_EVEN);
    }
}
