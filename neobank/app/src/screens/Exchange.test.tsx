import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter, Route, Routes } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { Account, FxQuote } from "../api/client";
import { parseAmount } from "../money/money";
import { Currencies } from "./Currencies";
import { Exchange, showRate } from "./Exchange";

const EUR = "acc_01JDQ7ZK3M8X4VYB2N6T9RCWHF";
const JPY = "acc_01JDQ7ZK3M8X4VYB2N6T9RCWHG";
const QUOTE = "fxq_01JDQ7ZK3M8X4VYB2N6T9RCWHF";

function account(id: string, currency: string, amountMinor: number): Account {
  return {
    id,
    currency,
    balance: { amountMinor, currency },
    status: "ACTIVE",
    createdAt: "2026-12-01T10:00:00.000Z",
  } as Account;
}

const ACCOUNTS = { data: [account(EUR, "EUR", 10_000), account(JPY, "JPY", 0)] };

function quote(overrides: Partial<FxQuote> = {}): FxQuote {
  return {
    id: QUOTE,
    fromAccountId: EUR,
    toAccountId: JPY,
    sell: { amountMinor: 2_000, currency: "EUR" },
    buy: { amountMinor: 3_231, currency: "JPY" },
    rate: "161.588",
    midRate: "162.4",
    expiresAt: new Date(Date.now() + 30_000).toISOString(),
    createdAt: new Date().toISOString(),
    ...overrides,
  };
}

type FakeRoute = (request: Request) => Response | "network-error" | undefined;

