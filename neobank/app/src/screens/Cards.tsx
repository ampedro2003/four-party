import { type FormEvent, useEffect, useState } from "react";
import { Link, useNavigate, useParams } from "react-router";
import { useAttempt } from "../api/attempts";
import type { IssuedCard, MerchantCategory, RevealedCard } from "../api/client";
import { messageFor } from "../api/messages";
import {
  useCancelCard,
  useCards,
  useIssueCard,
  useRevealCard,
  useUpdateCard,
} from "../api/queries";
import { formatMoney, parseAmount, toInputText } from "../money/money";
import { Button, Field, Icon, Notice, Screen, Sheet, Skeleton, TopBar, ui } from "../ui/components";
import c from "./cards.module.css";

const MAX_CARDS = 3;
/** How long revealed details stay on screen (N3 design). */
export const REVEAL_MS = 30_000;

export const CATEGORIES: { value: MerchantCategory; label: string }[] = [
  { value: "GAMBLING", label: "Gambling" },
  { value: "CRYPTO", label: "Crypto" },
  { value: "ADULT", label: "Adult" },
  { value: "CASH", label: "Cash (ATMs)" },
  { value: "TRAVEL", label: "Travel" },
  { value: "ONLINE", label: "Online" },
];

const two = (n: number) => String(n).padStart(2, "0");
export const groupInFours = (number: string) => number.replace(/(\d{4})(?=\d)/g, "$1 ");

/** A card drawn as a card. With `revealed`, it shows the full number, expiry and code. */
function CardFace({
  card,
  revealed,
  index = 0,
}: {
  card: IssuedCard;
  revealed?: RevealedCard;
  index?: number;
}) {
  const frozen = card.status === "FROZEN";
  return (
    <div
      className={[c.card, frozen ? c.frozen : ""].join(" ")}
      style={{ "--i": index } as React.CSSProperties}
    >
      <div className={c.top}>
        <span>{card.name}</span>
        {frozen ? (
          <span className={c.badge}>
            <Icon name="snowflake" size={14} />
            Frozen
          </span>
        ) : (
          <span>Cais</span>
        )}
      </div>
      <div className={c.secret}>
        <span className={c.number}>
          {revealed ? groupInFours(revealed.number) : `•••• •••• •••• ${card.last4}`}
        </span>
        {revealed && <CopyButton text={revealed.number} label="Copy card number" />}
      </div>
      <div className={c.bottom}>
        <span>
          {two(card.expMonth)}/{String(card.expYear).slice(-2)}
        </span>
        {revealed ? (
          <span className={c.secret}>
            CVV <strong>{revealed.cvv}</strong>
            <CopyButton text={revealed.cvv} label="Copy security code" />
          </span>
        ) : (
          <span>VISA</span>
        )}
      </div>
    </div>
  );
}

function CopyButton({ text, label }: { text: string; label: string }) {
  const [done, setDone] = useState(false);
  return (
    <button
      type="button"
      className={c.copy}
      aria-label={done ? "Copied" : label}
      onClick={() => {
        void navigator.clipboard?.writeText(text);
        setDone(true);
        setTimeout(() => setDone(false), 1500);
      }}
    >
      <Icon name={done ? "check" : "copy"} size={16} />
    </button>
  );
}

/** The list of the user's cards, and "New card". */
export function Cards() {
  const cards = useCards();
  const [issuing, setIssuing] = useState(false);
  const list = cards.data?.data ?? [];
  return (
    <Screen label="Cards">
      <TopBar title="Cards" />
      {cards.isError ? (
        <Notice>Couldn't load your cards. Try again.</Notice>
      ) : !cards.data ? (
        <Skeleton width="100%" height="200px" />
      ) : list.length === 0 ? (
        <div className={ui.stack} style={{ textAlign: "center" }}>
          <p>No cards yet</p>
          <p className={ui.hint}>A virtual debit card spends straight from your main account.</p>
        </div>
      ) : (
        <ul className={c.list}>
          {list.map((card, i) => (
            <li key={card.id}>
              <Link
                to={`/cards/${card.id}`}
                className={c.cardLink}
                aria-label={`${card.name}, ending ${card.last4}`}
              >
                <CardFace card={card} index={i} />
              </Link>
            </li>
          ))}
        </ul>
      )}
      <div className={ui.footer}>
        {list.length >= MAX_CARDS ? (
          <p className={ui.hint}>You have {MAX_CARDS} cards, the most you can have.</p>
        ) : (
          <Button variant="primary" onClick={() => setIssuing(true)} disabled={!cards.data}>
            <Icon name="plus" size={20} />
            New card
          </Button>
        )}
      </div>
      <IssueSheet open={issuing} onOpenChange={setIssuing} />
    </Screen>
  );
}

