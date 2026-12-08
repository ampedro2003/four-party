import { type FormEvent, useCallback, useEffect, useState } from "react";
import {
  ApiError,
  type Merchant,
  type MerchantApi,
  merchantApi,
  type Payment,
  type Payout,
  type Refund,
} from "./api/client";
import {
  formatDate,
  formatMoney,
  formatTime,
  parseAmount,
  paymentState,
  refundable,
  refundState,
  settlingTotal,
} from "./format";

/** Where the signed-in key lives: this tab only, gone when it closes (ADR 0032). */
const KEY_STORAGE = "mooring.merchantKey";

export function App() {
  const [key, setKey] = useState<string | null>(() => sessionStorage.getItem(KEY_STORAGE));

  const signIn = (k: string) => {
    sessionStorage.setItem(KEY_STORAGE, k);
    setKey(k);
  };
  const signOut = () => {
    sessionStorage.removeItem(KEY_STORAGE);
    setKey(null);
  };

  return key ? (
    <Dashboard api={merchantApi(key)} onSignOut={signOut} />
  ) : (
    <SignIn onSignedIn={signIn} />
  );
}

function SignIn({ onSignedIn }: { onSignedIn: (key: string) => void }) {
  const [key, setKey] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setError(null);
    try {
      await merchantApi(key.trim()).merchant();
      onSignedIn(key.trim());
    } catch (err) {
      setError(
        err instanceof ApiError && err.code === "UNAUTHORIZED"
          ? "That key isn't valid, or it was revoked."
          : "Couldn't reach Mooring. Try again.",
      );
    } finally {
      setBusy(false);
    }
  };

  return (
    <main className="d-signin">
      <form className="d-card" onSubmit={submit}>
        <p className="d-brand">Mooring</p>
        <h1>Merchant dashboard</h1>
        <label htmlFor="key">Secret API key</label>
        <input
          id="key"
          type="password"
          autoComplete="off"
          placeholder="sk_…"
          value={key}
          onChange={(e) => setKey(e.target.value)}
          required
        />
        <p className="d-muted">Kept in this tab only, and forgotten when you close it.</p>
        {error && (
          <p className="d-error" role="alert">
            {error}
          </p>
        )}
        <button type="submit" disabled={busy || key.trim() === ""}>
          {busy ? "Checking…" : "Sign in"}
        </button>
      </form>
    </main>
  );
}

type Data = { merchant: Merchant; payments: Payment[]; payouts: Payout[]; refunds: Refund[] };