function fakeApi(...routes: FakeRoute[]) {
  const posts: { path: string; key: string | null; body: unknown }[] = [];
  vi.stubGlobal(
    "fetch",
    vi.fn(async (request: Request) => {
      if (request.method === "POST") {
        const text = await request.clone().text();
        posts.push({
          path: new URL(request.url).pathname,
          key: request.headers.get("Idempotency-Key"),
          body: text ? JSON.parse(text) : undefined,
        });
      }
      for (const route of routes) {
        const answer = route(request);
        if (answer === "network-error") throw new TypeError("Failed to fetch");
        if (answer) return answer;
      }
      if (new URL(request.url).pathname === "/v1/accounts") return Response.json(ACCOUNTS);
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
          <Route path="/currencies" element={<Currencies />} />
          <Route path="/exchange" element={<Exchange />} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

afterEach(() => vi.unstubAllGlobals());

describe("Amounts in currencies without minor units", () => {
  it("yen take no decimals", () => {
    expect(parseAmount("1500", "JPY")).toEqual({ ok: true, amountMinor: 1500 });
    expect(parseAmount("15.5", "JPY").ok).toBe(false);
    expect(parseAmount("15.50", "CHF")).toEqual({ ok: true, amountMinor: 1550 });
  });
});

describe("Currencies", () => {
  it("lists every account and offers the currencies not held yet", async () => {
    const posts = fakeApi((request) =>
      path(request) === "/v1/fx-rates"
        ? Response.json({
            data: [
              { currency: "EUR", perEuro: "1" },
              { currency: "JPY", perEuro: "162.4" },
              { currency: "USD", perEuro: "1.085" },
            ],
            asOf: new Date().toISOString(),
          })
        : path(request) === "/v1/accounts" && request.method === "POST"
          ? Response.json(account("acc_01JDQ7ZK3M8X4VYB2N6T9RCWHH", "USD", 0), { status: 201 })
          : undefined,
    );
    renderAt("/currencies");

    expect(await screen.findByText("Japanese yen")).toBeInTheDocument();
    expect(await screen.findByText("€1 = 162.4000 JPY")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: /Open a currency account/ }));
    await userEvent.click(await screen.findByRole("button", { name: /US dollar/ }));

    await waitFor(() => expect(posts.filter((p) => p.path === "/v1/accounts")).toHaveLength(1));
    expect(posts[0]?.body).toEqual({ currency: "USD" });
    expect(posts[0]?.key).toBeTruthy();
  });
});

describe("Exchange", () => {
  it("prices the amount, shows rate and countdown, then exchanges that quote", async () => {
    const posts = fakeApi((request) =>
      path(request) === "/v1/fx-quotes"
        ? Response.json(quote(), { status: 201 })
        : path(request) === "/v1/fx-exchanges"
          ? Response.json(
              {
                id: "txn_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
                type: "FX_EXCHANGE",
                description: "Exchange EUR to JPY",
                amount: { amountMinor: 2_000, currency: "EUR" },
                direction: "DEBIT",
                createdAt: new Date().toISOString(),
              },
              { status: 201 },
            )
          : undefined,
    );
    renderAt("/exchange");

    await userEvent.type(await screen.findByLabelText("You sell"), "20");
    await userEvent.click(screen.getByRole("button", { name: "Get a price" }));

    const price = await screen.findByRole("region", { name: "Your price" });
    expect(price).toHaveTextContent("¥3,231");
    expect(price).toHaveTextContent("1 EUR = 161.588 JPY · market 162.400");
    expect(price).toHaveTextContent(/This price holds for (29|30)s/);
    expect(posts[0]?.body).toEqual({
      fromAccountId: EUR,
      toAccountId: JPY,
      sellAmountMinor: 2_000,
    });

    await userEvent.click(screen.getByRole("button", { name: "Exchange now" }));

    expect(await screen.findByText(/¥3,231 added/)).toBeInTheDocument();
    expect(posts.find((p) => p.path === "/v1/fx-exchanges")?.body).toEqual({ quoteId: QUOTE });
  });

  it("an expired price can only be priced again", async () => {
    fakeApi((request) =>
      path(request) === "/v1/fx-quotes"
        ? Response.json(quote({ expiresAt: new Date(Date.now() - 1_000).toISOString() }), {
            status: 201,
          })
        : undefined,
    );
    renderAt("/exchange");

    await userEvent.type(await screen.findByLabelText("You sell"), "20");
    await userEvent.click(screen.getByRole("button", { name: "Get a price" }));

    expect(await screen.findByText("This price has expired")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Exchange now" })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Get a new price" })).toBeInTheDocument();
  });

  it("after a lost answer, Try again sends the same quote with the same key", async () => {
    let lose = true;
    const posts = fakeApi((request) => {
      if (path(request) === "/v1/fx-quotes") return Response.json(quote(), { status: 201 });
      if (path(request) === "/v1/fx-exchanges") {
        if (lose) {
          lose = false;
          return "network-error";
        }
        return Response.json(
          {
            id: "txn_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
            type: "FX_EXCHANGE",
            description: "Exchange EUR to JPY",
            amount: { amountMinor: 2_000, currency: "EUR" },
            direction: "DEBIT",
            createdAt: new Date().toISOString(),
          },
          { status: 201 },
        );
      }
      return undefined;
    });
    renderAt("/exchange");

    await userEvent.type(await screen.findByLabelText("You sell"), "20");
    await userEvent.click(screen.getByRole("button", { name: "Get a price" }));
    await userEvent.click(await screen.findByRole("button", { name: "Exchange now" }));
    await userEvent.click(await screen.findByRole("button", { name: "Try again" }));

    expect(await screen.findByText(/¥3,231 added/)).toBeInTheDocument();
    const exchanges = posts.filter((p) => p.path === "/v1/fx-exchanges");
    expect(exchanges).toHaveLength(2);
    expect(exchanges[1]?.key).toBe(exchanges[0]?.key);
  });

  it("coming back after a lost answer shows the same quote and only Try again, with the same key", async () => {
    let lose = true;
    const posts = fakeApi((request) => {
      if (path(request) === "/v1/fx-quotes") return Response.json(quote(), { status: 201 });
      if (path(request) === "/v1/fx-exchanges") {
        if (lose) {
          lose = false;
          return "network-error";
        }
        return Response.json(
          {
            id: "txn_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
            type: "FX_EXCHANGE",
            description: "Exchange EUR to JPY",
            amount: { amountMinor: 2_000, currency: "EUR" },
            direction: "DEBIT",
            createdAt: new Date().toISOString(),
          },
          { status: 201 },
        );
      }
      return undefined;
    });
    const first = renderAt("/exchange");
    await userEvent.type(await screen.findByLabelText("You sell"), "20");
    await userEvent.click(screen.getByRole("button", { name: "Get a price" }));
    await userEvent.click(await screen.findByRole("button", { name: "Exchange now" }));
    await screen.findByRole("button", { name: "Try again" });
    first.unmount();

    renderAt("/exchange");
    expect(await screen.findByRole("region", { name: "Your price" })).toHaveTextContent("¥3,231");
    expect(screen.queryByRole("button", { name: /price/ })).not.toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Try again" }));

    expect(await screen.findByText(/¥3,231 added/)).toBeInTheDocument();
    const exchanges = posts.filter((p) => p.path === "/v1/fx-exchanges");
    expect(exchanges).toHaveLength(2);
    expect(exchanges[1]?.key).toBe(exchanges[0]?.key);
    expect(posts.filter((p) => p.path === "/v1/fx-quotes")).toHaveLength(1);
  });

  it("shows small rates to six significant digits", () => {
    expect(showRate("0.006157635468")).toBe("0.00615764");
    expect(showRate("1.0795")).toBe("1.07950");
  });

  it("refuses more than the balance before asking for a price", async () => {
    const posts = fakeApi();
    renderAt("/exchange");

    await userEvent.type(await screen.findByLabelText("You sell"), "150");
    await userEvent.click(screen.getByRole("button", { name: "Get a price" }));

    expect(await screen.findByText("That's more than you have.")).toBeInTheDocument();
    expect(posts).toHaveLength(0);
  });
});
