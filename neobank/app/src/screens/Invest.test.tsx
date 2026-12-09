import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter, Route, Routes } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { InvestmentQuote } from "../api/client";
import { Invest } from "./Invest";
import { Trade } from "./Trade";

const EUR = "acc_01JDQ7ZK3M8X4VYB2N6T9RCWHF";
const QUOTE = "ivq_01JDQ7ZK3M8X4VYB2N6T9RCWHF";

const ASSETS = {
  data: [
    { code: "BTC", name: "Bitcoin", kind: "CRYPTO", price: "61250.12345678", quantityDecimals: 8 },
    { code: "XAU", name: "Gold (troy ounce)", kind: "METAL", price: "2385.4", quantityDecimals: 6 },
  ],
  asOf: new Date().toISOString(),
};

function quote(overrides: Partial<InvestmentQuote> = {}): InvestmentQuote {
  return {
    id: QUOTE,
    asset: "BTC",
    side: "BUY",
    quantity: "0.00032174",
    price: "62168.87",
    midPrice: "61250.12",
    amount: { amountMinor: 2_000, currency: "EUR" },
    expiresAt: new Date(Date.now() + 30_000).toISOString(),
    createdAt: new Date().toISOString(),
    ...overrides,
  };
}

const ORDER = {
  id: QUOTE,
  asset: "BTC",
  side: "BUY",
  quantity: "0.00032174",
  price: "62168.87",
  amount: { amountMinor: 2_000, currency: "EUR" },
  transactionId: "txn_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
  executedAt: new Date().toISOString(),
};

type FakeRoute = (request: Request) => Response | "network-error" | undefined;

function fakeApi(holdings: unknown[], ...routes: FakeRoute[]) {
  const posts: { path: string; key: string | null; body: unknown }[] = [];
  vi.stubGlobal(
    "fetch",
    vi.fn(async (request: Request) => {
      const path = new URL(request.url).pathname;
      if (request.method === "POST") {
        const text = await request.clone().text();
        posts.push({
          path,
          key: request.headers.get("Idempotency-Key"),
          body: text ? JSON.parse(text) : undefined,
        });
      }
      for (const route of routes) {
        const answer = route(request);
        if (answer === "network-error") throw new TypeError("Failed to fetch");
        if (answer) return answer;
      }
      if (path === "/v1/assets") return Response.json(ASSETS);
      if (path === "/v1/holdings")
        return Response.json({ data: holdings, asOf: new Date().toISOString() });
      if (path === "/v1/accounts") {
        return Response.json({
          data: [
            {
              id: EUR,
              currency: "EUR",
              balance: { amountMinor: 10_000, currency: "EUR" },
              status: "ACTIVE",
              createdAt: "2026-12-01T10:00:00.000Z",
            },
          ],
        });
      }
      return Response.json({ data: [] });
    }),
  );
  return posts;
}

const path = (request: Request) => new URL(request.url).pathname;

function renderAt(url: string) {
  const client = new QueryClient({
    defaultOptions: { mutations: { retry: false }, queries: { retry: false } },
  });
  return render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={[url]}>
        <Routes>
          <Route path="/invest" element={<Invest />} />
          <Route path="/invest/:code" element={<Trade />} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

const HOLDING = {
  asset: "BTC",
  quantity: "0.0005",
  value: { amountMinor: 3_062, currency: "EUR" },
};

afterEach(() => vi.unstubAllGlobals());

describe("Invest", () => {
  it("shows the total held, then each asset by kind with its price or the holding", async () => {
    fakeApi([HOLDING]);
    renderAt("/invest");

    const total = await screen.findByRole("region", { name: "Your investments" });
    await waitFor(() => expect(total).toHaveTextContent("€30.62"));
    const crypto = await screen.findByRole("region", { name: "Crypto" });
    await waitFor(() => expect(crypto).toHaveTextContent("0.0005 BTC"));
    expect(await screen.findByRole("region", { name: "Metals" })).toHaveTextContent("€2,385.40");
  });
});

describe("Trade", () => {
  it("prices a buy in euros and places that quote", async () => {
    const posts = fakeApi([], (request) =>
      path(request) === "/v1/investment-quotes"
        ? Response.json(quote(), { status: 201 })
        : path(request) === "/v1/investment-orders"
          ? Response.json(ORDER, { status: 201 })
          : undefined,
    );
    renderAt("/invest/BTC");

    await userEvent.type(await screen.findByLabelText("You pay"), "20");
    await userEvent.click(screen.getByRole("button", { name: "Get a price" }));
    const price = await screen.findByRole("region", { name: "Your price" });
    expect(price).toHaveTextContent("0.00032174 BTC");
    expect(price).toHaveTextContent(/This price holds for (29|30)s/);
    expect(posts[0]?.body).toEqual({ asset: "BTC", side: "BUY", amountMinor: 2_000 });

    await userEvent.click(screen.getByRole("button", { name: "Buy now" }));
    expect(await screen.findByText("Bought 0.00032174 BTC")).toBeInTheDocument();
    expect(posts.find((p) => p.path === "/v1/investment-orders")?.body).toEqual({ quoteId: QUOTE });
  });

  it("sells the whole holding by quantity", async () => {
    const posts = fakeApi([HOLDING], (request) =>
      path(request) === "/v1/investment-quotes"
        ? Response.json(quote({ side: "SELL", quantity: "0.0005" }), { status: 201 })
        : undefined,
    );
    renderAt("/invest/BTC");

    await userEvent.click(await screen.findByRole("tab", { name: "Sell" }));
    await userEvent.click(await screen.findByRole("button", { name: "Sell all 0.0005 BTC" }));

    await screen.findByRole("button", { name: "Sell now" });
    expect(posts[0]?.body).toEqual({ asset: "BTC", side: "SELL", quantity: "0.0005" });
  });

  it("after a lost answer, coming back shows the same quote and only Try again, same key", async () => {
    let lose = true;
    const posts = fakeApi([], (request) => {
      if (path(request) === "/v1/investment-quotes") return Response.json(quote(), { status: 201 });
      if (path(request) === "/v1/investment-orders") {
        if (lose) {
          lose = false;
          return "network-error";
        }
        return Response.json(ORDER, { status: 201 });
      }
      return undefined;
    });
    const first = renderAt("/invest/BTC");
    await userEvent.type(await screen.findByLabelText("You pay"), "20");
    await userEvent.click(screen.getByRole("button", { name: "Get a price" }));
    await userEvent.click(await screen.findByRole("button", { name: "Buy now" }));
    await screen.findByRole("button", { name: "Try again" });
    first.unmount();

    renderAt("/invest/BTC");
    expect(await screen.findByRole("region", { name: "Your price" })).toHaveTextContent(
      "0.00032174 BTC",
    );
    expect(screen.queryByRole("button", { name: /price/ })).not.toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Try again" }));

    expect(await screen.findByText("Bought 0.00032174 BTC")).toBeInTheDocument();
    const orders = posts.filter((p) => p.path === "/v1/investment-orders");
    expect(orders).toHaveLength(2);
    expect(orders[1]?.key).toBe(orders[0]?.key);
  });

  it("refuses more than the balance before asking for a price", async () => {
    const posts = fakeApi([]);
    renderAt("/invest/BTC");

    await userEvent.type(await screen.findByLabelText("You pay"), "150");
    await userEvent.click(screen.getByRole("button", { name: "Get a price" }));

    expect(await screen.findByText("That's more than your balance.")).toBeInTheDocument();
    await waitFor(() => expect(posts).toHaveLength(0));
  });
});
