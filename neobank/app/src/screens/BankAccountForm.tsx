import { type FormEvent, useState } from "react";
import { useAttempt } from "../api/attempts";
import type { BankAccount } from "../api/client";
import { messageFor } from "../api/messages";
import { useLinkBankAccount } from "../api/queries";
import { Button, Field, Notice, ui } from "../ui/components";

type Body = { iban: string; holderName: string };

/** Add one of your accounts at another bank, to withdraw to. The IBAN is checked by the API (mod-97). */
export function BankAccountForm({
  defaultHolder,
  onAdded,
}: {
  defaultHolder: string;
  onAdded: (account: BankAccount) => void;
}) {
  const [iban, setIban] = useState("");
  const [holder, setHolder] = useState(defaultHolder);
  const [error, setError] = useState<string>();
  const link = useLinkBankAccount();
  const attempt = useAttempt<Body>("link-bank-account");

  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (iban.replace(/\s/g, "").length < 15) return setError("Enter the full IBAN.");
    if (!holder.trim()) return setError("Enter the account holder's name.");
    setError(undefined);
    const current = attempt.begin({ iban: iban.trim(), holderName: holder.trim() });
    link.mutate(
      { ...current.body, idempotencyKey: current.key },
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
        label="IBAN"
        autoComplete="off"
        placeholder="DE89 3704 0044 0532 0130 00"
        value={iban}
        onChange={(event) => setIban(event.target.value)}
      />
      <Field
        label="Account holder"
        autoComplete="name"
        value={holder}
        onChange={(event) => setHolder(event.target.value)}
        hint="As the other bank knows you."
      />
      {(error || link.isError) && <Notice>{error ?? messageFor(link.error)}</Notice>}
      <Button type="submit" variant="primary" busy={link.isPending}>
        {link.isPending ? "Adding…" : "Add bank account"}
      </Button>
    </form>
  );
}
