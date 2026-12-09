import { Link } from "react-router";
import type { User } from "../api/client";
import { mainAccount, useAccounts, useTransactions } from "../api/queries";
import { ActivityList } from "../ui/Activity";
import { Balance } from "../ui/Amount";
import { EmptyIllustration, Icon, Logo, Notice, Screen, Skeleton, ui } from "../ui/components";
import h from "./home.module.css";

export function initials(user: User): string {
  return (user.firstName.charAt(0) + user.lastName.charAt(0)).toUpperCase();
}

export function Home({ user }: { user: User }) {
  const accounts = useAccounts({ live: true });
  const main = mainAccount(accounts.data?.data);
  const activity = useTransactions(main?.id, { live: true });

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
        <Link to="/account" className={[ui.label, h.detailsLink].join(" ")}>
          Main · {main?.currency ?? "EUR"} · Details
          <Icon name="chevron" size={14} />
        </Link>
        {main ? <Balance money={main.balance} /> : <Skeleton width="60%" height="3.3rem" />}
        <nav className={h.actions} aria-label="Move money">
          <Link to="/add" className={h.action} aria-disabled={!main}>
            <span className={h.actionIcon}>
              <Icon name="plus" />
            </span>
            Add
          </Link>
          <Link to="/send" className={h.action}>
            <span className={h.actionIcon}>
              <Icon name="send" />
            </span>
            Send
          </Link>
          <Link to="/withdraw" className={h.action}>
            <span className={h.actionIcon}>
              <Icon name="arrowOut" />
            </span>
            Withdraw
          </Link>
          <Link to="/currencies" className={h.action}>
            <span className={h.actionIcon}>
              <Icon name="arrowIn" />
            </span>
            Currencies
          </Link>
          <Link to="/invest" className={h.action}>
            <span className={h.actionIcon}>
              <Icon name="arrowOut" />
            </span>
            Invest
          </Link>
          <Link to="/cards" className={h.action}>
            <span className={h.actionIcon}>
              <Icon name="card" />
            </span>
            Cards
          </Link>
        </nav>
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
            <EmptyIllustration />
            <p>Add money to get started</p>
            <p className={ui.hint}>
              From a card or a bank transfer. It shows up here the moment it lands.
            </p>
            <Link to="/add" className={[ui.button, ui.primary].join(" ")}>
              Add money
            </Link>
          </div>
        ) : (
          <ActivityList transactions={activity.data.data} />
        )}
      </section>
    </Screen>
  );
}
