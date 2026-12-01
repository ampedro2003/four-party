import { useState } from "react";
import { Link } from "react-router";
import type { User } from "../api/client";
import { useAccounts, useTransactions } from "../api/queries";
import { ActivityList } from "../ui/Activity";
import { Balance } from "../ui/Amount";
import { Button, Icon, Logo, Notice, Screen, Skeleton, ui } from "../ui/components";
import { AddMoneySheet } from "./AddMoneySheet";
import h from "./home.module.css";

export function initials(user: User): string {
  return (user.firstName.charAt(0) + user.lastName.charAt(0)).toUpperCase();
}

export function Home({ user }: { user: User }) {
  const accounts = useAccounts();
  const main = accounts.data?.data[0];
  const activity = useTransactions(main?.id);
  const [adding, setAdding] = useState(false);

  return (
    <Screen label="Home">
      <header className={ui.topBar}>
        <Link to="/profile" className={h.avatar} aria-label="Your profile">
          {initials(user)}
        </Link>
        <span className={ui.grow} />
        <Logo />
      </header>

      <section className={h.hero} aria-label="Balance">
        <p className={ui.label}>Main · {main?.currency ?? "EUR"}</p>
        {main ? <Balance money={main.balance} /> : <Skeleton width="60%" height="3.3rem" />}
        <div className={h.actions}>
          <button
            type="button"
            className={h.action}
            onClick={() => setAdding(true)}
            disabled={!main}
          >
            <span className={h.actionIcon}>
              <Icon name="plus" />
            </span>
            Add money
          </button>
          <Link to="/account" className={h.action}>
            <span className={h.actionIcon}>
              <Icon name="card" />
            </span>
            Details
          </Link>
        </div>
      </section>

      <section aria-label="Recent activity" className={ui.stack}>
        <h2 className={ui.topBarTitle}>Recent activity</h2>
        {accounts.isError || activity.isError ? (
          <Notice>Couldn't load your account. Pull to refresh or try again.</Notice>
        ) : !activity.data ? (
          <div className={ui.stack}>
            <Skeleton width="100%" height="64px" />
            <Skeleton width="100%" height="64px" />
          </div>
        ) : activity.data.data.length === 0 ? (
          <div className={h.empty}>
            <p>Add money to get started</p>
            <p className={ui.hint}>Top-ups show up here the moment they land.</p>
            <Button variant="primary" full={false} onClick={() => setAdding(true)}>
              Add money
            </Button>
          </div>
        ) : (
          <ActivityList transactions={activity.data.data} />
        )}
      </section>

      {main && (
        <AddMoneySheet
          open={adding}
          onOpenChange={setAdding}
          accountId={main.id}
          currency={main.currency}
        />
      )}
    </Screen>
  );
}