function Dashboard({ api, onSignOut }: { api: MerchantApi; onSignOut: () => void }) {
  const [data, setData] = useState<Data | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [tab, setTab] = useState<"payments" | "refunds" | "payouts">("payments");
  const [openPayout, setOpenPayout] = useState<Payout | null>(null);

  const load = useCallback(async () => {
    try {
      const [merchant, payments, payouts, refunds] = await Promise.all([
        api.merchant(),
        api.payments(),
        api.payouts(),
        api.refunds(),
      ]);
      setData({ merchant, payments, payouts, refunds });
      setError(null);
    } catch (err) {
      if (err instanceof ApiError && err.code === "UNAUTHORIZED") onSignOut();
      else setError("Couldn't load your account. Try again.");
    }
  }, [api, onSignOut]);

  // biome-ignore lint/correctness/useExhaustiveDependencies: load once per key, not per render
  useEffect(() => {
    void load();
  }, []);

  if (!data) {
    return (
      <main className="d-page">
        <p className="d-muted" aria-live="polite">
          {error ?? "Loading…"}
        </p>
      </main>
    );
  }

  const currency = data.payments[0]?.amount.currency ?? data.payouts[0]?.amount.currency ?? "EUR";
  const paidOut = data.payouts.reduce((sum, p) => sum + p.amount.amountMinor, 0);
  const lastPayout = data.payouts[0];

  return (
    <main className="d-page">
      <header className="d-header">
        <div>
          <p className="d-brand">Mooring</p>
          <h1>{data.merchant.name}</h1>
          <p className="d-muted">
            {data.merchant.city} · {data.merchant.code}
          </p>
        </div>
        <div className="d-actions">
          <button type="button" className="d-ghost" onClick={() => void load()}>
            Refresh
          </button>
          <button type="button" className="d-ghost" onClick={onSignOut}>
            Sign out
          </button>
        </div>
      </header>
      {error && (
        <p className="d-error" role="alert">
          {error}
        </p>
      )}

      <section className="d-tiles" aria-label="Summary">
        <Tile
          label="Settling"
          value={formatMoney(settlingTotal(data.payments), currency)}
          hint="Captured, not paid out yet"
        />
        <Tile
          label="Paid out"
          value={formatMoney(paidOut, currency)}
          hint={`${data.payouts.length} payouts`}
        />
        <Tile
          label="Last payout"
          value={
            lastPayout
              ? formatMoney(lastPayout.amount.amountMinor, lastPayout.amount.currency)
              : "—"
          }
          hint={lastPayout ? `Settled ${formatDate(lastPayout.businessDate)}` : "None yet"}
        />
      </section>

      <nav className="d-tabs" aria-label="Sections">
        <button type="button" aria-pressed={tab === "payments"} onClick={() => setTab("payments")}>
          Payments
        </button>
        <button type="button" aria-pressed={tab === "refunds"} onClick={() => setTab("refunds")}>
          Refunds
        </button>
        <button type="button" aria-pressed={tab === "payouts"} onClick={() => setTab("payouts")}>
          Payouts
        </button>
      </nav>

      {tab === "payments" && <Payments payments={data.payments} api={api} onRefunded={load} />}
      {tab === "refunds" && <Refunds refunds={data.refunds} />}
      {tab === "payouts" && (
        <Payouts payouts={data.payouts} api={api} open={openPayout} onOpen={setOpenPayout} />
      )}
    </main>
  );
}

function Tile({ label, value, hint }: { label: string; value: string; hint: string }) {
  return (
    <div className="d-tile">
      <p className="d-muted">{label}</p>
      <p className="d-value">{value}</p>
      <p className="d-muted d-small">{hint}</p>
    </div>
  );
}

