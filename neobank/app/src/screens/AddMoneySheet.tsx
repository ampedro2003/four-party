import { type FormEvent, useEffect, useState } from "react";
import { isAmbiguous, newIdempotencyKey } from "../api/client";
import { messageFor } from "../api/messages";
import { useTopUp } from "../api/queries";
import { formatMoney, parseAmount, toInputText } from "../money/money";
import { Amount } from "../ui/Amount";
import { Button, Field, Icon, Notice, Sheet, ui } from "../ui/components";
import a from "./addMoney.module.css";

/** Top-up limits, the same as the API's (design doc, API). Checked here for a fast answer. */
const MIN_MINOR = 1;
const MAX_MINOR = 1_000_000;
const PRESETS = [1000, 5000, 10000];

/** One user attempt at a top-up: the key and exactly what was sent with it. */
type Attempt = { key: string; amountMinor: number };

/**
 * Attempts whose outcome we couldn't learn (the answer was lost), per account. Kept outside the
 * component so closing and reopening the sheet resumes the attempt instead of starting a new one with
 * a new key, which could add the money twice. In memory only: after a reload the balance is fetched
 * fresh from the server anyway.
 */
const unresolved = new Map<string, Attempt>();

/**
 * Add money: pick or type an amount, confirm with one button that states the amount, see a tick.
 *
 * Idempotency (ADR 0013, conventions §6-7):
 * - One key per attempt. Changing the amount starts a new attempt (new key), so a key never travels
 *   with two different bodies.
 * - A definite refusal (a 4xx) means nothing happened: the user may fix the amount and try again.
 * - An unknown outcome (network failure, 5xx) means the money may have arrived. The amount is locked
 *   and the only action is "Try again", which resends the SAME request with the SAME key: the server
 *   either adds it once or replays the earlier success. The attempt survives closing the sheet.
 */
export function AddMoneySheet({
  open,
  onOpenChange,
  accountId,
  currency,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  accountId: string;
  currency: string;
}) {
  const [attempt, setAttempt] = useState<Attempt | undefined>();
  const [text, setText] = useState("");
  const [error, setError] = useState<string>();
  const topUp = useTopUp(accountId);
  const { reset } = topUp;

  useEffect(() => {
    if (!open) return;
    reset();
    setError(undefined);
    const pending = unresolved.get(accountId);
    setAttempt(pending);
    setText(pending ? toInputText(pending.amountMinor, currency) : "");
  }, [open, reset, accountId, currency]);

  const ambiguous = attempt !== undefined && unresolved.get(accountId) === attempt;
  const parsed = parseAmount(text, currency);
  const amountMinor = parsed.ok ? parsed.amountMinor : undefined;

  const send = (toSend: Attempt) => {
    setAttempt(toSend);
    topUp.mutate(
      { amount: { amountMinor: toSend.amountMinor, currency }, idempotencyKey: toSend.key },
      {
        onSuccess: () => unresolved.delete(accountId),
        onError: (failure) => {
          if (isAmbiguous(failure)) unresolved.set(accountId, toSend);
          else unresolved.delete(accountId); // a definite answer: nothing is pending any more
        },
      },
    );
  };

  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (ambiguous && attempt) return send(attempt); // same key, same amount: replay-safe
    if (!parsed.ok) return setError(parsed.reason);
    if (parsed.amountMinor < MIN_MINOR || parsed.amountMinor > MAX_MINOR) {
      return setError(
        `You can add between ${formatMoney({ amountMinor: MIN_MINOR, currency })} and ${formatMoney({ amountMinor: MAX_MINOR, currency })} at a time.`,
      );
    }
    setError(undefined);
    // Reuse the key only for exactly the same amount; anything else is a new attempt.
    const sameAsBefore = attempt?.amountMinor === parsed.amountMinor;
    send(
      sameAsBefore && attempt
        ? attempt
        : { key: newIdempotencyKey(), amountMinor: parsed.amountMinor },
    );
  };

  const change = (newText: string) => {
    setText(newText);
    setError(undefined);
  };

  return (
    <Sheet open={open} onOpenChange={onOpenChange} title="Add money">
      {topUp.isSuccess ? (
        <div className={a.done} aria-live="polite">
          <span className={a.tick}>
            <Icon name="check" size={32} />
          </span>
          <p className={ui.title}>
            <Amount money={topUp.data.amount} /> added
          </p>
          <p className={ui.lead}>It's in your main account.</p>
          <Button variant="primary" onClick={() => onOpenChange(false)}>
            Done
          </Button>
        </div>
      ) : (
        <form className={ui.stack} onSubmit={submit} noValidate>
          <fieldset className={a.presets} disabled={ambiguous}>
            <legend className="sr-only">Quick amounts</legend>
            {PRESETS.map((preset) => (
              <button
                key={preset}
                type="button"
                className={[a.chip, amountMinor === preset ? a.chipOn : ""].join(" ")}
                aria-pressed={amountMinor === preset}
                onClick={() => change(toInputText(preset, currency))}
              >
                {formatMoney({ amountMinor: preset, currency }).replace(/[.,]00$/, "")}
              </button>
            ))}
          </fieldset>
          <Field
            label="Amount"
            inputMode="decimal"
            placeholder="25.00"
            value={text}
            readOnly={ambiguous}
            onChange={(event) => change(event.target.value)}
            error={error}
            hint={
              ambiguous
                ? "Locked until we know what happened to this top-up"
                : "Mocked top-up: no card is charged"
            }
          />
          {ambiguous && attempt ? (
            <Notice>
              We couldn't confirm whether{" "}
              {formatMoney({ amountMinor: attempt.amountMinor, currency })} was added. Try again: it
              won't be added twice.
            </Notice>
          ) : (
            topUp.isError && <Notice>{messageFor(topUp.error)}</Notice>
          )}
          <Button type="submit" variant="primary" busy={topUp.isPending}>
            {topUp.isPending
              ? "Adding…"
              : ambiguous
                ? "Try again"
                : amountMinor
                  ? `Add ${formatMoney({ amountMinor, currency })}`
                  : "Add money"}
          </Button>
        </form>
      )}
    </Sheet>
  );
}
