import { type FormEvent, useState } from "react";
import { useNavigate } from "react-router";
import { useAttempt } from "../api/attempts";
import type { Account, FundingCard } from "../api/client";
import { messageFor, messageForCode } from "../api/messages";
import { useCardTopUp, useFundingCards } from "../api/queries";
import { formatMoney, type Money, parseAmount, toInputText } from "../money/money";
import { Button, Icon, Notice, Screen, Skeleton, TopBar, ui } from "../ui/components";
import { MoneyInput } from "../ui/MoneyInput";
import { OperationProgress } from "../ui/OperationProgress";
import { CardForm } from "./CardForm";

const MAX_MINOR = 1_000_000;
const PRESETS = [1000, 5000, 10000];

type Body = { fundingCardId: string; amount: Money };

export function cardLabel(card: Pick<FundingCard, "brand" | "last4">): string {
  return `${card.brand === "VISA" ? "Visa" : "Mastercard"} ••${card.last4}`;
}

/**
 * Add money: from a linked card (choose one or add one, then an amount; the card is charged and the
 * screen follows the operation until the money lands), or by bank transfer to your own IBAN.
 */
export function AddMoney({ account }: { account: Account }) {
  const navigate = useNavigate();
  const cards = useFundingCards();
  const attempt = useAttempt<Body>(`card-top-up:${account.id}`);
  // An attempt whose outcome we never learned reopens on its (locked) amount step.
  const [step, setStep] = useState<"choose" | "new-card" | "amount" | "iban">(
    attempt.ambiguous ? "amount" : "choose",
  );
  const [chosen, setCard] = useState<FundingCard>();
  const [text, setText] = useState("");
  const [error, setError] = useState<string>();
  const topUp = useCardTopUp(account.id);
  const card =
    chosen ?? cards.data?.data.find((linked) => linked.id === attempt.attempt?.body.fundingCardId);
  const parsed = parseAmount(text, account.currency);
  const amountMinor = parsed.ok ? parsed.amountMinor : undefined;

  if (topUp.isSuccess) {
    return (
      <Screen label="Adding money">
        <TopBar title="Add money" back={false} />
        <div className={ui.grow} />
        <OperationProgress
          operationId={topUp.data.id}
          accountId={account.id}
          doneTitle="added"
          pendingText="Charging your card. This takes a few seconds."
          onDone={() => navigate("/")}
        />
        <div className={ui.grow} />
      </Screen>
    );
  }

  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (!card) return;
    if (!attempt.ambiguous) {
      if (!parsed.ok) return setError(parsed.reason);
      if (parsed.amountMinor < 1 || parsed.amountMinor > MAX_MINOR) {
        return setError(messageForCode("AMOUNT_OUT_OF_RANGE"));
      }
    }
    setError(undefined);
    const current =
      attempt.ambiguous && attempt.attempt
        ? attempt.attempt
        : attempt.begin({
            fundingCardId: card.id,
            amount: { amountMinor: amountMinor ?? 0, currency: account.currency },
          });
    topUp.mutate(
      { ...current.body, idempotencyKey: current.key },
      {
        onSuccess: () => attempt.succeeded(),
        onError: (failure) => attempt.failed(current, failure),
      },
    );
  };

  const back = () => {
    if (step === "choose") return navigate(-1);
    setError(undefined);
    setStep("choose");
  };

  return (
    <Screen label="Add money">
      <TopBar title="Add money" onBack={back} />

      {step === "choose" && (
        <div className={ui.stack}>
          <p className={ui.label}>From a card</p>
          {!cards.data ? (
            <Skeleton width="100%" height="64px" />
          ) : (
            cards.data.data.map((linked, index) => (
              <button
                key={linked.id}
                type="button"
                className={ui.choice}
                style={{ "--i": index } as React.CSSProperties}
                onClick={() => {
                  setCard(linked);
                  setStep("amount");
                }}
              >
                <span className={ui.rowIcon}>
                  <Icon name="card" size={18} />
                </span>
                <span className={ui.rowMain}>
                  <span>{cardLabel(linked)}</span>
                  <span className={ui.rowSub}>
                    Expires {String(linked.expMonth).padStart(2, "0")}/
                    {String(linked.expYear).slice(-2)}
                  </span>
                </span>
                <Icon name="chevron" size={18} />
              </button>
            ))
          )}
          <button type="button" className={ui.choice} onClick={() => setStep("new-card")}>
            <span className={ui.rowIcon}>
              <Icon name="plus" size={18} />
            </span>
            <span className={ui.rowMain}>Add a debit card</span>
          </button>
          <p className={ui.label}>Or</p>
          <button type="button" className={ui.choice} onClick={() => setStep("iban")}>
            <span className={ui.rowIcon}>
              <Icon name="bank" size={18} />
            </span>
            <span className={ui.rowMain}>
              <span>Bank transfer</span>
              <span className={ui.rowSub}>Send money to your Cais IBAN from any bank</span>
            </span>
            <Icon name="chevron" size={18} />
          </button>
        </div>
      )}

      {step === "new-card" && (
        <CardForm
          onAdded={(added) => {
            setCard(added);
            setStep("amount");
          }}
        />
      )}

      {step === "iban" && (
        <div className={ui.stack}>
          <p className={ui.lead}>
            Send money from any bank to your own IBAN. It shows up here as soon as it arrives.
          </p>
          <ul className={ui.card} style={{ listStyle: "none", margin: 0 }}>
            <li className={ui.row}>
              <span className={ui.rowMain}>
                <span className={ui.rowSub}>IBAN</span>
                <span className={ui.detailValue}>{account.iban}</span>
              </span>
              <Button
                variant="ghost"
                full={false}
                aria-label="Copy IBAN"
                onClick={() => navigator.clipboard?.writeText(account.iban ?? "")}
              >
                <Icon name="copy" size={18} />
              </Button>
            </li>
          </ul>
        </div>
      )}

      {step === "amount" && card && (
        <form className={[ui.stack, ui.grow].join(" ")} onSubmit={submit} noValidate>
          <p className={ui.lead}>From {cardLabel(card)}</p>
          <MoneyInput
            value={
              attempt.ambiguous && attempt.attempt
                ? toInputText(attempt.attempt.body.amount.amountMinor, account.currency)
                : text
            }
            readOnly={attempt.ambiguous}
            onChange={(value) => {
              setText(value);
              setError(undefined);
            }}
            error={error}
          />
          <fieldset className={ui.presets} disabled={attempt.ambiguous}>
            <legend className="sr-only">Quick amounts</legend>
            {PRESETS.map((preset) => (
              <button
                key={preset}
                type="button"
                className={ui.chipButton}
                aria-pressed={amountMinor === preset}
                onClick={() => setText(toInputText(preset, account.currency))}
              >
                {formatMoney({ amountMinor: preset, currency: account.currency }).replace(
                  /[.,]00$/,
                  "",
                )}
              </button>
            ))}
          </fieldset>
          {attempt.ambiguous ? (
            <Notice>
              We couldn't confirm whether your card was charged. Try again: it won't be charged
              twice.
            </Notice>
          ) : (
            topUp.isError && <Notice>{messageFor(topUp.error)}</Notice>
          )}
          <div className={ui.footer}>
            <Button type="submit" variant="primary" busy={topUp.isPending}>
              {topUp.isPending
                ? "Adding…"
                : attempt.ambiguous
                  ? "Try again"
                  : amountMinor
                    ? `Add ${formatMoney({ amountMinor, currency: account.currency })}`
                    : "Add money"}
            </Button>
          </div>
        </form>
      )}
    </Screen>
  );
}
