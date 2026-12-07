import { CATALOGUE } from "./catalogue";

/**
 * The open order: quantities by item, and the idempotency key of its terminal session once one was
 * asked for (D1 design). Any change to the quantities drops the key, so a changed basket is a new
 * order; charging the same basket again replays the same session.
 */
export type Basket = { lines: Record<string, number>; orderKey: string | null };

const STORAGE_KEY = "till.basket";

export const EMPTY: Basket = { lines: {}, orderKey: null };

export function load(storage: Storage = sessionStorage): Basket {
  try {
    const parsed = JSON.parse(storage.getItem(STORAGE_KEY) ?? "null") as Basket | null;
    return parsed && typeof parsed.lines === "object" ? parsed : EMPTY;
  } catch {
    return EMPTY;
  }
}

export function save(basket: Basket, storage: Storage = sessionStorage): void {
  storage.setItem(STORAGE_KEY, JSON.stringify(basket));
}

export function change(basket: Basket, itemId: string, by: number): Basket {
  const quantity = Math.max(0, Math.min(99, (basket.lines[itemId] ?? 0) + by));
  const lines = { ...basket.lines };
  if (quantity === 0) delete lines[itemId];
  else lines[itemId] = quantity;
  return { lines, orderKey: null };
}

export function total(basket: Basket): number {
  return CATALOGUE.reduce((sum, item) => sum + item.priceMinor * (basket.lines[item.id] ?? 0), 0);
}

export function withKey(basket: Basket): Basket {
  return basket.orderKey ? basket : { ...basket, orderKey: crypto.randomUUID() };
}
