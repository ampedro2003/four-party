import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter } from "react-router";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { Account, Transaction } from "../api/client";
import { statusOf } from "../ui/Activity";
import { AddMoney } from "./AddMoney";
import { SendMoney } from "./SendMoney";

let counter = 0;
function account(): Account {
  counter += 1;
  return {
    id: `acc_FLOW${String(counter).padStart(22, "0")}`,
    currency: "EUR",
    status: "ACTIVE",
    balance: { amountMinor: 10_000, currency: "EUR" },
    iban: "PT50003300000000000000154",
    createdAt: "2026-12-01T10:00:00.000Z",
  } as Account;
}

type Route = (request: Request) => Response | "network-error" | undefined;

/** A fake API: each request goes to the first route that answers it; POSTs are recorded. */
function fakeApi(...routes: Route[]) {
  const posts: { path: string; key: string | null; body: unknown }[] = [];
  vi.stubGlobal(
    "fetch",
    vi.fn(async (request: Request) => {
      if (request.method === "POST") {
        posts.push({
          path: new URL(request.url).pathname,
          key: request.headers.get("Idempotency-Key"),
          body: await request.clone().json(),
        });
      }
      for (const route of routes) {
        const answer = route(request);
        if (answer === "network-error") throw new TypeError("Failed to fetch");
        if (answer) return answer;
      }
      return Response.json({ data: [] });
    }),
  );
  return posts;
}

const path = (request: Request) => new URL(request.url).pathname;

function renderWith(node: React.ReactNode) {
  const client = new QueryClient({
    defaultOptions: { mutations: { retry: false }, queries: { retry: false } },
  });
  return render(
    <QueryClientProvider client={client}>
      <MemoryRouter>{node}</MemoryRouter>
    </QueryClientProvider>,
  );
}

const ANA = { id: "usr_01JDQ7ZK3M8X4VYB2N6T9RCWHF", name: "Ana S." };

const TRANSFER = {
  id: "txn_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
  type: "TRANSFER",
  description: "To Ana S.",
  amount: { amountMinor: 1250, currency: "EUR" },
  direction: "DEBIT",
  counterparty: { userId: ANA.id, name: ANA.name },
  createdAt: "2026-12-01T10:00:00.000Z",
};

