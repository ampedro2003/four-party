import { useState } from "react";
import { Link } from "react-router";
import { useAttempt } from "../api/attempts";
import { messageFor } from "../api/messages";
import { useAccounts, useFxRates, useOpenAccount } from "../api/queries";
import { Amount } from "../ui/Amount";
import { Button, Icon, Notice, Screen, Sheet, Skeleton, TopBar, ui } from "../ui/components";

const NAMES: Record<string, string> = {
  EUR: "Euro",
  USD: "US dollar",
  GBP: "British pound",
  CHF: "Swiss franc",
  JPY: "Japanese yen",
};

export function currencyName(code: string): string {
  return NAMES[code] ?? code;
}

/**
 * Every account, one per currency (N7): balances, today's rate against the euro, opening another
 * currency, and the way to exchange between them.
 */
export function Currencies() {
  const accounts = useAccounts({ live: true });
  const rates = useFxRates();
  const [opening, setOpening] = useState(false);
  const held = new Set(accounts.data?.data.map((a) => a.currency) ?? []);
  const rateOf = (currency: string) =>
    rates.data?.data.find((r) => r.currency === currency)?.perEuro;
  const openable = (rates.data?.data ?? []).map((r) => r.currency).filter((c) => !held.has(c));

  return (
    <Screen label="Currencies">
      <TopBar title="Currencies" />
      {accounts.isError ? (
        <Notice>Couldn't load your accounts. Try again.</Notice>
      ) : !accounts.data ? (
        <Skeleton width="100%" height="64px" />
      ) : (
        <ul className={ui.card} style={{ listStyle: "none", margin: 0 }} aria-label="Your accounts">
          {accounts.data.data.map((account) => (
            <li key={account.id} className={ui.row}>
              <div className={ui.rowMain}>
                <p className={ui.title}>{currencyName(account.currency)}</p>
                <p className={ui.hint}>
                  {account.currency === "EUR"
                    ? "Main account"
                    : rateOf(account.currency)
                      ? `€1 = ${Number(rateOf(account.currency)).toFixed(4)} ${account.currency}`
                      : account.currency}
                </p>
              </div>
              <Amount money={account.balance} />
            </li>
          ))}
        </ul>
      )}
      <div className={ui.footer}>
        {(accounts.data?.data.length ?? 0) > 1 && (
          <Link to="/exchange" className={[ui.button, ui.primary, ui.full].join(" ")}>
            <Icon name="send" /> Exchange
          </Link>
        )}
        {openable.length > 0 && (
          <Button onClick={() => setOpening(true)}>
            <Icon name="plus" /> Open a currency account
          </Button>
        )}
      </div>
      <Sheet open={opening} onOpenChange={setOpening} title="Open an account in">
        <OpenAccount currencies={openable} onDone={() => setOpening(false)} />
      </Sheet>
    </Screen>
  );
}

function OpenAccount({ currencies, onDone }: { currencies: string[]; onDone: () => void }) {
  const open = useOpenAccount();
  const attempt = useAttempt<{ currency: string }>("open-account");

  const choose = (currency: string) => {
    const current = attempt.begin({ currency });
    open.mutate(
      { currency, idempotencyKey: current.key },
      {
        onSuccess: () => {
          attempt.clear();
          onDone();
        },
        onError: (failure) => attempt.failed(current, failure),
      },
    );
  };

  return (
    <div className={ui.stack}>
      {open.isError && <Notice>{messageFor(open.error)}</Notice>}
      {currencies.map((currency) => (
        <Button
          key={currency}
          busy={open.isPending && open.variables?.currency === currency}
          onClick={() => choose(currency)}
        >
          {currencyName(currency)} · {currency}
        </Button>
      ))}
      <p className={ui.hint}>Money reaches it by exchange from your other accounts.</p>
    </div>
  );
}
