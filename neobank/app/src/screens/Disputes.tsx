import { type FormEvent, useState } from "react";
import { Link, useLocation, useNavigate, useParams } from "react-router";
import { useAttempt } from "../api/attempts";
import type { Dispute, DisputeReason } from "../api/client";
import { messageFor } from "../api/messages";
import { useAnswerDispute, useCreateDispute, useDispute, useDisputes } from "../api/queries";
import { DisputeChip } from "../ui/Activity";
import { Amount } from "../ui/Amount";
import { Button, Field, Icon, Notice, Screen, Skeleton, TopBar, ui } from "../ui/components";

/** The reasons a customer picks from, in their words (the codes are the card network's). */
export const REASONS: { code: DisputeReason; label: string }[] = [
  { code: "FRAUD", label: "I didn't make this payment" },
  { code: "NOT_RECEIVED", label: "I never got what I paid for" },
  { code: "NOT_AS_DESCRIBED", label: "It wasn't as described" },
  { code: "DUPLICATE", label: "I was charged twice" },
  { code: "CANCELLED", label: "I cancelled and wasn't refunded" },
];

const date = new Intl.DateTimeFormat("en-GB", { day: "numeric", month: "long" });

/** What happens next, in one sentence, for each state. */
function explain(dispute: Dispute): string {
  switch (dispute.status) {
    case "SUBMITTING":
      return "We're sending your dispute to the card network. This takes a moment.";
    case "REJECTED":
      return "The card network refused the dispute, so nothing changed. The payment can be disputed again if something changes.";
    case "OPEN":
      return "The money is back in your balance while the merchant answers. They have 10 days.";
    case "REPRESENTED":
      return `The merchant contested it with evidence. Accept it (the money goes back to them) or ask the card network to decide${
        dispute.respondBy ? `, by ${date.format(new Date(dispute.respondBy))}` : ""
      }. If you don't answer, the merchant wins.`;
    case "ARBITRATION":
      return "The card network is looking at both sides and will decide.";
    case "CLOSED":
      return dispute.outcome === "WON"
        ? "You won. The money stays in your balance."
        : "The merchant won. The money went back to them.";
    default:
      return "";
  }
}

export function Disputes() {
  const disputes = useDisputes();
  const list = disputes.data?.data ?? [];
  return (
    <Screen label="Disputes">
      <TopBar title="Disputes" />
      {!disputes.data ? (
        <Skeleton width="100%" height="120px" />
      ) : list.length === 0 ? (
        <p className={ui.lead}>
          No disputes. To dispute a card payment, open it from your activity on Home.
        </p>
      ) : (
        <ul className={ui.card} style={{ listStyle: "none", margin: 0 }}>
          {list.map((dispute) => (
            <li key={dispute.id} className={ui.row}>
              <span className={ui.rowIcon}>
                <Icon name="card" size={18} />
              </span>
              <span className={ui.rowMain}>
                <Link to={`/disputes/${dispute.id}`}>{dispute.merchantName}</Link>
                <span className={ui.rowSub}>Card ••{dispute.last4}</span>
                <DisputeChip status={dispute.status} outcome={dispute.outcome} />
              </span>
              <Amount money={dispute.amount} />
            </li>
          ))}
        </ul>
      )}
    </Screen>
  );
}

