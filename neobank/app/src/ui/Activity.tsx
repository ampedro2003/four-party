import type { CSSProperties } from "react";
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
