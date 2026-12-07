import { useCallback, useEffect, useState } from "react";
import { ApiError, type Card, getSession, paySession, type Session } from "./api/client";
import { declineMessage, formatMoney, groupDigits, parseExpiry } from "./format";

type Props = { id: string; token: string };

type Attempt = { key: string; card: Card; entryMode: "CONTACTLESS" | "CHIP" };

/**
 * The hosted virtual terminal (ADR 0026): shows the merchant and amount, takes a card, pays the
 * session. One Idempotency-Key per attempt; a retry after an unknown outcome reuses it.
 */
export function Terminal({ id, token }: Props) {
  const [session, setSession] = useState<Session | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [attempt, setAttempt] = useState<Attempt | null>(null);
  const [paying, setPaying] = useState(false);
  const [payError, setPayError] = useState<string | null>(null);

  useEffect(() => {
    getSession(id, token)
      .then(setSession)
      .catch((e: unknown) => setLoadError(e instanceof ApiError ? e.code : "UNKNOWN"));
  }, [id, token]);

  const send = useCallback(
    async (next: Attempt) => {
      setAttempt(next);
      setPaying(true);
      setPayError(null);
      try {
        const result = await paySession(id, token, next.key, next.card, next.entryMode);
        setSession(result);
        setAttempt(null); // a definite answer: the next attempt gets a new key
      } catch (e) {
        const code = e instanceof ApiError ? e.code : "UNKNOWN";
        if (e instanceof ApiError && e.status >= 400 && e.status < 500) {
          setAttempt(null);
          // The session moved on (paid elsewhere, expired): show it as it is.
          getSession(id, token).then(setSession, () => {});
        }
        setPayError(code);
      } finally {
        setPaying(false);
      }
    },
    [id, token],
  );

  if (loadError) {
    return (
      <Frame>
        <p className="t-title">This payment link doesn't work</p>
        <p className="t-muted">
          {loadError === "UNAUTHORIZED"
            ? "It may be incomplete. Ask the shop for a new one."
            : "Check your connection and reload."}
        </p>
      </Frame>
    );
  }
  if (!session) {
    return (
      <Frame>
        <p className="t-muted" aria-live="polite">
          Connecting…
        </p>
      </Frame>
    );
  }

  const amount = formatMoney(session.amount.amountMinor, session.amount.currency);
  const expired = new Date(session.expiresAt).getTime() <= Date.now();
  // An approved payment is captured at once (ADR 0031), and later settles.
  const approved = ["AUTHORIZED", "CAPTURED", "SETTLED"];
  const lastDeclined =
    session.payment && !approved.includes(session.payment.status) ? session.payment : undefined;

  return (
    <Frame>
      <header className="t-merchant">
        <span className="t-merchant-name">{session.merchant.name}</span>
        <span className="t-muted">{session.merchant.city}</span>
      </header>
      <p className="t-amount" data-testid="amount">
        {amount}
      </p>

      {session.status === "COMPLETED" ? (
        <Approved session={session} />
      ) : session.status === "CLOSED" || expired ? (
        <div className="t-result t-result-bad" role="status">
          <p className="t-title">{expired ? "This payment expired" : "Too many attempts"}</p>
          <p className="t-muted">Ask the shop to start again.</p>
          <BackToShop session={session} />
        </div>
      ) : (
        <>
          {lastDeclined && !payError && (
            <div className="t-result t-result-bad" role="alert">
              <p className="t-title">Declined</p>
              <p className="t-muted">{declineMessage(lastDeclined.declineReason)}</p>
              <p className="t-muted">
                Try another card · {session.attemptsLeft} attempt
                {session.attemptsLeft === 1 ? "" : "s"} left
              </p>
            </div>
          )}
          {payError && (
            <div className="t-result t-result-bad" role="alert">
              <p className="t-title">{payErrorTitle(payError)}</p>
              {attempt && (
                <button
                  type="button"
                  className="t-button"
                  onClick={() => send(attempt)}
                  disabled={paying}
                >
                  Try again
                </button>
              )}
            </div>
          )}
          {!attempt && (
            <CardEntry
              key={session.payment?.id ?? "first"}
              disabled={paying || session.status === "PAYING"}
              onPay={(card, entryMode) => send({ key: crypto.randomUUID(), card, entryMode })}
            />
          )}
          {paying && (
            <p className="t-processing" aria-live="polite">
              <span className="t-dot" /> Processing… keep the card near
            </p>
          )}
        </>
      )}
      <footer className="t-footer">Mooring · secure terminal</footer>
    </Frame>
  );
}

