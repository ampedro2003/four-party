import type { ReactNode } from "react";
import { failureMessage } from "../api/messages";
import { useOperation } from "../api/queries";
import { Amount } from "./Amount";
import { Button, Notice, Outcome } from "./components";
import s from "./ui.module.css";

/**
 * Follows a card top-up or withdrawal until it settles (it polls every second), then shows the outcome.
 * Leaving early is fine: the operation carries on and history shows its status.
 */
export function OperationProgress({
  operationId,
  accountId,
  doneTitle,
  pendingText,
  onDone,
}: {
  operationId: string;
  accountId: string;
  doneTitle: ReactNode;
  pendingText: string;
  onDone: () => void;
}) {
  const operation = useOperation(operationId, accountId);
  const op = operation.data;

  if (!op) {
    return operation.isError ? (
      <Notice>
        We couldn't check on it. It carries on, and your activity will show how it went.
      </Notice>
    ) : (
      <Pending text={pendingText} />
    );
  }
  if (op.status === "PENDING" || op.status === "SUBMITTED") {
    return (
      <div className={s.stack}>
        <Pending text={pendingText} />
        <Button variant="ghost" onClick={onDone}>
          Carry on in the background
        </Button>
      </div>
    );
  }
  const ok = op.status === "COMPLETED";
  return (
    <div className={s.stack}>
      <Outcome
        ok={ok}
        title={
          ok ? (
            <>
              <Amount money={op.amount} /> {doneTitle}
            </>
          ) : (
            "It didn't go through"
          )
        }
      >
        <p className={s.lead}>
          {ok ? "Your balance is up to date." : failureMessage(op.failureCode)}
        </p>
      </Outcome>
      <Button variant="primary" onClick={onDone}>
        Done
      </Button>
    </div>
  );
}

function Pending({ text }: { text: string }) {
  return (
    <div className={s.success} aria-live="polite">
      <span className={[s.chip, s.chipPending].join(" ")}>Processing</span>
      <p className={s.lead}>{text}</p>
    </div>
  );
}
