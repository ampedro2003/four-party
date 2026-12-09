import { useCallback, useEffect, useState } from "react";
import {
  ApiError,
  type Card,
  getSession,
  type Method,
  paySession,
  type SavedCard,
  type Session,
} from "./api/client";
import { declineMessage, formatMoney, groupDigits, parseExpiry } from "./format";

type Props = { id: string; token: string };

type Attempt = { key: string; method: Method };

/** The issuer wants the cardholder's code (mocked 3-D Secure, ADR 0042): the same attempt waits for it. */
const CHALLENGE = ["AUTHENTICATION_REQUIRED", "AUTHENTICATION_FAILED"];

/**
 * The hosted virtual terminal (ADR 0026), and online the hosted checkout (ADR 0042): shows the
 * merchant and amount, takes a card (online: with its security code, or a saved card), pays the
 * session. One Idempotency-Key per attempt; a retry after an unknown outcome, or with the code the
 * issuer asked for, reuses it.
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
    async (next: Attempt, challengeCode?: string) => {
      setAttempt(next);
      setPaying(true);
      setPayError(null);
      try {
        const result = await paySession(id, token, next.key, next.method, challengeCode);
        setSession(result);
        setAttempt(null); // a definite answer: the next attempt gets a new key
      } catch (e) {
        const code = e instanceof ApiError ? e.code : "UNKNOWN";
        if (CHALLENGE.includes(code)) {
          // Not an answer yet: the same attempt goes again with the code. A wrong code used an attempt.
          if (code === "AUTHENTICATION_FAILED") getSession(id, token).then(setSession, () => {});
        } else if (e instanceof ApiError && e.status >= 400 && e.status < 500) {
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

  const online = session.channel === "ONLINE";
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
          {attempt && payError && CHALLENGE.includes(payError) && (
            <Challenge
              wrong={payError === "AUTHENTICATION_FAILED"}
              attemptsLeft={session.attemptsLeft}
              disabled={paying}
              onConfirm={(code) => send(attempt, code)}
            />
          )}
          {payError && !CHALLENGE.includes(payError) && (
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
          {!attempt &&
            (online ? (
              <CheckoutEntry
                key={session.payment?.id ?? "first"}
                savedCards={session.savedCards}
                disabled={paying || session.status === "PAYING"}
                onPay={(method) => send({ key: crypto.randomUUID(), method })}
              />
            ) : (
              <CardEntry
                key={session.payment?.id ?? "first"}
                disabled={paying || session.status === "PAYING"}
                onPay={(card, entryMode) =>
                  send({ key: crypto.randomUUID(), method: { card, entryMode } })
                }
              />
            ))}
          {paying && (
            <p className="t-processing" aria-live="polite">
              <span className="t-dot" /> {online ? "Processing…" : "Processing… keep the card near"}
            </p>
          )}
        </>
      )}
      <footer className="t-footer">
        {online ? "Mooring · secure checkout" : "Mooring · secure terminal"}
      </footer>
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
    case "SESSION_CLOSED":
      return "Too many attempts.";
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

/** The issuer's one-time code, asked for once the amount needs it (mocked 3-D Secure, ADR 0042). */
function Challenge({
  wrong,
  attemptsLeft,
  disabled,
  onConfirm,
}: {
  wrong: boolean;
  attemptsLeft: number;
  disabled: boolean;
  onConfirm: (code: string) => void;
}) {
  const [code, setCode] = useState("");
  return (
    <form
      className="t-form t-challenge"
      aria-label="Confirm it's you"
      onSubmit={(event) => {
        event.preventDefault();
        if (/^\d{6}$/.test(code)) onConfirm(code);
      }}
    >
      <p className="t-title">Confirm it's you</p>
      <p className="t-muted">Your bank sent a 6-digit code to your phone.</p>
      <label className="t-field">
        <span>Code</span>
        <input
          inputMode="numeric"
          autoComplete="one-time-code"
          maxLength={6}
          value={code}
          onChange={(e) => setCode(e.target.value.replace(/\D/g, ""))}
        />
      </label>
      {wrong && (
        <p className="t-error" role="alert">
          That code isn't right · {attemptsLeft} attempt{attemptsLeft === 1 ? "" : "s"} left
        </p>
      )}
      <button type="submit" className="t-button t-pay" disabled={disabled || code.length !== 6}>
        Confirm
      </button>
    </form>
  );
}

