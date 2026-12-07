/** What Coffee Corner sells (D1 design). Prices in euro cents. */
export type Item = { id: string; name: string; priceMinor: number; emoji: string };

export const CATALOGUE: readonly Item[] = [
  { id: "espresso", name: "Espresso", priceMinor: 120, emoji: "☕" },
  { id: "cappuccino", name: "Cappuccino", priceMinor: 230, emoji: "🥛" },
  { id: "nata", name: "Pastel de nata", priceMinor: 130, emoji: "🥧" },
  { id: "croissant", name: "Croissant", priceMinor: 180, emoji: "🥐" },
  { id: "juice", name: "Orange juice", priceMinor: 250, emoji: "🍊" },
];

export function formatMoney(amountMinor: number, currency = "EUR"): string {
  return new Intl.NumberFormat("en-IE", { style: "currency", currency }).format(amountMinor / 100);
}
