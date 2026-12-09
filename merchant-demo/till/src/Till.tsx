import { useEffect, useState } from "react";
import { type ApiError, createSession, getMerchant } from "./api/client";
import { type Basket, change, load, save, total, withKey } from "./basket";
import { CATALOGUE, formatMoney } from "./catalogue";

type Props = { navigate: (url: string) => void };

/** The till (D1 design): pick items, then hand the total over to the processor's terminal. */
export function Till({ navigate }: Props) {
  const [basket, setBasket] = useState<Basket>(() => load());
  const [shop, setShop] = useState("Coffee Corner");
  const [charging, setCharging] = useState(false);
  // In the shop (the terminal) or an online order (the hosted checkout, ADR 0042).
  const [online, setOnline] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => save(basket), [basket]);
  useEffect(() => {
    getMerchant()
      .then((merchant) => setShop(merchant.name))
      .catch(() => {}); // the name is decoration; the till works without it
  }, []);

  const amount = total(basket);
  const lines = CATALOGUE.filter((item) => basket.lines[item.id]);

  function edit(itemId: string, by: number) {
    setError(null);
    setBasket((current) => change(current, itemId, by));
  }

  async function charge() {
    const keyed = withKey(basket);
    setBasket(keyed);
    save(keyed); // before the call, so a reload or second press replays the same session
    setCharging(true);
    setError(null);
    try {
      const session = await createSession(
        amount,
        keyed.orderKey as string,
        `${window.location.origin}/done`,
        online,
      );
      navigate(session.url);
    } catch (e) {
      setError(chargeError(e as ApiError));
      setCharging(false);
    }
  }

  return (
    <main className="till">
      <header className="till-header">
        <h1>{shop}</h1>
        <p className="till-muted">Till</p>
        <fieldset className="till-channel">
          <legend className="till-visually-hidden">Where the customer pays</legend>
          {[
            { value: false, label: "In the shop" },
            { value: true, label: "Online order" },
          ].map((option) => (
            <label key={option.label} className={online === option.value ? "on" : undefined}>
              <input
                type="radio"
                name="channel"
                checked={online === option.value}
                onChange={() => {
                  setOnline(option.value);
                  // Another kind of session is another request: it needs its own key.
                  setBasket((current) => ({ ...current, orderKey: null }));
                }}
              />
              {option.label}
            </label>
          ))}
        </fieldset>
      </header>

      <section className="till-items" aria-label="Menu">
        {CATALOGUE.map((item) => (
          <button
            key={item.id}
            type="button"
            className="till-item"
            aria-label={`Add ${item.name}, ${formatMoney(item.priceMinor)}`}
            onClick={() => edit(item.id, 1)}
          >
            <span className="till-emoji" aria-hidden="true">
              {item.emoji}
            </span>
            <span className="till-item-name">{item.name}</span>
            <span className="till-muted">{formatMoney(item.priceMinor)}</span>
          </button>
        ))}
      </section>

      <section className="till-basket" aria-label="Order">
        {lines.length === 0 ? (
          <p className="till-muted">Nothing in the order yet.</p>
        ) : (
          <ul>
            {lines.map((item) => (
              <li key={item.id}>
                <span>{item.name}</span>
                <span className="till-qty">
                  <button
                    type="button"
                    aria-label={`Remove one ${item.name}`}
                    onClick={() => edit(item.id, -1)}
                  >
                    −
                  </button>
                  <span data-testid={`qty-${item.id}`}>{basket.lines[item.id]}</span>
                  <button
                    type="button"
                    aria-label={`Add one ${item.name}`}
                    onClick={() => edit(item.id, 1)}
                  >
                    +
                  </button>
                </span>
                <span>{formatMoney(item.priceMinor * (basket.lines[item.id] ?? 0))}</span>
              </li>
            ))}
          </ul>
        )}
        <p className="till-total">
          <span>Total</span>
          <strong data-testid="total">{formatMoney(amount)}</strong>
        </p>
        {error && (
          <p className="till-error" role="alert">
            {error}
          </p>
        )}
        <button
          type="button"
          className="till-charge"
          disabled={amount === 0 || charging}
          onClick={charge}
        >
          {charging
            ? online
              ? "Opening the checkout…"
              : "Opening the terminal…"
            : `${online ? "Check out" : "Charge"} ${formatMoney(amount)}`}
        </button>
      </section>
    </main>
  );
}

function chargeError(error: ApiError): string {
  switch (error.code) {
    case "NETWORK":
      return "The payment service didn't answer. Try again.";
    case "UNAUTHORIZED":
      return "The till's API key was refused. Check MERCHANT_API_KEY.";
    default:
      return "The payment couldn't be started. Try again.";
  }
}