export function DisputeDetails() {
  const { disputeId = "" } = useParams();
  const dispute = useDispute(disputeId);
  const answer = useAnswerDispute(disputeId);
  const attempt = useAttempt<{ answer: "accept" | "escalate" }>(`answer-dispute:${disputeId}`);
  const d = dispute.data;

  const send = (choice: "accept" | "escalate") => {
    const current = attempt.begin({ answer: choice });
    answer.mutate(
      { answer: current.body.answer, idempotencyKey: current.key },
      {
        onSuccess: () => attempt.clear(),
        onError: (failure) => attempt.failed(current, failure),
      },
    );
  };

  return (
    <Screen label="Dispute">
      <TopBar title="Dispute" />
      {!d ? (
        dispute.isError ? (
          <Notice>{messageFor(dispute.error)}</Notice>
        ) : (
          <Skeleton width="100%" height="220px" />
        )
      ) : (
        <>
          <div className={ui.stack}>
            <h2 className={ui.title}>{d.merchantName}</h2>
            <Amount money={d.amount} />
            <DisputeChip status={d.status} outcome={d.outcome} />
            <p className={ui.lead}>{explain(d)}</p>
          </div>
          <ul className={ui.card} style={{ listStyle: "none", margin: 0 }}>
            <li className={ui.row}>
              <span className={ui.rowMain}>
                <span className={ui.rowSub}>Reason</span>
                <span>{REASONS.find((r) => r.code === d.reasonCode)?.label ?? d.reasonCode}</span>
              </span>
            </li>
            {d.note && (
              <li className={ui.row}>
                <span className={ui.rowMain}>
                  <span className={ui.rowSub}>What you told us</span>
                  <span>{d.note}</span>
                </span>
              </li>
            )}
            {d.merchantEvidence && (
              <li className={ui.row}>
                <span className={ui.rowMain}>
                  <span className={ui.rowSub}>The merchant's evidence</span>
                  <span>{d.merchantEvidence}</span>
                </span>
              </li>
            )}
            <li className={ui.row}>
              <span className={ui.rowMain}>
                <span className={ui.rowSub}>Card</span>
                <span>••{d.last4}</span>
              </span>
            </li>
          </ul>
          {answer.isError && <Notice>{messageFor(answer.error)}</Notice>}
          {d.status === "REPRESENTED" && (
            <div className={ui.footer}>
              <Button
                variant="primary"
                busy={answer.isPending}
                disabled={attempt.ambiguous && attempt.attempt?.body.answer !== "escalate"}
                onClick={() => send("escalate")}
              >
                {attempt.ambiguous && attempt.attempt?.body.answer === "escalate"
                  ? "Try again"
                  : "Ask the network to decide"}
              </Button>
              <Button
                busy={answer.isPending}
                disabled={attempt.ambiguous && attempt.attempt?.body.answer !== "accept"}
                onClick={() => send("accept")}
              >
                {attempt.ambiguous && attempt.attempt?.body.answer === "accept"
                  ? "Try again"
                  : "Accept the merchant's evidence"}
              </Button>
            </div>
          )}
        </>
      )}
    </Screen>
  );
}

/** What Home passes along, so the form can say which payment it is about. */
export type DisputeTarget = {
  description: string;
  amount: { amountMinor: number; currency: string };
};

export function NewDispute() {
  const { transactionId = "" } = useParams();
  const target = useLocation().state as DisputeTarget | null;
  const navigate = useNavigate();
  const create = useCreateDispute();
  const attempt = useAttempt<{ reasonCode: DisputeReason; note: string }>(
    `dispute:${transactionId}`,
  );
  const locked = attempt.ambiguous;
  const [reason, setReason] = useState<DisputeReason>();
  const [note, setNote] = useState("");
  const [error, setError] = useState<string>();
  const shownReason = locked ? attempt.attempt?.body.reasonCode : reason;
  const shownNote = locked ? (attempt.attempt?.body.note ?? note) : note;

  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (!shownReason) return setError("Pick what went wrong.");
    setError(undefined);
    const current = attempt.begin({ reasonCode: shownReason, note: shownNote.trim() });
    create.mutate(
      {
        transactionId,
        reasonCode: current.body.reasonCode,
        note: current.body.note || undefined,
        idempotencyKey: current.key,
      },
      {
        onSuccess: (dispute) => {
          attempt.clear();
          navigate(`/disputes/${dispute.id}`, { replace: true });
        },
        onError: (failure) => {
          attempt.failed(current, failure);
          setError(messageFor(failure));
        },
      },
    );
  };

  return (
    <Screen label="Dispute a payment">
      <TopBar title="Dispute a payment" />
      {target && (
        <div className={ui.stack}>
          <h2 className={ui.title}>{target.description}</h2>
          <Amount money={target.amount} />
        </div>
      )}
      <p className={ui.lead}>
        We'll ask the merchant's bank for the money back. If they agree, or don't answer in 10 days,
        you keep it.
      </p>
      <form className={ui.stack} onSubmit={submit} noValidate>
        <fieldset className={ui.stack} style={{ border: 0, padding: 0, margin: 0 }}>
          <legend className={ui.label}>What went wrong?</legend>
          {REASONS.map((r) => (
            <button
              key={r.code}
              type="button"
              className={ui.chipButton}
              aria-pressed={shownReason === r.code}
              disabled={locked}
              onClick={() => setReason(r.code)}
            >
              {r.label}
            </button>
          ))}
        </fieldset>
        <Field
          label="Anything else? (optional)"
          value={shownNote}
          maxLength={500}
          readOnly={locked}
          onChange={(e) => setNote(e.target.value)}
        />
        {error && <Notice>{error}</Notice>}
        <Button variant="primary" type="submit" busy={create.isPending}>
          {locked ? "Try again" : "Dispute payment"}
        </Button>
      </form>
    </Screen>
  );
}
