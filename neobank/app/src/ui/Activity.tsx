import type { CSSProperties } from "react";
import { Link } from "react-router";
import type { Transaction } from "../api/client";
import { Amount } from "./Amount";
import { Icon } from "./components";
import s from "./ui.module.css";

/** "Today", "Yesterday", or "Mon 30 Nov": how people think about recent activity. */
export function dayLabel(iso: string, now = new Date()): string {
  const date = new Date(iso);
  const startOf = (d: Date) => new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
  const days = Math.round((startOf(now) - startOf(date)) / 86_400_000);
  if (days === 0) return "Today";
  if (days === 1) return "Yesterday";
  return new Intl.DateTimeFormat("en-GB", {
    weekday: "short",
    day: "numeric",
    month: "short",
    year: date.getFullYear() === now.getFullYear() ? undefined : "numeric",
  }).format(date);
}

export function groupByDay(transactions: Transaction[], now = new Date()) {
  const groups: { label: string; items: Transaction[] }[] = [];
  for (const transaction of transactions) {
    const label = dayLabel(transaction.createdAt, now);
    const last = groups.at(-1);
    if (last?.label === label) last.items.push(transaction);
    else groups.push({ label, items: [transaction] });
  }
  return groups;
}

/** What the row's operation is still doing, when that matters: "Processing", "Returned", "Failed". */
export function statusOf(
  transaction: Transaction,
): { kind: "pending" | "failed"; text: string } | undefined {
  // A card payment is held until the merchant's bank collects it (N4); once collected (COMPLETED, N5)
  // it needs no badge. A released one gave the money back, which its own CARD_PAYMENT_REVERSAL row shows.
  if (transaction.type === "CARD_PAYMENT") {
    if (transaction.cardPayment?.status === "PENDING") return { kind: "pending", text: "Pending" };
    if (transaction.cardPayment?.status === "RELEASED") return { kind: "failed", text: "Released" };
  }
  const status = transaction.operation?.status;
  if (status === "PENDING" || status === "SUBMITTED")
    return { kind: "pending", text: "Processing" };
  // The money of a failed or returned withdrawal is back: its own REVERSAL / RETURN row shows that.
  if (status === "RETURNED") return { kind: "failed", text: "Returned" };
  if (status === "FAILED") return { kind: "failed", text: "Failed" };
  return undefined;
}

function iconFor(transaction: Transaction) {
  switch (transaction.type) {
    case "TRANSFER":
      return transaction.direction === "CREDIT" ? "arrowIn" : "send";
    case "WITHDRAWAL":
      return "arrowOut";
    case "INCOMING_TRANSFER":
    case "WITHDRAWAL_RETURN":
    case "REVERSAL":
      return "bank";
    case "CARD_TOP_UP":
    case "CARD_PAYMENT":
    case "CARD_CLEARING":
      return "card";
    case "CARD_PAYMENT_REVERSAL":
    case "CARD_REFUND":
      return "arrowIn";
    default:
      return transaction.direction === "CREDIT" ? "arrowIn" : "card";
  }
}

/** Where a dispute stands, from the customer's side, for a chip on the payment and the dispute. */
export function disputeLabel(
  status: string,
  outcome?: string,
): { kind: "pending" | "failed" | "done"; text: string } {
  switch (status) {
    case "SUBMITTING":
      return { kind: "pending", text: "Dispute sent" };
    case "REJECTED":
      return { kind: "failed", text: "Dispute refused" };
    case "OPEN":
      return { kind: "pending", text: "Disputed" };
    case "REPRESENTED":
      return { kind: "pending", text: "Your answer needed" };
    case "ARBITRATION":
      return { kind: "pending", text: "Network deciding" };
    case "CLOSED":
      return outcome === "WON"
        ? { kind: "done", text: "Dispute won" }
        : { kind: "failed", text: "Dispute lost" };
    default:
      return { kind: "pending", text: "Disputed" };
  }
}

const CHIP = { pending: s.chipPending, failed: s.chipFailed, done: s.chipDone };

export function DisputeChip({ status, outcome }: { status: string; outcome?: string }) {
  const label = disputeLabel(status, outcome);
  return <span className={[s.chip, CHIP[label.kind]].join(" ")}>{label.text}</span>;
}

/**
 * A completed card payment with no live dispute can be disputed (N6): the row offers it. A payment
 * whose dispute was refused shows no dispute, so it can be tried again.
 */
export function canDispute(transaction: Transaction): boolean {
  return (
    (transaction.type === "CARD_PAYMENT" || transaction.type === "CARD_CLEARING") &&
    transaction.cardPayment?.status === "COMPLETED" &&
    transaction.cardPayment.dispute === undefined
  );
}

const time = new Intl.DateTimeFormat("en-GB", { hour: "2-digit", minute: "2-digit" });

export function ActivityList({ transactions }: { transactions: Transaction[] }) {
  return (
    <div className={s.stack}>
      {groupByDay(transactions).map((group) => (
        <section key={group.label} aria-label={group.label} className={s.stack}>
          <h3 className={s.label}>{group.label}</h3>
          <ul className={s.card} style={{ listStyle: "none", margin: 0 }}>
            {group.items.map((transaction, index) => {
              const status = statusOf(transaction);
              return (
                <li
                  key={transaction.id}
                  className={[s.row, status?.kind === "failed" ? s.muted : ""].join(" ")}
                  style={{ "--i": index } as CSSProperties}
                >
                  <span className={s.rowIcon}>
                    <Icon name={iconFor(transaction)} size={18} />
                  </span>
                  <span className={s.rowMain}>
                    <span>{transaction.description}</span>
                    <span className={s.rowSub}>
                      {time.format(new Date(transaction.createdAt))}
                      {transaction.note ? ` · ${transaction.note}` : ""}
                      {transaction.cardPayment ? ` · Card ••${transaction.cardPayment.last4}` : ""}
                    </span>
                    {status && (
                      <span
                        className={[
                          s.chip,
                          status.kind === "pending" ? s.chipPending : s.chipFailed,
                        ].join(" ")}
                      >
                        {status.text}
                      </span>
                    )}
                    {transaction.cardPayment?.dispute && (
                      <Link to={`/disputes/${transaction.cardPayment.dispute.id}`}>
                        <DisputeChip status={transaction.cardPayment.dispute.status} />
                      </Link>
                    )}
                    {canDispute(transaction) && (
                      <Link
                        to={`/disputes/new/${transaction.id}`}
                        state={{ description: transaction.description, amount: transaction.amount }}
                        className={s.hint}
                      >
                        Dispute
                      </Link>
                    )}
                  </span>
                  <Amount
                    money={transaction.amount}
                    signed={transaction.direction === "CREDIT" ? "in" : "out"}
                  />
                </li>
              );
            })}
          </ul>
        </section>
      ))}
    </div>
  );
}
