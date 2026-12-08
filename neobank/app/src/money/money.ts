/**
 * Money in the app is always integer minor units plus an ISO 4217 currency, exactly as the API sends it
 * (conventions §1). Nothing here does arithmetic on floats: typed amounts are parsed as text, and
 * formatting builds the displayed number from integers.
 */

export type Money = { amountMinor: number; currency: string };

/** Minor units per major unit (ISO 4217): the currencies Cais holds (N7). JPY has none. */
const DECIMALS: Record<string, number> = { EUR: 2, USD: 2, GBP: 2, CHF: 2, JPY: 0 };

export function decimalsOf(currency: string): number {
  return DECIMALS[currency] ?? 2;
}

export type ParseResult = { ok: true; amountMinor: number } | { ok: false; reason: string };

/**
 * "12", "12.5", "12,50" or "1 234,56" → minor units, by string manipulation only.
 * Refuses more decimals than the currency has, negative numbers and anything that isn't a number.
 */
export function parseAmount(text: string, currency: string): ParseResult {
  const decimals = decimalsOf(currency);
  const cleaned = text.trim().replace(/\s/g, "").replace(",", ".");
  if (cleaned === "") return { ok: false, reason: "Enter an amount" };
  const match = /^(\d+)(?:\.(\d*))?$/.exec(cleaned);
  if (!match) return { ok: false, reason: "Enter a number, like 25 or 12.50" };
  const whole = match[1] ?? "0";
  const fraction = match[2] ?? "";
  if (fraction.length > decimals) {
    return { ok: false, reason: `Use at most ${decimals} decimal places` };
  }
  const digits = (whole + fraction.padEnd(decimals, "0")).replace(/^0+(?=\d)/, "");
  if (digits.length > 15) return { ok: false, reason: "That amount is too large" };
  return { ok: true, amountMinor: Number(digits) };
}

/** The parts of an amount for display: "€1,234" and ".56", so cents can be styled smaller. */
export function moneyParts(money: Money, locale = "en-IE"): { whole: string; fraction: string } {
  const decimals = decimalsOf(money.currency);
  const negative = money.amountMinor < 0;
  const absolute = Math.abs(money.amountMinor);
  const unit = 10 ** decimals;
  // Subtract the remainder first so the division is exact: no float rounding even near 2^53.
  const wholeUnits = (absolute - (absolute % unit)) / unit;
  const fractionDigits = String(absolute % unit).padStart(decimals, "0");

  const wholeText = new Intl.NumberFormat(locale, {
    style: "currency",
    currency: money.currency,
    minimumFractionDigits: 0,
    maximumFractionDigits: 0,
  }).format(wholeUnits);
  const separator =
    new Intl.NumberFormat(locale).formatToParts(1.5).find((part) => part.type === "decimal")
      ?.value ?? ".";

  return {
    whole: (negative ? "−" : "") + wholeText,
    fraction: decimals === 0 ? "" : separator + fractionDigits,
  };
}

/** "€1,234.56" */
export function formatMoney(money: Money, locale = "en-IE"): string {
  const { whole, fraction } = moneyParts(money, locale);
  return whole + fraction;
}

/**
 * What to put in an amount field for a given amount: 5000 EUR → "50", 1250 EUR → "12.50". Integer
 * maths only; parseAmount reads it back to the same minor units.
 */
export function toInputText(amountMinor: number, currency: string): string {
  const decimals = decimalsOf(currency);
  const unit = 10 ** decimals;
  const whole = (amountMinor - (amountMinor % unit)) / unit;
  const fraction = amountMinor % unit;
  return fraction === 0 ? String(whole) : `${whole}.${String(fraction).padStart(decimals, "0")}`;
}

/**
 * Note: amounts are JavaScript numbers, exact up to 2^53 (about 90 trillion euros in cents). The API's
 * int64 could go beyond that; N1's limits never get close.
 */
