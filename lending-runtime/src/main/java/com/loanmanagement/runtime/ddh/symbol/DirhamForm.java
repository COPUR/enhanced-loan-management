package com.loanmanagement.runtime.ddh.symbol;

import java.util.Locale;

/**
 * Official CBUAE Dirham symbol forms: physical national currency vs Digital Dirham (CBDC).
 */
public enum DirhamForm {
    PHYSICAL("cbuae-dirham-physical-v1", "Official CBUAE physical Dirham symbol (D with two horizontal bars)"),
    DIGITAL("cbuae-dirham-digital-v1", "Official CBUAE Digital Dirham CBDC symbol (symbol enclosed in circle)");

    private final String assetId;
    private final String description;

    DirhamForm(String assetId, String description) {
        this.assetId = assetId;
        this.description = description;
    }

    public String assetId() {
        return assetId;
    }

    public String description() {
        return description;
    }

    public static DirhamForm parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new DdhSymbolValidationException("DIRHAM_FORM_INVALID", "dirhamForm is required (PHYSICAL or DIGITAL)");
        }
        try {
            return DirhamForm.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new DdhSymbolValidationException("DIRHAM_FORM_INVALID", "Unsupported dirhamForm: " + raw);
        }
    }
}
