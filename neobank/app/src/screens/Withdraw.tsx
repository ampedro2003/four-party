import { type FormEvent, useState } from "react";
import { useNavigate } from "react-router";
import { useAttempt } from "../api/attempts";
import type { Account, BankAccount, User } from "../api/client";
import { messageFor, messageForCode } from "../api/messages";
import { useBankAccounts, useWithdraw } from "../api/queries";
import { formatMoney, type Money, parseAmount, toInputText } from "../money/money";
import { Button, Icon, Notice, Screen, Skeleton, TopBar, ui } from "../ui/components";
import { MoneyInput } from "../ui/MoneyInput";
import { OperationProgress } from "../ui/OperationProgress";
import { BankAccountForm } from "./BankAccountForm";

const MAX_MINOR = 1_000_000;

type Body = { bankAccountId: string; amount: Money };

export function ibanLabel(account: Pick<BankAccount, "holderName" | "iban">): string {
  return `${account.holderName} ••${account.iban.slice(-4)}`;
}

/**
 * Withdraw to one of your accounts at another bank. The money leaves the balance at once; the screen then
 * follows the operation (SUBMITTED, then COMPLETED, or FAILED with the money back).
 */
export function Withdraw({ account, user }: { account: Account; user: User }) {
  const navigate = useNavigate();
  const bankAccounts = useBankAccounts();
  const attempt = useAttempt<Body>(`withdraw:${account.id}`);
  // An attempt whose outcome we never learned reopens on its (locked) amount step.
  const [step, setStep] = useState<"choose" | "new" | "amount">(
    attempt.ambiguous ? "amount" : "choose",
  );
  const [chosen, setDestination] = useState<BankAccount>();
  const [text, setText] = useState("");
  const [error, setError] = useState<string>();
  const withdraw = useWithdraw(account.id);
  const destination =
    chosen ??
    bankAccounts.data?.data.find((linked) => linked.id === attempt.attempt?.body.bankAccountId);
  const parsed = parseAmount(text, account.currency);

  if (withdraw.isSuccess) {
    return (
      <Screen label="Withdrawing">
        <TopBar title="Withdraw" back={false} />
        <div className={ui.grow} />
        <OperationProgress
          operationId={withdraw.data.id}
          accountId={account.id}
          doneTitle="arrived at your bank"
          pendingText="On its way to your bank. You can leave this screen."
          onDone={() => navigate("/")}
        />
        <div className={ui.grow} />
      </Screen>
    );
  }

  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (!destination) return;
    if (!attempt.ambiguous) {
      if (!parsed.ok) return setError(parsed.reason);
      if (parsed.amountMinor < 1 || parsed.amountMinor > MAX_MINOR) {
        return setError(messageForCode("AMOUNT_OUT_OF_RANGE"));
      }
      if (parsed.amountMinor > account.balance.amountMinor)
        return setError("That's more than your balance.");
    }
    setError(undefined);
    const current =
      attempt.ambiguous && attempt.attempt
        ? attempt.attempt
        : attempt.begin({
            bankAccountId: destination.id,
            amount: { amountMinor: parsed.ok ? parsed.amountMinor : 0, currency: account.currency },
          });
    withdraw.mutate(
      { ...current.body, idempotencyKey: current.key },
      {
        onSuccess: () => attempt.succeeded(),
        onError: (failure) => attempt.failed(current, failure),
      },
    );
  };

  return (
    <Screen label="Withdraw">
      <TopBar
        title="Withdraw"
        onBack={() => (step === "choose" ? navigate(-1) : setStep("choose"))}
      />

      {step === "choose" && (
        <div className={ui.stack}>
          <p className={ui.label}>To one of your bank accounts</p>
          {!bankAccounts.data ? (
            <Skeleton width="100%" height="64px" />
          ) : (
            bankAccounts.data.data.map((linked, index) => (
              <button
                key={linked.id}
                type="button"
                className={ui.choice}
                style={{ "--i": index } as React.CSSProperties}
                onClick={() => {
                  setDestination(linked);
                  setStep("amount");
                }}
              >
                <span className={ui.rowIcon}>
                  <Icon name="bank" size={18} />
                </span>
                <span className={ui.rowMain}>
                  <span>{linked.holderName}</span>
                  <span className={ui.rowSub}>{linked.iban}</span>
                </span>
                <Icon name="chevron" size={18} />
              </button>
            ))
          )}
          <button type="button" className={ui.choice} onClick={() => setStep("new")}>
            <span className={ui.rowIcon}>
              <Icon name="plus" size={18} />
            </span>
            <span className={ui.rowMain}>Add a bank account</span>
          </button>
        </div>
      )}

      {step === "new" && (
        <BankAccountForm
          defaultHolder={`${user.firstName} ${user.lastName}`}
          onAdded={(added) => {
            setDestination(added);
            setStep("amount");
          }}
        />
      )}

      {step === "amount" && destination && (
        <form className={[ui.stack, ui.grow].join(" ")} onSubmit={submit} noValidate>
          <p className={ui.lead}>To {ibanLabel(destination)}</p>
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
            available={account.balance}
            error={error}
          />
          {attempt.ambiguous ? (
            <Notice>
              We couldn't confirm whether this withdrawal started. Try again: it won't happen twice.
            </Notice>
          ) : (
            withdraw.isError && <Notice>{messageFor(withdraw.error)}</Notice>
          )}
          <div className={ui.footer}>
            <Button type="submit" variant="primary" busy={withdraw.isPending}>
              {withdraw.isPending
                ? "Withdrawing…"
                : attempt.ambiguous
                  ? "Try again"
                  : parsed.ok
                    ? `Withdraw ${formatMoney({ amountMinor: parsed.amountMinor, currency: account.currency })}`
                    : "Withdraw"}
            </Button>
          </div>
        </form>
      )}
    </Screen>
  );
}