describe("Send money", () => {
  beforeEach(() => vi.unstubAllGlobals());
  afterEach(() => vi.unstubAllGlobals());

  async function fillIn(user: ReturnType<typeof userEvent.setup>) {
    await user.type(screen.getByLabelText("Their email"), "ana@example.com");
    await user.click(screen.getByRole("button", { name: "Continue" }));
    await user.type(await screen.findByLabelText("Amount"), "12.50");
    await user.type(screen.getByLabelText("Note (optional)"), "Dinner");
    await user.click(screen.getByRole("button", { name: "Review" }));
  }

  it("finds the recipient by email and sends integer minor units with the note", async () => {
    const posts = fakeApi(
      (r) => (path(r) === "/v1/users/lookup" ? Response.json(ANA) : undefined),
      (r) => (r.method === "POST" ? Response.json(TRANSFER, { status: 201 }) : undefined),
    );
    const user = userEvent.setup();
    renderWith(<SendMoney account={account()} />);

    await fillIn(user);
    expect(screen.getByText("to Ana S.")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Send now" }));

    expect(await screen.findByText(/sent/)).toBeInTheDocument();
    expect(posts[0]?.body).toMatchObject({
      toUserId: ANA.id,
      amount: { amountMinor: 1250, currency: "EUR" },
      note: "Dinner",
    });
  });

  it("after a lost answer, retries with the same key and the same body", async () => {
    let first = true;
    const posts = fakeApi(
      (r) => (path(r) === "/v1/users/lookup" ? Response.json(ANA) : undefined),
      (r) => {
        if (r.method !== "POST") return undefined;
        if (first) {
          first = false;
          return "network-error";
        }
        return Response.json(TRANSFER, { status: 201 });
      },
    );
    const user = userEvent.setup();
    renderWith(<SendMoney account={account()} />);

    await fillIn(user);
    await user.click(screen.getByRole("button", { name: "Send now" }));
    expect(await screen.findByText(/won't be sent twice/)).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Try again" }));

    expect(await screen.findByText(/sent/)).toBeInTheDocument();
    expect(posts).toHaveLength(2);
    expect(posts[1]?.key).toBe(posts[0]?.key);
    expect(posts[1]?.body).toEqual(posts[0]?.body);
  });

  it("explains an unknown email", async () => {
    fakeApi((r) =>
      path(r) === "/v1/users/lookup"
        ? Response.json(
            { code: "USER_NOT_FOUND", title: "Not found", status: 404 },
            { status: 404 },
          )
        : undefined,
    );
    const user = userEvent.setup();
    renderWith(<SendMoney account={account()} />);

    await user.type(screen.getByLabelText("Their email"), "nobody@example.com");
    await user.click(screen.getByRole("button", { name: "Continue" }));

    expect(await screen.findByText(/No one on Cais has that email/)).toBeInTheDocument();
  });
});

describe("Add money from a card", () => {
  beforeEach(() => vi.unstubAllGlobals());
  afterEach(() => vi.unstubAllGlobals());

  it("charges the chosen card and follows the operation until the money lands", async () => {
    const card = {
      id: "card_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
      brand: "VISA",
      last4: "4242",
      expMonth: 12,
      expYear: 2030,
      status: "ACTIVE",
      createdAt: "2026-12-01T10:00:00.000Z",
    };
    const op = (status: string) => ({
      id: "op_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
      kind: "CARD_TOP_UP",
      status,
      accountId: "acc_x",
      fundingCardId: card.id,
      amount: { amountMinor: 5000, currency: "EUR" },
      createdAt: "2026-12-01T10:00:00.000Z",
      updatedAt: "2026-12-01T10:00:00.000Z",
    });
    let polls = 0;
    const posts = fakeApi(
      (r) =>
        path(r) === "/v1/funding-cards" && r.method === "GET"
          ? Response.json({ data: [card] })
          : undefined,
      (r) => (r.method === "POST" ? Response.json(op("PENDING"), { status: 202 }) : undefined),
      (r) => {
        if (!path(r).startsWith("/v1/operations/")) return undefined;
        polls += 1;
        return Response.json(op(polls > 1 ? "COMPLETED" : "SUBMITTED"));
      },
    );
    const user = userEvent.setup();
    renderWith(<AddMoney account={account()} />);

    await user.click(await screen.findByRole("button", { name: /Visa ••4242/ }));
    await user.click(screen.getByRole("button", { name: "€50" }));
    await user.click(screen.getByRole("button", { name: "Add €50.00" }));

    expect(await screen.findByText("Processing")).toBeInTheDocument();
    await waitFor(() => expect(screen.getByText(/added/)).toBeInTheDocument(), { timeout: 4000 });
    expect(posts[0]).toMatchObject({
      path: expect.stringContaining("/card-top-ups"),
      body: { fundingCardId: card.id, amount: { amountMinor: 5000, currency: "EUR" } },
    });
  });
});

describe("statusOf", () => {
  const base = {
    id: "txn_1",
    type: "WITHDRAWAL",
    description: "To Ana",
    amount: { amountMinor: 1, currency: "EUR" },
    direction: "DEBIT",
    createdAt: "2026-12-01T10:00:00.000Z",
  } as Transaction;

  it("shows Processing while the operation moves, Returned and Failed after, nothing when done", () => {
    const withStatus = (status: string) =>
      ({ ...base, operation: { id: "op_1", status } }) as Transaction;
    expect(statusOf(withStatus("SUBMITTED"))?.text).toBe("Processing");
    expect(statusOf(withStatus("RETURNED"))?.text).toBe("Returned");
    expect(statusOf(withStatus("FAILED"))?.text).toBe("Failed");
    expect(statusOf(withStatus("COMPLETED"))).toBeUndefined();
    expect(statusOf(base)).toBeUndefined();
  });
});

describe("Card payments in activity", () => {
  const payment = (status: "PENDING" | "RELEASED") =>
    ({
      id: "txn_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
      type: "CARD_PAYMENT",
      description: "Coffee Corner",
      amount: { amountMinor: 350, currency: "EUR" },
      direction: "DEBIT",
      cardPayment: { cardId: "crd_01JDQ7ZK3M8X4VYB2N6T9RCWHF", last4: "4821", status },
      createdAt: "2026-12-01T10:00:00.000Z",
    }) as Transaction;

  it("shows a held payment as Pending and a cancelled one as Released", () => {
    expect(statusOf(payment("PENDING"))).toEqual({ kind: "pending", text: "Pending" });
    expect(statusOf(payment("RELEASED"))).toEqual({ kind: "failed", text: "Released" });
  });
});