function IssueSheet({ open, onOpenChange }: { open: boolean; onOpenChange: (o: boolean) => void }) {
  const navigate = useNavigate();
  const [name, setName] = useState("");
  const [error, setError] = useState<string>();
  const issue = useIssueCard();
  const attempt = useAttempt<{ name: string }>("issue-card");
  const locked = attempt.ambiguous;
  const shownName = locked ? (attempt.attempt?.body.name ?? name) : name;

  const submit = (event: FormEvent) => {
    event.preventDefault();
    const trimmed = shownName.trim();
    if (trimmed.length < 1 || trimmed.length > 30)
      return setError("Give it a name, up to 30 characters.");
    setError(undefined);
    const current = attempt.begin({ name: trimmed });
    issue.mutate(
      { name: current.body.name, idempotencyKey: current.key },
      {
        onSuccess: (card) => {
          attempt.clear();
          setName("");
          onOpenChange(false);
          navigate(`/cards/${card.id}`);
        },
        onError: (e) => {
          attempt.failed(current, e);
          setError(messageFor(e));
        },
      },
    );
  };

  return (
    <Sheet open={open} onOpenChange={onOpenChange} title="New card">
      <form className={ui.stack} onSubmit={submit} noValidate>
        <Field
          label="Name"
          hint="For example Online shopping"
          value={shownName}
          maxLength={30}
          readOnly={locked}
          onChange={(e) => setName(e.target.value)}
          error={error}
          autoFocus
        />
        <Button variant="primary" type="submit" busy={issue.isPending}>
          {locked ? "Try again" : "Create card"}
        </Button>
      </form>
    </Sheet>
  );
}

/** One card: reveal, freeze, limits, categories, cancel. */
export function CardDetails() {
  const { cardId = "" } = useParams();
  const cards = useCards();
  const card = cards.data?.data.find((it) => it.id === cardId);

  if (cards.data && !card) {
    return (
      <Screen label="Card">
        <TopBar title="Card" />
        <Notice>This card isn't available any more.</Notice>
        <Link to="/cards" className={[ui.button].join(" ")}>
          Back to cards
        </Link>
      </Screen>
    );
  }
  if (!card) {
    return (
      <Screen label="Card">
        <TopBar title="Card" />
        {cards.isError ? (
          <Notice>Couldn't load this card.</Notice>
        ) : (
          <Skeleton width="100%" height="200px" />
        )}
      </Screen>
    );
  }
  return <CardSettings key={card.id} card={card} />;
}

function CardSettings({ card }: { card: IssuedCard }) {
  const navigate = useNavigate();
  const update = useUpdateCard(card.id);
  const cancel = useCancelCard(card.id);
  const reveal = useRevealCard(card.id);
  const [revealed, setRevealed] = useState<RevealedCard>();
  const [error, setError] = useState<string>();
  const [confirmCancel, setConfirmCancel] = useState(false);
  const frozen = card.status === "FROZEN";

  // Revealed details disappear on their own, and when leaving the screen (state goes with it).
  useEffect(() => {
    if (!revealed) return;
    const timer = setTimeout(() => setRevealed(undefined), REVEAL_MS);
    return () => clearTimeout(timer);
  }, [revealed]);

  const onError = (e: unknown) => setError(messageFor(e));

  return (
    <Screen label={card.name}>
      <TopBar title={card.name} />
      <CardFace card={card} revealed={revealed} />
      {error && <Notice>{error}</Notice>}
      <div className={ui.stack}>
        <Button
          busy={reveal.isPending}
          disabled={frozen}
          onClick={() => {
            if (revealed) return setRevealed(undefined);
            setError(undefined);
            reveal.mutate(undefined, { onSuccess: setRevealed, onError });
          }}
        >
          <Icon name="eye" size={20} />
          {revealed ? "Hide details" : "Show details"}
        </Button>
        {revealed && <p className={ui.hint}>Hidden again in 30 seconds.</p>}
        <Button
          busy={update.isPending && update.variables?.status !== undefined}
          aria-pressed={frozen}
          onClick={() => {
            setError(undefined);
            setRevealed(undefined);
            update.mutate({ status: frozen ? "ACTIVE" : "FROZEN" }, { onError });
          }}
        >
          <Icon name="snowflake" size={20} />
          {frozen ? "Unfreeze card" : "Freeze card"}
        </Button>
        {frozen && (
          <p className={ui.hint}>Every payment with this card is declined while it's frozen.</p>
        )}
      </div>

      <Limits card={card} />
      <Categories card={card} />

      <div className={ui.footer}>
        <Button variant="ghost" onClick={() => setConfirmCancel(true)}>
          <Icon name="trash" size={20} />
          Cancel card
        </Button>
      </div>
      <Sheet open={confirmCancel} onOpenChange={setConfirmCancel} title="Cancel this card?">
        <p className={ui.lead}>
          {card.name} (•••• {card.last4}) stops working for good. You can create a new card
          afterwards.
        </p>
        <Button
          variant="primary"
          busy={cancel.isPending}
          onClick={() =>
            cancel.mutate(undefined, {
              onSuccess: () => navigate("/cards", { replace: true }),
              onError: (e) => {
                setConfirmCancel(false);
                onError(e);
              },
            })
          }
        >
          Cancel card
        </Button>
        <Button variant="ghost" onClick={() => setConfirmCancel(false)}>
          Keep it
        </Button>
      </Sheet>
    </Screen>
  );
}

