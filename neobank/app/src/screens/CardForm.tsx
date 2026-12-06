import { type FormEvent, useState } from "react";
import { useAttempt } from "../api/attempts";
import type { FundingCard } from "../api/client";
import { messageFor } from "../api/messages";
import { type CardInput, useLinkCard } from "../api/queries";
import { Button, Field, Notice, ui } from "../ui/components";

/**
 * Add a debit card. The number and security code go to our API once, which hands them to the card
 * provider and keeps only a token (ADR 0016). This form never stores them: they live in component state
 * until the screen closes. Spaces in the number are fine; expiry is MM/YY.
 */
export function CardForm({ onAdded }: { onAdded: (card: FundingCard) => void }) {
  const [number, setNumber] = useState("");
  const [expiry, setExpiry] = useState("");
  const [cvv, setCvv] = useState("");
  const [error, setError] = useState<string>();
  const link = useLinkCard();
  // Not shared across screens: the card details aren't kept anywhere, so a lost answer is retried here.
  const attempt = useAttempt<CardInput>("link-card");

  const submit = (event: FormEvent) => {
    event.preventDefault();
    const digits = number.replace(/\s/g, "");
    const match = /^(\d{1,2})\s*\/\s*(\d{2})$/.exec(expiry.trim());
    if (!/^\d{13,19}$/.test(digits))
      return setError("Enter the long number on the front of the card.");
    if (!match) return setError("Enter the expiry as MM/YY.");
    if (!/^\d{3,4}$/.test(cvv)) return setError("The security code is 3 or 4 digits.");
    setError(undefined);
    const card: CardInput = {
      number: digits,
      expMonth: Number(match[1]),
      expYear: 2000 + Number(match[2]),
      cvv,
    };
    const current = attempt.begin(card);
    link.mutate(
      { card, idempotencyKey: current.key },
      {
        onSuccess: (added) => {
          attempt.clear();
          onAdded(added);
        },
        onError: (failure) => attempt.failed(current, failure),
      },
    );
  };

  return (
    <form className={ui.stack} onSubmit={submit} noValidate>
      <Field
        label="Card number"
        inputMode="numeric"
        autoComplete="cc-number"
        placeholder="4242 4242 4242 4242"
        value={number}
        onChange={(event) => setNumber(event.target.value)}
      />
      <div style={{ display: "grid", gridTemplateColumns: "1fr 1fr", gap: "var(--space-3)" }}>
        <Field
          label="Expiry"
          inputMode="numeric"
          autoComplete="cc-exp"
          placeholder="MM/YY"
          value={expiry}
          onChange={(event) => setExpiry(event.target.value)}
        />
        <Field
          label="Security code"
          inputMode="numeric"
          autoComplete="cc-csc"
          placeholder="123"
          value={cvv}
          onChange={(event) => setCvv(event.target.value)}
        />
      </div>
      {(error || link.isError) && <Notice>{error ?? messageFor(link.error)}</Notice>}
      <p className={ui.hint}>
        Sandbox cards: 4242 4242 4242 4242 works; ending 0002 is declined, 9995 has no funds, 0341
        can't be added.
      </p>
      <Button type="submit" variant="primary" busy={link.isPending}>
        {link.isPending ? "Adding card…" : "Add card"}
      </Button>
    </form>
  );
}
