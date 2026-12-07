import { type ReactNode, useCallback, useEffect, useState } from "react";
import { getSession, type Session } from "./api/client";
import { EMPTY, load, save } from "./basket";
import { formatMoney } from "./catalogue";

type State = { kind: "loading" } | { kind: "missing" } | { kind: "session"; session: Session };

/**
 * Where the terminal sends the customer back (D1 design). The query string only says which session
 * to look up; the answer comes from the processor.
 */
export function Done({ sessionId }: { sessionId: string | null }) {
  const [state, setState] = useState<State>(sessionId ? { kind: "loading" } : { kind: "missing" });

  const refresh = useCallback(async () => {
    if (!sessionId) return;
    setState({ kind: "loading" });
    try {
      const session = await getSession(sessionId);
      if (session.status === "COMPLETED") save(EMPTY);
      if (session.status === "CLOSED") save({ ...load(), orderKey: null }); // the next charge is a new session
      setState({ kind: "session", session });
    } catch {
      setState({ kind: "missing" });
    }
  }, [sessionId]);

  useEffect(() => {
    void refresh();
  }, [refresh]);

  return (
    <main className="till till-done">
      {state.kind === "loading" && <p className="till-muted">Checking the payment…</p>}
      {state.kind === "missing" && (
        <Result title="We couldn't find this payment" tone="bad">
          <a className="till-charge" href="/">
            Back to the till
          </a>
        </Result>
      )}
      {state.kind === "session" && <Outcome session={state.session} refresh={refresh} />}
    </main>
  );
}

function Outcome({ session, refresh }: { session: Session; refresh: () => void }) {
  const amount = formatMoney(session.amount.amountMinor, session.amount.currency);
  switch (session.status) {
    case "COMPLETED":
      return (
        <Result title="Paid" tone="ok">
          <p className="till-receipt" data-testid="receipt">
            <strong>{amount}</strong>
            <span>Card ending {session.payment?.last4}</span>
            {session.payment?.authorizationCode && (
              <span>Auth {session.payment.authorizationCode}</span>
            )}
          </p>
          <a className="till-charge" href="/">
            New order
          </a>
        </Result>
      );
    case "OPEN":
      return (
        <Result title="Not paid yet" tone="wait">
          <p className="till-muted">{amount} is still waiting on the terminal.</p>
          <a className="till-charge" href={session.url}>
            Back to payment
          </a>
        </Result>
      );
    case "PAYING":
      return (
        <Result title="Being paid…" tone="wait">
          <p className="till-muted">The card is with the bank. This takes a few seconds.</p>
          <button type="button" className="till-charge" onClick={refresh}>
            Check again
          </button>
        </Result>
      );
    default:
      return (
        <Result title="Not paid" tone="bad">
          <p className="till-muted">
            {amount} wasn't paid and the payment link has closed. The order is still on the till.
          </p>
          <a className="till-charge" href="/">
            Charge again
          </a>
        </Result>
      );
  }
}

function Result({
  title,
  tone,
  children,
}: {
  title: string;
  tone: "ok" | "bad" | "wait";
  children: ReactNode;
}) {
  return (
    <section className={`till-result till-${tone}`}>
      <h1>{title}</h1>
      {children}
    </section>
  );
}
