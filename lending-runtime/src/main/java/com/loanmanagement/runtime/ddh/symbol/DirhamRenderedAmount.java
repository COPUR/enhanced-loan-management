package com.loanmanagement.runtime.ddh.symbol;

import java.math.BigDecimal;

/**
 * Structured monetary display payload enforcing CBUAE placement, exclusivity, and ISO 4217 AED retention.
 */
public record DirhamRenderedAmount(
        BigDecimal amount,
        String currency,
        DirhamForm dirhamForm,
        ClientSymbolSupport clientCapability,
        String displaySymbol,
        String symbolCodePoint,
        String formattedAmount,
        boolean officialSymbolUsed,
        boolean fallbackApplied,
        String assetId,
        int minDigitalSizePx,
        int minPrintSizePt,
        String clearspaceRatio
) {
}