function Payments({
  payments,
  api,
  onRefunded,
}: {
  payments: Payment[];
  api: MerchantApi;
  onRefunded: () => Promise<void>;
}) {
  const [refunding, setRefunding] = useState<Payment | null>(null);
  if (payments.length === 0) return <p className="d-empty">No payments yet.</p>;
  return (
    <div className="d-split">
      <table className="d-table">
        <thead>
          <tr>
            <th>When</th>
            <th>Card</th>
            <th className="d-num">Amount</th>
            <th>Status</th>
            <th>
              <span className="d-hidden">Actions</span>
            </th>
          </tr>
        </thead>
        <tbody>
          {payments.map((p) => {
            const state = paymentState(p);
            const partial =
              p.capturedAmount && p.capturedAmount.amountMinor !== p.amount.amountMinor;
            const refunded = p.refundedAmount?.amountMinor ?? 0;
            return (
              <tr key={p.id} className={refunding?.id === p.id ? "d-selected" : undefined}>
                <td>{formatTime(p.createdAt)}</td>
                <td>•••• {p.card.last4}</td>
                <td className="d-num">
                  {formatMoney((p.capturedAmount ?? p.amount).amountMinor, p.amount.currency)}
                  {partial && (
                    <span className="d-muted d-small">
                      {" "}
                      of {formatMoney(p.amount.amountMinor, p.amount.currency)}
                    </span>
                  )}
                </td>
                <td>
                  <span className={`d-badge d-${state.tone}`}>{state.label}</span>
                  {state.hint && <span className="d-muted d-small"> {state.hint}</span>}
                  {refunded > 0 && (
                    <span className="d-muted d-small">
                      {" "}
                      · {formatMoney(refunded, p.amount.currency)} refunded
                    </span>
                  )}
                </td>
                <td>
                  {refundable(p) > 0 && (
                    <button
                      type="button"
                      className="d-link"
                      aria-label={`Refund payment ending ${p.card.last4}`}
                      onClick={() => setRefunding(p)}
                    >
                      Refund
                    </button>
                  )}
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
      {refunding && (
        <RefundForm
          key={refunding.id}
          payment={refunding}
          api={api}
          onClose={() => setRefunding(null)}
          onRefunded={async () => {
            setRefunding(null);
            await onRefunded();
          }}
        />
      )}
    </div>
  );
}

const REFUND_ERRORS: Record<string, string> = {
  REFUND_EXCEEDS_CAPTURE: "That's more than is left to refund.",
  PAYMENT_NOT_REFUNDABLE: "This payment can't be refunded.",
  VALIDATION_FAILED: "Check the amount.",
};

/** Gives back all or part of a payment. One idempotency key per form, so a retry never refunds twice. */
function RefundForm({
  payment,
  api,
  onClose,
  onRefunded,
}: {
  payment: Payment;
  api: MerchantApi;
  onClose: () => void;
  onRefunded: () => Promise<void>;
}) {
  const ccy = payment.amount.currency;
  const left = refundable(payment);
  const [amount, setAmount] = useState((left / 100).toFixed(2));
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [idempotencyKey] = useState(() => crypto.randomUUID());
  const minor = parseAmount(amount);
  const valid = minor !== null && minor > 0 && minor <= left;

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    if (minor === null || !valid) return;
    setBusy(true);
    setError(null);
    try {
      await api.refund(payment.id, minor, ccy, idempotencyKey);
      await onRefunded();
    } catch (err) {
      setError(
        (err instanceof ApiError && REFUND_ERRORS[err.code]) ||
          "Couldn't refund. Try again: it won't be refunded twice.",
      );
      setBusy(false);
    }
  };

  return (
    <form className="d-card d-detail" aria-label="Refund" onSubmit={submit}>
      <header className="d-detail-head">
        <h2>Refund •••• {payment.card.last4}</h2>
        <button type="button" className="d-ghost" onClick={onClose}>
          Close
        </button>
      </header>
      <p className="d-muted d-small">
        Up to {formatMoney(left, ccy)}. It goes back to the card with the next clearing and is
        deducted from your next payout. Our fee on the payment is not returned.
      </p>
      <label htmlFor="refund-amount">Amount ({ccy})</label>
      <input
        id="refund-amount"
        inputMode="decimal"
        autoComplete="off"
        value={amount}
        onChange={(e) => setAmount(e.target.value)}
      />
      {error && (
        <p className="d-error" role="alert">
          {error}
        </p>
      )}
      <button type="submit" disabled={busy || !valid}>
        {busy ? "Refunding…" : `Refund ${minor !== null ? formatMoney(minor, ccy) : ""}`}
      </button>
    </form>
  );
}

function Refunds({ refunds }: { refunds: Refund[] }) {
  if (refunds.length === 0) return <p className="d-empty">No refunds yet.</p>;
  return (
    <table className="d-table">
      <thead>
        <tr>
          <th>When</th>
          <th>Payment</th>
          <th className="d-num">Amount</th>
          <th>Status</th>
        </tr>
      </thead>
      <tbody>
        {refunds.map((r) => {
          const state = refundState(r);
          return (
            <tr key={r.id}>
              <td>{formatTime(r.createdAt)}</td>
              <td className="d-mono">{r.paymentId.slice(0, 12)}…</td>
              <td className="d-num">−{formatMoney(r.amount.amountMinor, r.amount.currency)}</td>
              <td>
                <span className={`d-badge d-${state.tone}`}>{state.label}</span>
                {state.hint && <span className="d-muted d-small"> {state.hint}</span>}
              </td>
            </tr>
          );
        })}
      </tbody>
    </table>
  );
}

function Payouts({
  payouts,
  api,
  open,
  onOpen,
}: {
  payouts: Payout[];
  api: MerchantApi;
  open: Payout | null;
  onOpen: (p: Payout | null) => void;
}) {
  const [error, setError] = useState<string | null>(null);
  if (payouts.length === 0)
    return (
      <p className="d-empty">
        No payouts yet. Payments are paid out once the card network settles them.
      </p>
    );

  const show = async (p: Payout) => {
    try {
      setError(null);
      onOpen(await api.payout(p.id));
    } catch {
      setError("Couldn't load that payout.");
    }
  };

  return (
    <div className="d-split">
      <table className="d-table">
        <thead>
          <tr>
            <th>Settled</th>
            <th>Payments</th>
            <th className="d-num">Amount</th>
            <th>Status</th>
          </tr>
        </thead>
        <tbody>
          {payouts.map((p) => (
            <tr key={p.id} className={open?.id === p.id ? "d-selected" : undefined}>
              <td>
                <button type="button" className="d-link" onClick={() => void show(p)}>
                  {formatDate(p.businessDate)}
                </button>
              </td>
              <td>{p.paymentCount}</td>
              <td className="d-num">{formatMoney(p.amount.amountMinor, p.amount.currency)}</td>
              <td>
                <span className="d-badge d-ok">Paid</span>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      {error && (
        <p className="d-error" role="alert">
          {error}
        </p>
      )}
      {open && <PayoutDetail payout={open} onClose={() => onOpen(null)} />}
    </div>
  );
}

function PayoutDetail({ payout, onClose }: { payout: Payout; onClose: () => void }) {
  const ccy = payout.amount.currency;
  const lines = payout.payments ?? [];
  const refunds = payout.refunds ?? [];
  const fees = lines.reduce((sum, l) => sum + l.fee.amountMinor, 0);
  const gross =
    lines.reduce((sum, l) => sum + l.amount.amountMinor, 0) -
    refunds.reduce((sum, r) => sum + r.amount.amountMinor, 0);
  return (
    <section className="d-card d-detail" aria-label="Payout">
      <header className="d-detail-head">
        <h2>
          {formatMoney(payout.amount.amountMinor, ccy)} on {formatDate(payout.businessDate)}
        </h2>
        <button type="button" className="d-ghost" onClick={onClose}>
          Close
        </button>
      </header>
      <p className="d-muted d-small">Settlement report {payout.settlementReportId}</p>
      <table className="d-table">
        <thead>
          <tr>
            <th>Payment</th>
            <th className="d-num">Settled</th>
            <th className="d-num">Fee</th>
            <th className="d-num">Net</th>
          </tr>
        </thead>
        <tbody>
          {lines.map((l) => (
            <tr key={l.paymentId}>
              <td className="d-mono">{l.paymentId.slice(0, 12)}…</td>
              <td className="d-num">{formatMoney(l.amount.amountMinor, ccy)}</td>
              <td className="d-num">−{formatMoney(l.fee.amountMinor, ccy)}</td>
              <td className="d-num">{formatMoney(l.net.amountMinor, ccy)}</td>
            </tr>
          ))}
          {refunds.map((r) => (
            <tr key={r.refundId}>
              <td className="d-mono">Refund of {r.paymentId.slice(0, 12)}…</td>
              <td className="d-num">−{formatMoney(r.amount.amountMinor, ccy)}</td>
              <td className="d-num">—</td>
              <td className="d-num">−{formatMoney(r.amount.amountMinor, ccy)}</td>
            </tr>
          ))}
        </tbody>
        <tfoot>
          {payout.carriedOver && (
            <tr>
              <td>Owed from earlier refunds</td>
              <td />
              <td />
              <td className="d-num">−{formatMoney(payout.carriedOver.amountMinor, ccy)}</td>
            </tr>
          )}
          <tr>
            <td>Total</td>
            <td className="d-num">{formatMoney(gross, ccy)}</td>
            <td className="d-num">−{formatMoney(fees, ccy)}</td>
            <td className="d-num">{formatMoney(payout.amount.amountMinor, ccy)}</td>
          </tr>
        </tfoot>
      </table>
    </section>
  );
}
