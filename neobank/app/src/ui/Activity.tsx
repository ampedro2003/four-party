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

const time = new Intl.DateTimeFormat("en-GB", { hour: "2-digit", minute: "2-digit" });

export function ActivityList({ transactions }: { transactions: Transaction[] }) {
  return (
    <div className={s.stack}>
      {groupByDay(transactions).map((group) => (
        <section key={group.label} aria-label={group.label} className={s.stack}>
          <h3 className={s.label}>{group.label}</h3>
          <ul className={s.card} style={{ listStyle: "none", margin: 0 }}>
            {group.items.map((transaction) => (
              <li key={transaction.id} className={s.row}>
                <span className={s.rowIcon}>
                  <Icon name={transaction.direction === "CREDIT" ? "arrowIn" : "card"} size={18} />
                </span>
                <span className={s.rowMain}>
                  <span>{transaction.description}</span>
                  <span className={s.rowSub}>{time.format(new Date(transaction.createdAt))}</span>
                </span>
                <Amount
                  money={transaction.amount}
                  signed={transaction.direction === "CREDIT" ? "in" : "out"}
                />
              </li>
            ))}
          </ul>
        </section>
      ))}
    </div>
  );
}
