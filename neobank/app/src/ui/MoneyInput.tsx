import { useId } from "react";
import { decimalsOf, formatMoney, type Money } from "../money/money";
import s from "./ui.module.css";

const SYMBOLS: Record<string, string> = { EUR: "€", USD: "$", GBP: "£", JPY: "¥" };

/**
 * The big amount field of every money screen. It takes text (parsed by the caller with parseAmount, so
 * nothing is ever a float) and shows what is available underneath.
 */
export function MoneyInput({
  value,
  onChange,
  available,
  error,
  readOnly,
  label = "Amount",
  currency = "EUR",
}: {
  value: string;
  onChange: (text: string) => void;
  available?: Money;
  error?: string;
  readOnly?: boolean;
  label?: string;
  currency?: string;
}) {
  const id = useId();
  return (
    <div className={s.field} style={{ alignItems: "center" }}>
      <label htmlFor={id} className={s.label}>
        {label}
      </label>
      <span className={s.bigAmount}>
        <span aria-hidden="true">{SYMBOLS[currency] ?? currency}</span>
        <input
          id={id}
          className={s.bigInput}
          inputMode="decimal"
          placeholder={decimalsOf(currency) === 0 ? "0" : "0.00"}
          autoComplete="off"
          value={value}
          readOnly={readOnly}
          aria-invalid={error ? true : undefined}
          aria-describedby={`${id}-message`}
          onChange={(event) => onChange(event.target.value)}
        />
      </span>
      <p
        id={`${id}-message`}
        className={error ? s.fieldError : s.hint}
        role={error ? "alert" : undefined}
      >
        {error ?? (available ? `${formatMoney(available)} available` : "")}
      </p>
    </div>
  );
}
