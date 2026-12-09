import { type FormEvent, useCallback, useEffect, useState } from "react";
import {
  ApiError,
  type Dispute,
  type Merchant,
  type MerchantApi,
  merchantApi,
  type Payment,
  type Payout,
  type Refund,
} from "./api/client";
import {
  DISPUTE_REASONS,
  disputeState,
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

type Data = {
  merchant: Merchant;
  payments: Payment[];
  payouts: Payout[];
  refunds: Refund[];
  disputes: Dispute[];
};

function Dashboard({ api, onSignOut }: { api: MerchantApi; onSignOut: () => void }) {
  const [data, setData] = useState<Data | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [tab, setTab] = useState<"payments" | "refunds" | "payouts" | "disputes">("payments");
  const [openPayout, setOpenPayout] = useState<Payout | null>(null);

  const load = useCallback(async () => {
    try {
      const [merchant, payments, payouts, refunds, disputes] = await Promise.all([
        api.merchant(),
        api.payments(),
        api.payouts(),
        api.refunds(),
        api.disputes(),
      ]);
      setData({ merchant, payments, payouts, refunds, disputes });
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
  const waiting = data.disputes.filter((d) => disputeState(d).yourMove).length;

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
        <button type="button" aria-pressed={tab === "disputes"} onClick={() => setTab("disputes")}>
          Disputes
          {waiting > 0 && <span className="d-count"> {waiting}</span>}
        </button>
      </nav>

      {tab === "payments" && <Payments payments={data.payments} api={api} onRefunded={load} />}
      {tab === "refunds" && <Refunds refunds={data.refunds} />}
      {tab === "payouts" && (
        <Payouts payouts={data.payouts} api={api} open={openPayout} onOpen={setOpenPayout} />
      )}
      {tab === "disputes" && <Disputes disputes={data.disputes} api={api} onAnswered={load} />}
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
  const disputes = payout.disputes ?? [];
  const fees = lines.reduce((sum, l) => sum + l.fee.amountMinor, 0);
  const gross =
    lines.reduce((sum, l) => sum + l.amount.amountMinor, 0) -
    refunds.reduce((sum, r) => sum + r.amount.amountMinor, 0) +
    disputes.reduce((sum, d) => sum + d.amount.amountMinor, 0);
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
          {disputes.map((d) => (
            <tr key={`${d.disputeId}-${d.type}`}>
              <td className="d-mono">
                {DISPUTE_STEPS[d.type] ?? d.type} of {d.paymentId.slice(0, 12)}…
              </td>
              <td className="d-num">{signed(d.amount.amountMinor, ccy)}</td>
              <td className="d-num">—</td>
              <td className="d-num">{signed(d.amount.amountMinor, ccy)}</td>
            </tr>
          ))}
        </tbody>
        <tfoot>
          {payout.carriedOver && (
            <tr>
              <td>Owed from earlier refunds and disputes</td>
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

const DISPUTE_STEPS: Record<string, string> = {
  CHARGEBACK: "Chargeback",
  REPRESENTMENT: "Returned after your evidence",
  ARBITRATION: "Network ruled for cardholder",
};

function signed(amountMinor: number, ccy: string): string {
  return amountMinor < 0 ? `−${formatMoney(-amountMinor, ccy)}` : formatMoney(amountMinor, ccy);
}

const DISPUTE_ERRORS: Record<string, string> = {
  INVALID_TRANSITION: "This dispute has moved on, or its deadline passed. Refresh to see it.",
  NETWORK_UNAVAILABLE: "The card network didn't answer. Try again: answering twice is safe.",
  VALIDATION_FAILED: "Describe your evidence (up to 4,000 characters).",
};

/** Disputes, newest first; the ones waiting on the merchant can be answered here. */
function Disputes({
  disputes,
  api,
  onAnswered,
}: {
  disputes: Dispute[];
  api: MerchantApi;
  onAnswered: () => Promise<void>;
}) {
  const [answering, setAnswering] = useState<Dispute | null>(null);
  if (disputes.length === 0) return <p className="d-empty">No disputes. Long may it last.</p>;
  return (
    <>
      <table className="d-table">
        <thead>
          <tr>
            <th>Opened</th>
            <th>Payment</th>
            <th>Reason</th>
            <th className="d-num">Amount</th>
            <th>Status</th>
            <th />
          </tr>
        </thead>
        <tbody>
          {disputes.map((d) => {
            const state = disputeState(d);
            return (
              <tr key={d.id}>
                <td>{formatTime(d.createdAt)}</td>
                <td className="d-mono">{d.paymentId.slice(0, 12)}…</td>
                <td>{DISPUTE_REASONS[d.reasonCode] ?? d.reasonCode}</td>
                <td className="d-num">{formatMoney(d.amount.amountMinor, d.amount.currency)}</td>
                <td>
                  <span className={`d-badge d-${state.tone}`}>{state.label}</span>
                  {d.respondBy && (
                    <span className="d-muted d-small"> by {formatTime(d.respondBy)}</span>
                  )}
                </td>
                <td>
                  {state.yourMove && (
                    <button type="button" className="d-ghost" onClick={() => setAnswering(d)}>
                      Answer
                    </button>
                  )}
                </td>
              </tr>
            );
          })}
        </tbody>
      </table>
      {answering && (
        <DisputeAnswer
          key={answering.id}
          dispute={answering}
          api={api}
          onClose={() => setAnswering(null)}
          onAnswered={async () => {
            setAnswering(null);
            await onAnswered();
          }}
        />
      )}
    </>
  );
}

function DisputeAnswer({
  dispute,
  api,
  onClose,
  onAnswered,
}: {
  dispute: Dispute;
  api: MerchantApi;
  onClose: () => void;
  onAnswered: () => Promise<void>;
}) {
  const ccy = dispute.amount.currency;
  const [evidence, setEvidence] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [idempotencyKey] = useState(() => crypto.randomUUID());

  const answer = async (send: () => Promise<unknown>) => {
    setBusy(true);
    setError(null);
    try {
      await send();
      await onAnswered();
    } catch (err) {
      setError(
        (err instanceof ApiError && DISPUTE_ERRORS[err.code]) || "Couldn't send that. Try again.",
      );
      setBusy(false);
    }
  };

  return (
    <form
      className="d-card d-detail"
      aria-label="Answer dispute"
      onSubmit={(e: FormEvent) => {
        e.preventDefault();
        if (evidence.trim())
          void answer(() => api.representDispute(dispute.id, evidence.trim(), idempotencyKey));
      }}
    >
      <header className="d-detail-head">
        <h2>
          {formatMoney(dispute.amount.amountMinor, ccy)} ·{" "}
          {DISPUTE_REASONS[dispute.reasonCode] ?? dispute.reasonCode}
        </h2>
        <button type="button" className="d-ghost" onClick={onClose}>
          Close
        </button>
      </header>
      {dispute.note && (
        <p className="d-muted d-small">The cardholder's bank says: {dispute.note}</p>
      )}
      <p className="d-muted d-small">
        The amount was taken back from your payouts. Send evidence that the payment was right (a
        receipt, a delivery note) and it comes back unless the cardholder's bank contests it again.
        If you don't answer by the deadline, the cardholder keeps it.
      </p>
      <label htmlFor="dispute-evidence">Evidence</label>
      <textarea
        id="dispute-evidence"
        rows={4}
        maxLength={4000}
        value={evidence}
        onChange={(e) => setEvidence(e.target.value)}
      />
      {error && (
        <p className="d-error" role="alert">
          {error}
        </p>
      )}
      <div className="d-actions">
        <button type="submit" disabled={busy || !evidence.trim()}>
          {busy ? "Sending…" : "Send evidence"}
        </button>
        <button
          type="button"
          className="d-ghost"
          disabled={busy}
          onClick={() => void answer(() => api.acceptDispute(dispute.id, idempotencyKey))}
        >
          Accept the chargeback
        </button>
      </div>
    </form>
  );
}
