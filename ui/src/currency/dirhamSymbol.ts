/**
 * Official CBUAE Dirham symbol presentation formatter for ELMS-71.
 *
 * Renders AED amounts using the official UAE Dirham Sign (Unicode 18.0 U+20C3) where the
 * client environment declares or loads glyph support, falling back cleanly to ISO 4217 "AED"
 * without ever emitting both symbol and code simultaneously or mutating API payload currency codes.
 */

export const ISO_4217_AED = "AED" as const;
export const OFFICIAL_DIRHAM_SYMBOL = "\u20C3" as const;
export const OFFICIAL_DIRHAM_CODE_POINT = "U+20C3" as const;
export const ARABIC_DIRHAM_FALLBACK = "\u062F.\u0625" as const;
export const NON_BREAKING_SPACE = "\u00A0" as const;

export type DirhamForm = "PHYSICAL" | "DIGITAL";
export type ClientDirhamSymbolCapability =
  | "UNICODE_U20C3"
  | "VECTOR_SVG_BADGE"
  | "LEGACY_FALLBACK"
  | "ARABIC_FALLBACK";

export interface FormatDirhamOptions {
  capability?: ClientDirhamSymbolCapability;
  dirhamForm?: DirhamForm;
}

export interface RenderedDirhamResult {
  amount: number;
  currency: string;
  formattedText: string;
  displaySymbol: string;
  officialSymbolUsed: boolean;
  fallbackApplied: boolean;
  dirhamForm: DirhamForm;
  capability: ClientDirhamSymbolCapability;
}

export function assertIso4217AedPayloadCurrency(currency: string): typeof ISO_4217_AED {
  const trimmed = typeof currency === "string" ? currency.trim() : "";
  if (trimmed !== ISO_4217_AED) {
    throw new RangeError(
      `API payload currency must remain ISO 4217 AED (never a display symbol); received "${trimmed}"`,
    );
  }
  return ISO_4217_AED;
}

export function detectClientDirhamSymbolCapability(): ClientDirhamSymbolCapability {
  if (typeof document === "undefined") {
    return "LEGACY_FALLBACK";
  }
  const attr = document.documentElement?.dataset?.dirhamSymbolSupport?.trim().toLowerCase();
  if (attr === "unicode" || attr === "unicode_u20c3" || attr === "true") {
    return "UNICODE_U20C3";
  }
  if (attr === "svg" || attr === "vector_svg_badge") {
    return "VECTOR_SVG_BADGE";
  }
  if (attr === "arabic" || attr === "arabic_fallback") {
    return "ARABIC_FALLBACK";
  }
  if (attr === "fallback" || attr === "legacy_fallback" || attr === "false") {
    return "LEGACY_FALLBACK";
  }
  const fontSet = document.fonts;
  if (fontSet && typeof fontSet.forEach === "function") {
    let loadedDirhamFont = false;
    fontSet.forEach((face) => {
      if (face.status === "loaded" && /dirham/i.test(face.family)) {
        loadedDirhamFont = true;
      }
    });
    if (loadedDirhamFont) {
      return "UNICODE_U20C3";
    }
  }
  return "LEGACY_FALLBACK";
}

export function formatCurrencyWithOfficialDirham(
  amount: number,
  currency: string = ISO_4217_AED,
  options?: FormatDirhamOptions,
): RenderedDirhamResult {
  const code = currency && currency.trim() ? currency.trim().toUpperCase() : ISO_4217_AED;
  const dirhamForm: DirhamForm = options?.dirhamForm ?? "DIGITAL";
  const capability: ClientDirhamSymbolCapability =
    options?.capability ?? detectClientDirhamSymbolCapability();

  const isNegative = amount < 0;
  const absFormatted = Math.abs(amount).toLocaleString("en-US", {
    minimumFractionDigits: 2,
    maximumFractionDigits: 2,
  });

  if (code !== ISO_4217_AED) {
    return {
      amount,
      currency: code,
      formattedText: `${isNegative ? "-" : ""}${code} ${absFormatted}`,
      displaySymbol: code,
      officialSymbolUsed: false,
      fallbackApplied: false,
      dirhamForm,
      capability,
    };
  }

  let displaySymbol: string = ISO_4217_AED;
  let officialSymbolUsed = false;
  let fallbackApplied = true;
  if (capability === "UNICODE_U20C3" || capability === "VECTOR_SVG_BADGE") {
    displaySymbol = OFFICIAL_DIRHAM_SYMBOL;
    officialSymbolUsed = true;
    fallbackApplied = false;
  } else if (capability === "ARABIC_FALLBACK") {
    displaySymbol = ARABIC_DIRHAM_FALLBACK;
    officialSymbolUsed = false;
    fallbackApplied = true;
  }

  return {
    amount,
    currency: ISO_4217_AED,
    formattedText: `${isNegative ? "-" : ""}${displaySymbol}${NON_BREAKING_SPACE}${absFormatted}`,
    displaySymbol,
    officialSymbolUsed,
    fallbackApplied,
    dirhamForm,
    capability,
  };
}

export function formatMinorCurrencyWithOfficialDirham(
  minorUnits: number,
  currency: string = ISO_4217_AED,
  options?: FormatDirhamOptions,
): RenderedDirhamResult {
  return formatCurrencyWithOfficialDirham(minorUnits / 100, currency, options);
}
