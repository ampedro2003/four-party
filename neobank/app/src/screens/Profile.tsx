import { useQueryClient } from "@tanstack/react-query";
import { Link } from "react-router";
import type { User } from "../api/client";
import { messageFor } from "../api/messages";
import {
  useBankAccounts,
  useFundingCards,
  useRemoveBankAccount,
  useRemoveFundingCard,
} from "../api/queries";
import { session } from "../session/session";
import { Button, Icon, Notice, Screen, TopBar, ui } from "../ui/components";
import { cardLabel } from "./AddMoney";
import { initials } from "./Home";
import h from "./home.module.css";

const since = new Intl.DateTimeFormat("en-GB", { month: "long", year: "numeric" });

export function Profile({ user }: { user: User }) {
  const queryClient = useQueryClient();
  return (
    <Screen label="Profile">
      <TopBar title="Profile" />
      <div className={ui.stack} style={{ alignItems: "center", textAlign: "center" }}>
        <span className={h.avatar} style={{ width: 72, height: 72, fontSize: "1.5rem" }}>
          {initials(user)}
        </span>
        <h2 className={ui.title}>
          {user.firstName} {user.lastName}
        </h2>
        <p className={ui.lead}>Customer since {since.format(new Date(user.createdAt))}</p>
      </div>
      <ul className={ui.card} style={{ listStyle: "none", margin: 0 }}>
        <li className={ui.row}>
          <span className={ui.rowMain}>
            <span className={ui.rowSub}>Email</span>
            <span>{user.email}</span>
          </span>
        </li>
        <li className={ui.row}>
          <span className={ui.rowMain}>
            <span className={ui.rowSub}>Status</span>
            <span>{user.status === "ACTIVE" ? "Verified" : user.status}</span>
          </span>
        </li>
      </ul>
      <Link to="/disputes" className={ui.hint}>
        Disputed card payments
      </Link>
      <LinkedCards />
      <LinkedBankAccounts />
      <div className={ui.footer}>
        <Button
          onClick={() => {
            session.logOut();
            queryClient.clear(); // nothing of this user stays in memory
          }}
        >
          <Icon name="logOut" size={20} />
          Log out
        </Button>
      </div>
    </Screen>
  );
}

/** Cards to top up from: listed with their expiry, removable (removing needs no confirmation key). */
function LinkedCards() {
  const cards = useFundingCards();
  const remove = useRemoveFundingCard();
  const list = cards.data?.data ?? [];
  return (
    <section aria-label="Cards" className={ui.stack}>
      <h2 className={ui.topBarTitle}>Cards</h2>
      {list.length > 0 && (
        <ul className={ui.card} style={{ listStyle: "none", margin: 0 }}>
          {list.map((card) => (
            <li key={card.id} className={ui.row}>
              <span className={ui.rowIcon}>
                <Icon name="card" size={18} />
              </span>
              <span className={ui.rowMain}>
                <span>{cardLabel(card)}</span>
                <span className={ui.rowSub}>
                  Expires {String(card.expMonth).padStart(2, "0")}/{String(card.expYear).slice(-2)}
                </span>
              </span>
              <button
                type="button"
                className={ui.iconButton}
                aria-label={`Remove ${cardLabel(card)}`}
                onClick={() => remove.mutate(card.id)}
              >
                <Icon name="trash" size={18} />
              </button>
            </li>
          ))}
        </ul>
      )}
      {remove.isError && <Notice>{messageFor(remove.error)}</Notice>}
      <Link to="/add" className={ui.hint}>
        {list.length ? "Add another card in Add money" : "No cards yet. Add one in Add money."}
      </Link>
    </section>
  );
}

function LinkedBankAccounts() {
  const accounts = useBankAccounts();
  const remove = useRemoveBankAccount();
  const list = accounts.data?.data ?? [];
  return (
    <section aria-label="Bank accounts" className={ui.stack}>
      <h2 className={ui.topBarTitle}>Bank accounts</h2>
      {list.length > 0 && (
        <ul className={ui.card} style={{ listStyle: "none", margin: 0 }}>
          {list.map((account) => (
            <li key={account.id} className={ui.row}>
              <span className={ui.rowIcon}>
                <Icon name="bank" size={18} />
              </span>
              <span className={ui.rowMain}>
                <span>{account.holderName}</span>
                <span className={ui.rowSub}>{account.iban}</span>
              </span>
              <button
                type="button"
                className={ui.iconButton}
                aria-label={`Remove bank account ending ${account.iban.slice(-4)}`}
                onClick={() => remove.mutate(account.id)}
              >
                <Icon name="trash" size={18} />
              </button>
            </li>
          ))}
        </ul>
      )}
      {remove.isError && <Notice>{messageFor(remove.error)}</Notice>}
      <Link to="/withdraw" className={ui.hint}>
        {list.length ? "Add another in Withdraw" : "No bank accounts yet. Add one in Withdraw."}
      </Link>
    </section>
  );
}
