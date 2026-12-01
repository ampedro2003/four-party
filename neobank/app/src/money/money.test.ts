import { describe, expect, it } from "vitest";
import { formatMoney, moneyParts, parseAmount, toInputText } from "./money";

describe("parseAmount", () => {
  it.each([
    ["25", 2500],
    ["12.5", 1250],
    ["12,50", 1250],
    ["0.01", 1],
    ["1 234,56", 123456],
    ["10000", 1000000],
    ["0.10", 10],
    ["000012", 1200],
    ["12.", 1200],
  ])("parses %s as %i minor units", (text, minor) => {
    expect(parseAmount(text, "EUR")).toEqual({ ok: true, amountMinor: minor });
  });

  it("never goes through floating point", () => {
    // In floats, 1.15 * 100 is 114.99999999999999 and 4.35 * 100 is 434.99999999999994.
    expect(parseAmount("1.15", "EUR")).toEqual({ ok: true, amountMinor: 115 });
    expect(parseAmount("4.35", "EUR")).toEqual({ ok: true, amountMinor: 435 });
  });

  it.each(["", "abc", "-5", "1.234", "1e3", "12.3.4", "1.234,56", "1,234.56", "9999999999999999"])(
    "refuses %j",
    (text) => {
      expect(parseAmount(text, "EUR").ok).toBe(false);
    },
  );
});

describe("formatting", () => {
  it("formats minor units", () => {
    expect(formatMoney({ amountMinor: 3500, currency: "EUR" })).toBe("€35.00");
    expect(formatMoney({ amountMinor: 123456, currency: "EUR" })).toBe("€1,234.56");
    expect(formatMoney({ amountMinor: 5, currency: "EUR" })).toBe("€0.05");
  });

  it("splits cents for display and marks negatives", () => {
    expect(moneyParts({ amountMinor: 3507, currency: "EUR" })).toEqual({
      whole: "€35",
      fraction: ".07",
    });
    expect(formatMoney({ amountMinor: -250, currency: "EUR" })).toBe("−€2.50");
  });
});

describe("toInputText", () => {
  it("turns minor units back into what a person types, and parses back exactly", () => {
    for (const minor of [1, 5, 100, 1250, 5000, 123456, 1000000]) {
      const text = toInputText(minor, "EUR");
      expect(parseAmount(text, "EUR")).toEqual({ ok: true, amountMinor: minor });
    }
    expect(toInputText(5000, "EUR")).toBe("50");
    expect(toInputText(1250, "EUR")).toBe("12.50");
    expect(toInputText(1000, "JPY")).toBe("1000");
  });
});
