import { Link } from "react-router";
import { useAssets, useHoldings } from "../api/queries";
import { formatMoney } from "../money/money";
import { Amount } from "../ui/Amount";
import { Icon, Notice, Screen, Skeleton, TopBar, ui } from "../ui/components";

const KINDS: Record<string, string> = { CRYPTO: "Crypto", METAL: "Metals", STOCK: "Stocks" };

/** Euros per unit as the API sends it (a decimal string), shown to the cent: display only. */
export function showPrice(price: string): string {
  return formatMoney({ amountMinor: Math.round(Number(price) * 100), currency: "EUR" });
}

/**
 * Investing (N8): what the user holds, valued now, and every asset Cais trades with its price. Prices
 * are mocked and move every minute; trading is on each asset's screen.
 */
export function Invest() {
  const assets = useAssets();
  const holdings = useHoldings();
  const held = new Map((holdings.data?.data ?? []).map((h) => [h.asset, h]));
  const total = (holdings.data?.data ?? []).reduce((sum, h) => sum + h.value.amountMinor, 0);
  const kinds = [...new Set((assets.data?.data ?? []).map((a) => a.kind))];

  return (
    <Screen label="Invest">
      <TopBar title="Invest" />
      <section className={ui.summary} aria-label="Your investments">
        <p className={ui.label}>Your investments</p>
        {holdings.data ? (
          <p className={ui.title}>{formatMoney({ amountMinor: total, currency: "EUR" })}</p>
        ) : (
          <Skeleton width="40%" height="2rem" />
        )}
        <p className={ui.hint}>Valued at today's market price. Prices here are simulated.</p>
      </section>
      {assets.isError ? (
        <Notice>Couldn't load prices. Try again.</Notice>
      ) : !assets.data ? (
        <Skeleton width="100%" height="64px" />
      ) : (
        kinds.map((kind) => (
          <section key={kind} className={ui.stack} aria-label={KINDS[kind] ?? kind}>
            <h2 className={ui.topBarTitle}>{KINDS[kind] ?? kind}</h2>
            <ul className={ui.card} style={{ listStyle: "none", margin: 0 }}>
              {assets.data.data
                .filter((a) => a.kind === kind)
                .map((asset) => {
                  const mine = held.get(asset.code);
                  return (
                    <li key={asset.code} className={ui.row}>
                      <Link
                        to={`/invest/${asset.code}`}
                        className={ui.rowMain}
                        aria-label={asset.name}
                      >
                        <span className={ui.title}>{asset.name}</span>
                        <span className={ui.hint}>
                          {mine ? `${mine.quantity} ${asset.code}` : asset.code}
                        </span>
                      </Link>
                      {mine ? <Amount money={mine.value} /> : <span>{showPrice(asset.price)}</span>}
                      <Icon name="chevron" size={16} />
                    </li>
                  );
                })}
            </ul>
          </section>
        ))
      )}
    </Screen>
  );
}
