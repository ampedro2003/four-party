/** €3.50 (en-IE keeps the symbol in front). */
export function formatMoney(amountMinor: number, currency: string): string {
  return new Intl.NumberFormat("en-IE", { style: "currency", currency }).format(amountMinor / 100);
}

/** "7 Dec, 14:05" in the viewer's time zone. */
export function formatTime(iso: string): string {
  return new Intl.DateTimeFormat("en-IE", {
    day: "numeric",
    month: "short",
    hour: "2-digit",
    minute: "2-digit",
  }).format(new Date(iso));
}

/** "7 Dec 2026" for a settlement date (a plain date, no time zone). */
export function formatDate(date: string): string {
  const [y, m, d] = date.split("-").map(Number);
  return new Intl.DateTimeFormat("en-IE", {
    day: "numeric",
    month: "short",
    year: "numeric",
    timeZone: "UTC",
  }).format(new Date(Date.UTC(y ?? 1970, (m ?? 1) - 1, d ?? 1)));
}

type Tone = "ok" | "wait" | "bad" | "muted";

/** A payment's state in the merchant's words, from its status and clearing (ADR 0031). */
export function paymentState(p: {
  status: string;
  clearing?: { status: string; rejectionReason?: string };
}): { label: string; tone: Tone; hint?: string } {
  switch (p.status) {
    case "SETTLED":
      return { label: "Settled", tone: "ok", hint: "Paid out" };
    case "CAPTURED":
      if (p.clearing?.status === "REJECTED")
        return { label: "Not settled", tone: "bad", hint: p.clearing.rejectionReason };
      if (p.clearing?.status === "ACCEPTED")
        return { label: "Settling", tone: "wait", hint: "Accepted by the network" };
      if (p.clearing?.status === "SUBMITTED")
        return { label: "Settling", tone: "wait", hint: "Sent to the network" };
      return { label: "Captured", tone: "wait", hint: "Sent with today's clearing" };
    case "AUTHORIZED":
      return { label: "Authorized", tone: "wait", hint: "Not captured yet" };
    case "DECLINED":
      return { label: "Declined", tone: "bad" };
    case "FAILED":
      return { label: "Failed", tone: "bad" };
    case "CANCELLED":
      return { label: "Cancelled", tone: "muted" };
    case "RECEIVED":
      return { label: "Processing", tone: "wait" };
    default:
      return { label: p.status, tone: "muted" };
  }
}

/** What the merchant is still to receive: captured, not yet settled, not rejected. */
export function settlingTotal(
  payments: {
    status: string;
    currency?: string;
    capturedAmount?: { amountMinor: number };
    clearing?: { status: string };
  }[],
): number {
  return payments
    .filter((p) => p.status === "CAPTURED" && p.clearing?.status !== "REJECTED")
    .reduce((sum, p) => sum + (p.capturedAmount?.amountMinor ?? 0), 0);
}

/** What is left to refund of a payment, or 0 when it can't be refunded (ADR 0033). */
export function refundable(p: {
  status: string;
  capturedAmount?: { amountMinor: number };
  refundedAmount?: { amountMinor: number };
  disputedAmount?: { amountMinor: number };
  clearing?: { status: string };
}): number {
  if (p.status !== "CAPTURED" && p.status !== "SETTLED") return 0;
  if (p.clearing?.status === "REJECTED") return 0;
  // What open disputes hold can't be refunded too (payments.yaml 1.5.0).
  return Math.max(
    0,
    (p.capturedAmount?.amountMinor ?? 0) -
      (p.refundedAmount?.amountMinor ?? 0) -
      (p.disputedAmount?.amountMinor ?? 0),
  );
}

/** "5", "5.5" or "5.50" in major units to minor units; null when it isn't an amount. */
export function parseAmount(text: string): number | null {
  const match = /^(\d{1,9})(?:[.,](\d{1,2}))?$/.exec(text.trim());
  if (!match) return null;
  const cents = (match[2] ?? "").padEnd(2, "0");
  return Number(match[1]) * 100 + Number(cents);
}

/** A refund's state in the merchant's words. */
export function refundState(r: { status: string; failureReason?: string }): {
  label: string;
  tone: Tone;
  hint?: string;
} {
  switch (r.status) {
    case "PENDING":
      return { label: "Pending", tone: "wait", hint: "Goes with the next clearing" };
    case "SUCCEEDED":
      return { label: "Refunded", tone: "ok" };
    case "FAILED":
      return { label: "Failed", tone: "bad", hint: r.failureReason };
    default:
      return { label: r.status, tone: "muted" };
  }
}

/** A dispute's state in the merchant's words, and whether it waits on the merchant. */
export function disputeState(d: { status: string; outcome?: string }): {
  label: string;
  tone: Tone;
  yourMove: boolean;
} {
  switch (d.status) {
    case "OPEN":
      return { label: "Needs your answer", tone: "bad", yourMove: true };
    case "REPRESENTED":
      return { label: "Evidence sent", tone: "wait", yourMove: false };
    case "ARBITRATION":
      return { label: "Network deciding", tone: "wait", yourMove: false };
    case "CLOSED":
      return d.outcome === "WON"
        ? { label: "Won", tone: "ok", yourMove: false }
        : { label: "Lost", tone: "muted", yourMove: false };
    default:
      return { label: d.status, tone: "muted", yourMove: false };
  }
}

/** The cardholder's reason, in plain words. */
export const DISPUTE_REASONS: Record<string, string> = {
  FRAUD: "Didn't make the payment",
  NOT_RECEIVED: "Never received it",
  NOT_AS_DESCRIBED: "Not as described",
  DUPLICATE: "Charged twice",
  CANCELLED: "Cancelled, not refunded",
};
