import { type FormEvent, useEffect, useState } from "react";
import { useNavigate } from "react-router";
import { useAttempt } from "../api/attempts";
import type { Account, FxQuote } from "../api/client";
import { messageFor } from "../api/messages";
import { useAccounts, useExchange, useFxQuote } from "../api/queries";
import { formatMoney, parseAmount } from "../money/money";
import { Button, Notice, Outcome, Screen, TopBar, ui } from "../ui/components";
import { MoneyInput } from "../ui/MoneyInput";
import { currencyName } from "./Currencies";

/** Seconds left on a quote, ticking; 0 once it has expired. */
export function useSecondsLeft(
  expiresAt: string | undefined,
  now: () => number = Date.now,
): number {
  const left = () =>
    expiresAt ? Math.max(0, Math.ceil((Date.parse(expiresAt) - now()) / 1000)) : 0;
  const [seconds, setSeconds] = useState(left);
  // biome-ignore lint/correctness/useExhaustiveDependencies: re-arm only when the quote changes
  useEffect(() => {
    setSeconds(left());
    if (!expiresAt) return;
    const timer = setInterval(() => setSeconds(left()), 250);
    return () => clearInterval(timer);
  }, [expiresAt]);
  return seconds;
}

/** "1.08312" or "0.00615763" → 6 significant digits, for display only; the server's string is the rate. */
export function showRate(rate: string): string {
  return Number(rate).toPrecision(6);
}

/**
 * Exchange between two of the user's accounts (N7): pick from and to, the amount to sell, get a price
 * that holds for 30 seconds, confirm. The exchange keeps one Idempotency-Key per quote (useAttempt), so
 * "Try again" after a lost answer can't exchange twice; an expired price is fetched anew, never reused.
 */
export function Exchange() {
  const navigate = useNavigate();
  const accounts = useAccounts().data?.data.filter((a) => a.status === "ACTIVE") ?? [];
  const [fromId, setFromId] = useState<string>();
  const [toId, setToId] = useState<string>();
  const from = accounts.find((a) => a.id === fromId) ?? accounts[0];
  const to =
    accounts.find((a) => a.id === toId && a.id !== from?.id) ??
    accounts.find((a) => a.id !== from?.id);
  const [text, setText] = useState("");
  const [error, setError] = useState<string>();
  const quote = useFxQuote();
  const exchange = useExchange();
  // The attempt keeps the whole quote: coming back after a lost answer shows that same quote, and
  // "Try again" resends it with the same key. No new price can be asked for until it resolves.
  const attempt = useAttempt<FxQuote>("fx-exchange");
  const locked = attempt.ambiguous;
  const shown: FxQuote | undefined = locked ? attempt.attempt?.body : quote.data;
  const secondsLeft = useSecondsLeft(shown?.expiresAt);
  const [done, setDone] = useState<FxQuote>();

  if (!from || !to) {
    return (
      <Screen label="Exchange">
        <TopBar title="Exchange" />
        <Notice>Open an account in another currency first.</Notice>
      </Screen>
    );
  }

  const price = (event?: FormEvent) => {
    event?.preventDefault();
    if (locked) return;
    const parsed = parseAmount(text, from.currency);
    if (!parsed.ok) return setError(parsed.reason);
    if (parsed.amountMinor > from.balance.amountMinor)
      return setError("That's more than you have.");
    setError(undefined);
    quote.mutate({
      fromAccountId: from.id,
      toAccountId: to.id,
      sellAmountMinor: parsed.amountMinor,
    });
  };

  const confirm = () => {
    if (!shown) return;
    const current = attempt.begin(shown);
    exchange.mutate(
      { quoteId: current.body.id, idempotencyKey: current.key },
      {
        onSuccess: () => {
          attempt.succeeded();
          setDone(current.body);
        },
        onError: (failure) => attempt.failed(current, failure),
      },
    );
  };

  if (done) {
    return (
      <Screen label="Exchanged">
        <div className={ui.grow} />
        <Outcome ok title={`${formatMoney(done.buy)} added`}>
          <p className={ui.lead}>
            {formatMoney(done.sell)} from your {currencyName(done.sell.currency)} account.
          </p>
        </Outcome>
        <div className={ui.footer}>
          <Button variant="primary" onClick={() => navigate("/currencies")}>
            Done
          </Button>
        </div>
      </Screen>
    );
  }

  const pick = (
    accountsToShow: Account[],
    value: string,
    onChange: (id: string) => void,
    label: string,
  ) => (
    <label className={ui.field}>
      <span className={ui.label}>{label}</span>
      <select
        className={ui.input}
        value={value}
        disabled={locked || quote.isPending}
        onChange={(event) => {
          onChange(event.target.value);
          quote.reset();
        }}
      >
        {accountsToShow.map((a) => (
          <option key={a.id} value={a.id}>
            {currencyName(a.currency)} · {formatMoney(a.balance)}
          </option>
        ))}
      </select>
    </label>
  );

  return (
    <Screen label="Exchange">
      <TopBar title="Exchange" />
      <form className={[ui.stack, ui.grow].join(" ")} onSubmit={price} noValidate>
        {pick(accounts, from.id, setFromId, "From")}
        {pick(
          accounts.filter((a) => a.id !== from.id),
          to.id,
          setToId,
          "To",
        )}
        <MoneyInput
          label="You sell"
          currency={from.currency}
          value={text}
          readOnly={locked}
          onChange={(value) => {
            setText(value);
            setError(undefined);
            quote.reset();
          }}
          available={from.balance}
          error={error}
        />
        {quote.isError && <Notice>{messageFor(quote.error)}</Notice>}
        {shown && (
          <section className={ui.summary} aria-label="Your price">
            <p className={ui.label}>You get</p>
            <p className={ui.title}>{formatMoney(shown.buy)}</p>
            <p className={ui.hint}>
              1 {shown.sell.currency} = {showRate(shown.rate)} {shown.buy.currency} · market{" "}
              {showRate(shown.midRate)}
            </p>
            <p className={ui.hint} aria-live="polite">
              {secondsLeft > 0 ? `This price holds for ${secondsLeft}s` : "This price has expired"}
            </p>
          </section>
        )}
        {locked ? (
          <Notice>
            We couldn't confirm whether this went through. Try again: it won't happen twice.
          </Notice>
        ) : (
          exchange.isError && <Notice>{messageFor(exchange.error)}</Notice>
        )}
        <div className={ui.footer}>
          {shown && (secondsLeft > 0 || locked) ? (
            <Button variant="primary" busy={exchange.isPending} onClick={confirm}>
              {exchange.isPending ? "Exchanging…" : locked ? "Try again" : "Exchange now"}
            </Button>
          ) : (
            <Button type="submit" variant="primary" busy={quote.isPending}>
              {quote.isPending ? "Getting a price…" : shown ? "Get a new price" : "Get a price"}
            </Button>
          )}
        </div>
      </form>
    </Screen>
  );
}
