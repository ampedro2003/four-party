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