function Limits({ card }: { card: IssuedCard }) {
  const { currency } = card.limits;
  const update = useUpdateCard(card.id);
  const [perPayment, setPerPayment] = useState(toInputText(card.limits.perPaymentMinor, currency));
  const [daily, setDaily] = useState(toInputText(card.limits.dailyMinor, currency));
  const [error, setError] = useState<string>();
  const [saved, setSaved] = useState(false);

  const save = (event: FormEvent) => {
    event.preventDefault();
    const a = parseAmount(perPayment, currency);
    const b = parseAmount(daily, currency);
    if (!a.ok || !b.ok) return setError("Enter amounts like 250 or 250.00.");
    if (a.amountMinor > b.amountMinor)
      return setError("The daily limit can't be lower than the per-payment limit.");
    setError(undefined);
    update.mutate(
      { limits: { perPaymentMinor: a.amountMinor, dailyMinor: b.amountMinor } },
      { onSuccess: () => setSaved(true), onError: (e) => setError(messageFor(e)) },
    );
  };

  return (
    <section aria-label="Limits" className={ui.stack}>
      <h2 className={ui.topBarTitle}>Limits</h2>
      <p className={ui.hint}>
        Now {formatMoney({ amountMinor: card.limits.perPaymentMinor, currency })} per payment,{" "}
        {formatMoney({ amountMinor: card.limits.dailyMinor, currency })} a day.
      </p>
      <form className={ui.stack} onSubmit={save} noValidate>
        <div className={c.limits}>
          <Field
            label="Per payment (€)"
            inputMode="decimal"
            value={perPayment}
            onChange={(e) => {
              setSaved(false);
              setPerPayment(e.target.value);
            }}
          />
          <Field
            label="Per day (€)"
            inputMode="decimal"
            value={daily}
            onChange={(e) => {
              setSaved(false);
              setDaily(e.target.value);
            }}
          />
        </div>
        {error && <Notice>{error}</Notice>}
        <Button type="submit" busy={update.isPending}>
          {saved ? "Saved" : "Save limits"}
        </Button>
      </form>
    </section>
  );
}

function Categories({ card }: { card: IssuedCard }) {
  const update = useUpdateCard(card.id);
  const [error, setError] = useState<string>();
  const blocked = new Set(card.blockedCategories);
  return (
    <section aria-label="Blocked categories" className={ui.stack}>
      <h2 className={ui.topBarTitle}>Block payments to</h2>
      <div className={c.categories}>
        {CATEGORIES.map(({ value, label }) => (
          <button
            key={value}
            type="button"
            className={ui.chipButton}
            aria-pressed={blocked.has(value)}
            onClick={() => {
              const next = new Set(blocked);
              if (next.has(value)) next.delete(value);
              else next.add(value);
              setError(undefined);
              update.mutate(
                { blockedCategories: CATEGORIES.map((it) => it.value).filter((v) => next.has(v)) },
                { onError: (e) => setError(messageFor(e)) },
              );
            }}
          >
            {label}
          </button>
        ))}
      </div>
      {error && <Notice>{error}</Notice>}
    </section>
  );
}
