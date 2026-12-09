import { type FormEvent, useState } from "react";
import { useNavigate, useParams } from "react-router";
import { useAttempt } from "../api/attempts";
import type { InvestmentOrder, InvestmentQuote } from "../api/client";
import { messageFor } from "../api/messages";
import {
  mainAccount,
  useAccounts,
  useAssets,
  useHoldings,
  useInvestmentOrder,
  useInvestmentQuote,
} from "../api/queries";
import { formatMoney, parseAmount } from "../money/money";
import { Button, Notice, Outcome, Screen, TopBar, ui } from "../ui/components";
import { MoneyInput } from "../ui/MoneyInput";
import { useSecondsLeft } from "./Exchange";
import { showPrice } from "./Invest";

type Side = "BUY" | "SELL";

/**
 * Buy or sell one asset (N8): an amount in euros (or "Sell all"), a price that holds for 30 seconds,
 * confirm. Like an exchange, the attempt keeps the whole quote: after a lost answer the screen shows
 * that quote and only "Try again" with the same key, never a new price.
 */
export function Trade() {
  const { code = "" } = useParams();
  const navigate = useNavigate();
  const asset = useAssets().data?.data.find((a) => a.code === code);
  const holding = useHoldings().data?.data.find((h) => h.asset === code);
  const account = mainAccount(useAccounts().data?.data);
  const [chosen, setSide] = useState<Side>("BUY");
  const [text, setText] = useState("");
  const [error, setError] = useState<string>();
  const quote = useInvestmentQuote();
  const order = useInvestmentOrder();
  const attempt = useAttempt<InvestmentQuote>(`trade:${code}`);
  const locked = attempt.ambiguous;
  const shown: InvestmentQuote | undefined = locked ? attempt.attempt?.body : quote.data;
  const secondsLeft = useSecondsLeft(shown?.expiresAt);
  // Locked on an attempt, the screen shows that attempt's side, whatever was picked before.
  const side: Side = locked && shown ? shown.side : chosen;
  const [done, setDone] = useState<InvestmentOrder>();

  const ask = (body: { amountMinor?: number; quantity?: string }) => {
    if (locked) return;
    setError(undefined);
    quote.mutate({ asset: code, side, ...body });
  };

  const price = (event: FormEvent) => {
    event.preventDefault();
    const parsed = parseAmount(text, "EUR");
    if (!parsed.ok) return setError(parsed.reason);
    if (side === "BUY" && account && parsed.amountMinor > account.balance.amountMinor) {
      return setError("That's more than your balance.");
    }
    ask({ amountMinor: parsed.amountMinor });
  };

  const confirm = () => {
    if (!shown) return;
    const current = attempt.begin(shown);
    order.mutate(
      { quoteId: current.body.id, idempotencyKey: current.key },
      {
        onSuccess: (placed) => {
          attempt.succeeded();
          setDone(placed);
        },
        onError: (failure) => attempt.failed(current, failure),
      },
    );
  };

  if (done) {
    return (
      <Screen label="Done">
        <div className={ui.grow} />
        <Outcome
          ok
          title={`${done.side === "BUY" ? "Bought" : "Sold"} ${done.quantity} ${done.asset}`}
        >
          <p className={ui.lead}>
            {done.side === "BUY" ? "Paid" : "Received"} {formatMoney(done.amount)}.
          </p>
        </Outcome>
        <div className={ui.footer}>
          <Button variant="primary" onClick={() => navigate("/invest")}>
            Done
          </Button>
        </div>
      </Screen>
    );
  }

  const switchTo = (next: Side) => {
    if (locked) return;
    setSide(next);
    setText("");
    setError(undefined);
    quote.reset();
  };

  return (
    <Screen label={asset?.name ?? code}>
      <TopBar title={asset?.name ?? code} />
      <p className={ui.lead}>
        {asset ? `${showPrice(asset.price)} per ${code}` : code}
        {holding ? ` · you hold ${holding.quantity} (${formatMoney(holding.value)})` : ""}
      </p>
      <div
        role="tablist"
        aria-label="Buy or sell"
        className={ui.stack}
        style={{ flexDirection: "row" }}
      >
        {(["BUY", "SELL"] as const).map((s) => (
          <Button
            key={s}
            role="tab"
            aria-selected={side === s}
            variant={side === s ? "primary" : "secondary"}
            disabled={(s === "SELL" && !holding) || locked}
            onClick={() => switchTo(s)}
          >
            {s === "BUY" ? "Buy" : "Sell"}
          </Button>
        ))}
      </div>
      <form className={[ui.stack, ui.grow].join(" ")} onSubmit={price} noValidate>
        <MoneyInput
          label={side === "BUY" ? "You pay" : "You get"}
          value={text}
          readOnly={locked}
          onChange={(value) => {
            setText(value);
            setError(undefined);
            quote.reset();
          }}
          // Selling, the market value isn't what a sale gets (the spread): "Sell all" is the way to
          // sell everything, so no "available" figure invites typing it in.
          available={side === "BUY" ? account?.balance : undefined}
          error={error}
        />
        {side === "SELL" && holding && !locked && (
          <Button variant="ghost" onClick={() => ask({ quantity: holding.quantity })}>
            Sell all {holding.quantity} {code}
          </Button>
        )}
        {quote.isError && <Notice>{messageFor(quote.error)}</Notice>}
        {shown && (
          <section className={ui.summary} aria-label="Your price">
            <p className={ui.label}>{shown.side === "BUY" ? "You buy" : "You sell"}</p>
            <p className={ui.title}>
              {shown.quantity} {shown.asset}
            </p>
            <p className={ui.hint}>
              for {formatMoney(shown.amount)} · {showPrice(shown.price)} each · market{" "}
              {showPrice(shown.midPrice)}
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
          order.isError && <Notice>{messageFor(order.error)}</Notice>
        )}
        <div className={ui.footer}>
          {shown && (secondsLeft > 0 || locked) ? (
            <Button variant="primary" busy={order.isPending} onClick={confirm}>
              {order.isPending
                ? "Placing…"
                : locked
                  ? "Try again"
                  : shown.side === "BUY"
                    ? "Buy now"
                    : "Sell now"}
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