function payErrorTitle(code: string): string {
  switch (code) {
    case "SESSION_BUSY":
    case "IDEMPOTENCY_KEY_IN_PROGRESS":
      return "A payment is already in progress.";
    case "SESSION_COMPLETED":
      return "This has already been paid.";
    case "SESSION_EXPIRED":
      return "This payment expired.";
    case "VALIDATION_FAILED":
      return "Check the card details.";
    default:
      return "We couldn't reach the terminal service. Nothing was charged twice: try again.";
  }
}

function Frame({ children }: { children: React.ReactNode }) {
  return (
    <main className="t-device">
      <div className="t-screen">{children}</div>
    </main>
  );
}

function Approved({ session }: { session: Session }) {
  return (
    <div className="t-result t-result-ok" role="status">
      <svg className="t-tick" viewBox="0 0 52 52" aria-hidden="true">
        <circle cx="26" cy="26" r="24" />
        <path d="M15 27l7 7 15-16" />
      </svg>
      <p className="t-title">Approved</p>
      <p className="t-muted">
        Card ••{session.payment?.last4} · code {session.payment?.authorizationCode}
      </p>
      <BackToShop session={session} />
    </div>
  );
}

function BackToShop({ session }: { session: Session }) {
  if (!session.returnUrl) return null;
  const url = new URL(session.returnUrl);
  url.searchParams.set("session", session.id);
  return (
    <a className="t-button" href={url.toString()}>
      Back to {session.merchant.name}
    </a>
  );
}

type CardEntryProps = {
  disabled: boolean;
  onPay: (card: Card, entryMode: "CONTACTLESS" | "CHIP") => void;
};

function CardEntry({ disabled, onPay }: CardEntryProps) {
  const [number, setNumber] = useState("");
  const [expiry, setExpiry] = useState("");
  const [entryMode, setEntryMode] = useState<"CONTACTLESS" | "CHIP">("CONTACTLESS");
  const [error, setError] = useState<string | null>(null);

  function submit(event: React.FormEvent) {
    event.preventDefault();
    const digits = number.replace(/\D/g, "");
    const exp = parseExpiry(expiry);
    if (digits.length < 12 || digits.length > 19) {
      setError("Enter the card number.");
      return;
    }
    if (!exp) {
      setError("Enter the expiry as MM/YY.");
      return;
    }
    setError(null);
    onPay({ number: digits, expMonth: exp.month, expYear: exp.year }, entryMode);
  }

  return (
    <form className="t-form" onSubmit={submit} noValidate>
      <div className="t-tap" aria-hidden="true">
        <span />
        <span />
        <span />
      </div>
      <p className="t-muted t-center">Tap or insert a card</p>
      <fieldset className="t-modes">
        <legend className="t-visually-hidden">How the card is presented</legend>
        {(["CONTACTLESS", "CHIP"] as const).map((mode) => (
          <label key={mode} className={entryMode === mode ? "t-mode t-mode-on" : "t-mode"}>
            <input
              type="radio"
              name="entryMode"
              value={mode}
              checked={entryMode === mode}
              onChange={() => setEntryMode(mode)}
            />
            {mode === "CONTACTLESS" ? "Tap" : "Insert"}
          </label>
        ))}
      </fieldset>
      <label className="t-field">
        <span>Card number</span>
        <input
          inputMode="numeric"
          autoComplete="cc-number"
          value={groupDigits(number.replace(/\D/g, "").slice(0, 19))}
          onChange={(e) => setNumber(e.target.value)}
          placeholder="4895 3700 0000 0000"
        />
      </label>
      <label className="t-field">
        <span>Expiry</span>
        <input
          inputMode="numeric"
          autoComplete="cc-exp"
          value={expiry}
          onChange={(e) => setExpiry(e.target.value)}
          placeholder="MM/YY"
        />
      </label>
      {error && (
        <p className="t-error" role="alert">
          {error}
        </p>
      )}
      <button type="submit" className="t-button t-pay" disabled={disabled}>
        Pay
      </button>
    </form>
  );
}
