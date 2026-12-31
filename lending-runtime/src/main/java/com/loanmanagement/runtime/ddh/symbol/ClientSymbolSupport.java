package com.loanmanagement.runtime.ddh.symbol;

import java.util.Locale;

/**
 * Negotiated client rendering capability for the official CBUAE Dirham symbol (U+20C3).
 */
public enum ClientSymbolSupport {
    UNICODE_U20C3(true, false),
    VECTOR_SVG_BADGE(true, false),
    LEGACY_FALLBACK(false, true),
    ARABIC_FALLBACK(false, true);

    private final boolean officialSymbolSupported;
    private final boolean fallback;

    ClientSymbolSupport(boolean officialSymbolSupported, boolean fallback) {
        this.officialSymbolSupported = officialSymbolSupported;
        this.fallback = fallback;
    }

    public boolean supportsOfficialSymbol() {
        return officialSymbolSupported;
    }

    public boolean fallbackApplied() {
        return fallback;
    }

    public static ClientSymbolSupport parseStrict(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new DdhSymbolValidationException(
                    "CLIENT_CAPABILITY_INVALID",
                    "clientCapability is required (UNICODE_U20C3, VECTOR_SVG_BADGE, LEGACY_FALLBACK, ARABIC_FALLBACK)");
        }
        try {
            return ClientSymbolSupport.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new DdhSymbolValidationException(
                    "CLIENT_CAPABILITY_INVALID", "Unsupported clientCapability: " + raw);
        }
    }

    public static ClientSymbolSupport parseOrDefault(String raw, ClientSymbolSupport defaultCapability) {
        if (raw == null || raw.isBlank()) {
            return defaultCapability;
        }
        return parseStrict(raw);
    }
}
