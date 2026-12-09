import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter, Route, Routes } from "react-router";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { Dispute, Transaction } from "../api/client";
import { ActivityList, canDispute, disputeLabel } from "../ui/Activity";
import { DisputeDetails, NewDispute } from "./Disputes";

const TXN = "txn_01JDQ7ZK3M8X4VYB2N6T9RCWHF";
const DSP = "dsp_01JDQ7ZK3M8X4VYB2N6T9RCWHF";

function payment(overrides: Partial<Transaction> = {}): Transaction {
  return {
    id: TXN,
    type: "CARD_PAYMENT",
    description: "Padaria Lisboa",
    amount: { amountMinor: 1250, currency: "EUR" },
    direction: "DEBIT",
    createdAt: new Date().toISOString(),
    cardPayment: { cardId: "crd_01JDQ7ZK3M8X4VYB2N6T9RCWHF", last4: "4242", status: "COMPLETED" },
    ...overrides,
  } as Transaction;
}

const CARD = {
  cardId: "crd_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
  last4: "4242",
  status: "COMPLETED" as const,
};

function dispute(overrides: Partial<Dispute> = {}): Dispute {
  return {
    id: DSP,
    transactionId: TXN,
    cardId: "crd_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
    last4: "4242",
    merchantName: "Padaria Lisboa",
    amount: { amountMinor: 1250, currency: "EUR" },
    reasonCode: "NOT_RECEIVED",
    status: "OPEN",
    createdAt: "2026-12-01T10:00:00.000Z",
    updatedAt: "2026-12-01T10:00:00.000Z",
    ...overrides,
  } as Dispute;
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
          <Route path="/disputes/new/:transactionId" element={<NewDispute />} />
          <Route path="/disputes/:disputeId" element={<DisputeDetails />} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

describe("Which payments can be disputed", () => {
  it("only completed card payments without a live dispute", () => {
    expect(canDispute(payment())).toBe(true);
    expect(canDispute(payment({ type: "CARD_CLEARING" }))).toBe(true);
    const held = payment();
    held.cardPayment = { ...CARD, status: "PENDING" };
    expect(canDispute(held)).toBe(false);
    const disputed = payment();
    disputed.cardPayment = { ...CARD, dispute: { id: DSP, status: "OPEN" } };
    expect(canDispute(disputed)).toBe(false);
    expect(canDispute(payment({ type: "CARD_CHARGEBACK", direction: "CREDIT" }))).toBe(false);
    expect(canDispute(payment({ type: "TRANSFER", cardPayment: undefined }))).toBe(false);
  });

  it("names each state from the customer's side", () => {
    expect(disputeLabel("CLOSED", "WON")).toEqual({ kind: "done", text: "Dispute won" });
    expect(disputeLabel("CLOSED", "LOST").kind).toBe("failed");
    expect(disputeLabel("REPRESENTED").text).toBe("Your answer needed");
    expect(disputeLabel("SOMETHING_NEW").kind).toBe("pending");
  });

  it("the activity row offers the dispute, or shows the one there is", () => {
    const disputed = payment({ id: "txn_01JDQ7ZK3M8X4VYB2N6T9RCWHG" });
    disputed.cardPayment = {
      ...CARD,
      dispute: { id: DSP, status: "REPRESENTED" },
    };
    render(
      <MemoryRouter>
        <ActivityList transactions={[payment(), disputed]} />
      </MemoryRouter>,
    );
    expect(screen.getByRole("link", { name: "Dispute" })).toHaveAttribute(
      "href",
      `/disputes/new/${TXN}`,
    );
    expect(screen.getByRole("link", { name: "Your answer needed" })).toHaveAttribute(
      "href",
      `/disputes/${DSP}`,
    );
  });
});

describe("Dispute a payment", () => {
  beforeEach(() => vi.unstubAllGlobals());
  afterEach(() => vi.unstubAllGlobals());

  it("sends the reason and note, then shows the dispute", async () => {
    const posts = fakeApi(
      (r) =>
        r.method === "POST" && path(r) === "/v1/disputes"
          ? Response.json(dispute({ status: "SUBMITTING", note: "Never arrived" }), {
              status: 202,
            })
          : undefined,
      (r) =>
        path(r) === `/v1/disputes/${DSP}`
          ? Response.json(dispute({ note: "Never arrived" }))
          : undefined,
    );
    const user = userEvent.setup();
    renderAt(`/disputes/new/${TXN}`);

    await user.click(screen.getByRole("button", { name: "Dispute payment" }));
    expect(screen.getByRole("alert")).toHaveTextContent("Pick what went wrong.");
    expect(posts).toHaveLength(0);

    await user.click(screen.getByRole("button", { name: "I never got what I paid for" }));
    await user.type(screen.getByLabelText(/Anything else/), "Never arrived");
    await user.click(screen.getByRole("button", { name: "Dispute payment" }));

    await screen.findByText(/The money is back in your balance/);
    expect(posts).toEqual([
      {
        path: "/v1/disputes",
        key: expect.any(String),
        body: { transactionId: TXN, reasonCode: "NOT_RECEIVED", note: "Never arrived" },
      },
    ]);
  });

  it("after a lost answer, retries with the same key and the same body", async () => {
    let calls = 0;
    const posts = fakeApi(
      (r) => {
        if (r.method !== "POST" || path(r) !== "/v1/disputes") return undefined;
        calls += 1;
        return calls === 1
          ? "network-error"
          : Response.json(dispute({ status: "SUBMITTING" }), { status: 202 });
      },
      (r) => (path(r) === `/v1/disputes/${DSP}` ? Response.json(dispute()) : undefined),
    );
    const user = userEvent.setup();
    renderAt(`/disputes/new/${TXN}`);

    await user.click(screen.getByRole("button", { name: "I was charged twice" }));
    await user.click(screen.getByRole("button", { name: "Dispute payment" }));
    await user.click(await screen.findByRole("button", { name: "Try again" }));

    await screen.findByText(/The money is back in your balance/);
    expect(posts).toHaveLength(2);
    expect(posts[1]?.key).toBe(posts[0]?.key);
    expect(posts[1]?.body).toEqual(posts[0]?.body);
  });

  it("explains a payment that can't be disputed", async () => {
    fakeApi((r) =>
      r.method === "POST"
        ? Response.json(
            { code: "NOT_DISPUTABLE", title: "Not disputable", status: 422 },
            { status: 422, headers: { "Content-Type": "application/problem+json" } },
          )
        : undefined,
    );
    const user = userEvent.setup();
    renderAt(`/disputes/new/${TXN}`);
    await user.click(screen.getByRole("button", { name: "I didn't make this payment" }));
    await user.click(screen.getByRole("button", { name: "Dispute payment" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("can't be disputed");
  });
});

describe("A contested dispute", () => {
  beforeEach(() => vi.unstubAllGlobals());
  afterEach(() => vi.unstubAllGlobals());

  it("shows the merchant's evidence and escalates with a key", async () => {
    let escalated = false;
    const posts = fakeApi(
      (r) => {
        if (r.method === "POST" && path(r) === `/v1/disputes/${DSP}/escalation`) {
          escalated = true;
          return Response.json(dispute({ status: "ARBITRATION" }));
        }
        return undefined;
      },
      (r) =>
        path(r) === `/v1/disputes/${DSP}`
          ? Response.json(
              escalated
                ? dispute({ status: "ARBITRATION", merchantEvidence: "Signed delivery" })
                : dispute({
                    status: "REPRESENTED",
                    merchantEvidence: "Signed delivery",
                    respondBy: "2026-12-11T10:00:00.000Z",
                  }),
            )
          : undefined,
    );
    const user = userEvent.setup();
    renderAt(`/disputes/${DSP}`);

    expect(await screen.findByText("Signed delivery")).toBeInTheDocument();
    expect(screen.getByText(/by 11 December/)).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Ask the network to decide" }));

    await waitFor(() => expect(screen.getByText(/looking at both sides/)).toBeInTheDocument());
    expect(posts).toEqual([
      { path: `/v1/disputes/${DSP}/escalation`, key: expect.any(String), body: undefined },
    ]);
    expect(screen.queryByRole("button", { name: /Accept/ })).not.toBeInTheDocument();
  });
});
