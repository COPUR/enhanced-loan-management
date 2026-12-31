package com.loanmanagement.runtime.ddh.symbol;

/**
 * Official Central Bank of the UAE (CBUAE) Dirham symbol constants for physical and digital forms.
 *
 * <p>Unicode 18.0 assigns code point U+20C3 (UAE DIRHAM SIGN). Wire API currency codes MUST
 * strictly remain ISO 4217 {@code AED}; presentation layers render U+20C3 where supported and
 * fall back cleanly to {@code AED} (or Arabic {@code د.إ} when explicitly negotiated).</p>
 */
public final class DirhamSymbolConstants {

    public static final String ISO_4217_AED = "AED";
    public static final String OFFICIAL_UNICODE_SYMBOL = "\u20C3";
    public static final String OFFICIAL_CODE_POINT = "U+20C3";
    public static final String OFFICIAL_HTML_ENTITY = "&#x20C3;";
    public static final String ARABIC_FALLBACK_SYMBOL = "\u062F.\u0625";
    public static final String NON_BREAKING_SPACE = "\u00A0";
    public static final int MIN_DIGITAL_SIZE_PX = 12;
    public static final int MIN_PRINT_SIZE_PT = 5;
    public static final String STANDALONE_CLEARSPACE_RATIO = "1/3";

    private DirhamSymbolConstants() {
    }
}
