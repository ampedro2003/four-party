import { type FormEvent, useState } from "react";
import { useNavigate } from "react-router";
import { useAttempt } from "../api/attempts";
import type { Account, UserLookup } from "../api/client";
import { messageFor, messageForCode } from "../api/messages";
import { useLookUpUser, useTransfer } from "../api/queries";
import { formatMoney, type Money, parseAmount } from "../money/money";
import { Amount } from "../ui/Amount";
import { Button, Field, Notice, Outcome, Screen, TopBar, ui } from "../ui/components";
import { MoneyInput } from "../ui/MoneyInput";

const MAX_MINOR = 1_000_000;

type Body = { toUserId: string; amount: Money; note: string };

/**
 * Send money to another Cais user: who (by email), how much and a note, confirm, done.
 *
 * The transfer moves money at once (N2 design), so there is no progress step. Idempotency follows
 * useAttempt: once the outcome is unknown, the recipient, amount and note are locked and the only action
 * is "Try again" with the same key.
 */
export function SendMoney({ account }: { account: Account }) {
  const navigate = useNavigate();
  const [step, setStep] = useState<"who" | "amount" | "confirm">("who");
  const [email, setEmail] = useState("");
  const [recipient, setRecipient] = useState<UserLookup>();
  const [text, setText] = useState("");
  const [note, setNote] = useState("");
  const [error, setError] = useState<string>();
  const lookUp = useLookUpUser();
  const transfer = useTransfer(account.id);
  const attempt = useAttempt<Body>(`transfer:${account.id}`);
  const locked = attempt.ambiguous;

  // Resume an attempt whose outcome we never learned: straight to its confirmation, inputs locked.
  const pending = attempt.ambiguous ? attempt.attempt?.body : undefined;
  const shownRecipient = pending
    ? { id: pending.toUserId, name: recipient?.name ?? "them" }
    : recipient;
  const parsed = parseAmount(text, account.currency);

  const findRecipient = (event: FormEvent) => {
    event.preventDefault();
    if (!email.includes("@")) return setError("Enter their email address.");
    setError(undefined);
    lookUp.mutate(email.trim(), {
      onSuccess: (found) => {
        setRecipient(found);
        setStep("amount");
      },
      onError: (failure) => setError(messageFor(failure)),
    });
  };

  const review = (event: FormEvent) => {
    event.preventDefault();
    if (!parsed.ok) return setError(parsed.reason);
    if (parsed.amountMinor < 1 || parsed.amountMinor > MAX_MINOR) {
      return setError(messageForCode("AMOUNT_OUT_OF_RANGE"));
    }
    if (parsed.amountMinor > account.balance.amountMinor) {
      return setError("That's more than your balance.");
    }
    setError(undefined);
    setStep("confirm");
  };

  const send = () => {
    const body: Body = pending ?? {
      toUserId: recipient?.id ?? "",
      amount: { amountMinor: parsed.ok ? parsed.amountMinor : 0, currency: account.currency },
      note: note.trim(),
    };
    const current = attempt.begin(body);
    transfer.mutate(
      { ...current.body, idempotencyKey: current.key },
      {
        onSuccess: () => attempt.succeeded(),
        onError: (failure) => attempt.failed(current, failure),
      },
    );
  };

  if (transfer.isSuccess) {
    return (
      <Screen label="Sent">
        <div className={ui.grow} />
        <Outcome
          ok
          title={
            <>
              <Amount money={transfer.data.amount} /> sent
            </>
          }
        >
          <p className={ui.lead}>{transfer.data.counterparty?.name ?? "They"} has it now.</p>
        </Outcome>
        <div className={ui.footer}>
          <Button variant="primary" onClick={() => navigate("/")}>
            Done
          </Button>
        </div>
      </Screen>
    );
  }

  const current = pending ? "confirm" : step;
  const back = () => {
    if (locked) return navigate("/");
    if (current === "confirm") return setStep("amount");
    if (current === "amount") return setStep("who");
    navigate(-1);
  };

  return (
    <Screen label="Send money">
      <TopBar title="Send money" onBack={back} />

      {current === "who" && (
        <form className={[ui.stack, ui.grow].join(" ")} onSubmit={findRecipient} noValidate>
          <p className={ui.lead}>Who are you sending to? Use the email they signed up with.</p>
          <Field
            label="Their email"
            type="email"
            autoComplete="off"
            value={email}
            onChange={(event) => {
              setEmail(event.target.value);
              setError(undefined);
            }}
            error={error}
          />
          <div className={ui.footer}>
            <Button type="submit" variant="primary" busy={lookUp.isPending}>
              {lookUp.isPending ? "Looking…" : "Continue"}
            </Button>
          </div>
        </form>
      )}

      {current === "amount" && recipient && (
        <form className={[ui.stack, ui.grow].join(" ")} onSubmit={review} noValidate>
          <p className={ui.lead}>To {recipient.name}</p>
          <MoneyInput
            value={text}
            onChange={(value) => {
              setText(value);
              setError(undefined);
            }}
            available={account.balance}
            error={error}
          />
          <Field
            label="Note (optional)"
            maxLength={140}
            value={note}
            onChange={(event) => setNote(event.target.value)}
            hint="They'll see it too."
          />
          <div className={ui.footer}>
            <Button type="submit" variant="primary">
              Review
            </Button>
          </div>
        </form>
      )}

      {current === "confirm" && shownRecipient && (
        <div className={ui.stack}>
          <div className={ui.summary}>
            <p className={ui.label}>You're sending</p>
            <p className={ui.title}>
              {formatMoney(
                pending?.amount ?? {
                  amountMinor: parsed.ok ? parsed.amountMinor : 0,
                  currency: account.currency,
                },
              )}
            </p>
            <p className={ui.lead}>to {shownRecipient.name}</p>
            {(pending?.note ?? note.trim()) && (
              <p className={ui.hint}>"{pending?.note ?? note.trim()}"</p>
            )}
          </div>
          {locked ? (
            <Notice>
              We couldn't confirm whether this went through. Try again: it won't be sent twice.
            </Notice>
          ) : (
            transfer.isError && <Notice>{messageFor(transfer.error)}</Notice>
          )}
          <div className={ui.footer}>
            <Button variant="primary" busy={transfer.isPending} onClick={send}>
              {transfer.isPending ? "Sending…" : locked ? "Try again" : "Send now"}
            </Button>
          </div>
        </div>
      )}
    </Screen>
  );
}