function Approved({ session }: { session: Session }) {
  return (
    <div className="t-result t-result-ok" role="status">
      <svg className="t-tick" viewBox="0 0 52 52" aria-hidden="true">
        <circle cx="26" cy="26" r="24" />
        <path d="M15 27l7 7 15-16" />
      </svg>
      <p className="t-title">{session.channel === "ONLINE" ? "Paid" : "Approved"}</p>
      <p className="t-muted">
        Card ••{session.payment?.last4} · code {session.payment?.authorizationCode}
      </p>
      {session.savedCards?.some((c) => c.last4 === session.payment?.last4) && (
        <p className="t-muted">Saved for next time</p>
      )}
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

type CheckoutEntryProps = {
  savedCards: SavedCard[] | undefined;
  disabled: boolean;
  onPay: (method: Method) => void;
};

/**
 * Online: the customer's saved cards (if the shop knows them), or a card typed in with its security
 * code, and the choice to save it. A saved card is a network token: no number, no code (ADR 0042).
 */
function CheckoutEntry({ savedCards, disabled, onPay }: CheckoutEntryProps) {
  const saved = savedCards ?? [];
  const [choice, setChoice] = useState<string>(saved[0]?.id ?? "new");
  const [number, setNumber] = useState("");
  const [expiry, setExpiry] = useState("");
  const [cvv, setCvv] = useState("");
  const [save, setSave] = useState(false);
  const [error, setError] = useState<string | null>(null);

  function submit(event: React.FormEvent) {
    event.preventDefault();
    if (choice !== "new") {
      onPay({ savedCardId: choice, entryMode: "ECOMMERCE" });
      return;
    }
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
    if (!/^\d{3,4}$/.test(cvv)) {
      setError("Enter the 3 or 4 digits on the back of the card.");
      return;
    }
    setError(null);
    const card: Card = { number: digits, expMonth: exp.month, expYear: exp.year, cvv };
    onPay({ card, entryMode: "ECOMMERCE", ...(save ? { saveCard: true } : {}) });
  }

  return (
    <form className="t-form" onSubmit={submit} noValidate>
      {saved.length > 0 && (
        <fieldset className="t-saved">
          <legend className="t-muted">Pay with</legend>
          {saved.map((c) => (
            <label key={c.id} className={choice === c.id ? "t-mode t-mode-on" : "t-mode"}>
              <input
                type="radio"
                name="card"
                value={c.id}
                checked={choice === c.id}
                onChange={() => setChoice(c.id)}
              />
              Card ••{c.last4} · {String(c.expMonth).padStart(2, "0")}/{String(c.expYear).slice(2)}
            </label>
          ))}
          <label className={choice === "new" ? "t-mode t-mode-on" : "t-mode"}>
            <input
              type="radio"
              name="card"
              value="new"
              checked={choice === "new"}
              onChange={() => setChoice("new")}
            />
            Another card
          </label>
        </fieldset>
      )}
      {choice === "new" && (
        <>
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
          <div className="t-row">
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
            <label className="t-field">
              <span>Security code</span>
              <input
                inputMode="numeric"
                autoComplete="cc-csc"
                maxLength={4}
                value={cvv}
                onChange={(e) => setCvv(e.target.value.replace(/\D/g, ""))}
                placeholder="123"
              />
            </label>
          </div>
          {savedCards && (
            <label className="t-check">
              <input type="checkbox" checked={save} onChange={(e) => setSave(e.target.checked)} />
              Save this card for next time
            </label>
          )}
        </>
      )}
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
