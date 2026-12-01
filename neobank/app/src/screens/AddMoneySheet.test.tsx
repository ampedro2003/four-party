import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { useState } from "react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { useAccounts } from "../api/queries";
import { AddMoneySheet } from "./AddMoneySheet";

// A different account per test: unresolved attempts are remembered per account across renders.
let accountCounter = 0;
const nextAccount = () => `acc_TEST${String(++accountCounter).padStart(22, "0")}`;

const TRANSACTION = {
  id: "txn_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
  type: "TOP_UP",
  description: "Top-up",
  amount: { amountMinor: 5000, currency: "EUR" },
  direction: "CREDIT",
  createdAt: "2026-12-01T10:00:00.000Z",
};

/** Records every top-up request the sheet sends, and answers with whatever the test queues. */
function fakeApi(...answers: (Response | "network-error")[]) {
  const keys: (string | null)[] = [];
  const bodies: unknown[] = [];
  const refetches: string[] = [];
  vi.stubGlobal(
    "fetch",
    vi.fn(async (request: Request) => {
      if (request.method === "POST") {
        keys.push(request.headers.get("Idempotency-Key"));
        bodies.push(await request.clone().json());
        const answer = answers.shift();
        if (!answer || answer === "network-error") throw new TypeError("Failed to fetch");
        return answer;
      }
      refetches.push(new URL(request.url).pathname); // balance and history reloads
      return Response.json({ data: [] });
    }),
  );
  return { keys, bodies, refetches };
}

const created = () => Response.json(TRANSACTION, { status: 201 });

/** Stands in for Home, which shows the balance: an active accounts query that can be refetched. */
function AccountsOnScreen() {
  useAccounts();
  return null;
}

function Harness({ accountId }: { accountId: string }) {
  const [open, setOpen] = useState(true);
  return (
    <>
      <AccountsOnScreen />
      <button type="button" onClick={() => setOpen(true)}>
        Reopen
      </button>
      <AddMoneySheet open={open} onOpenChange={setOpen} accountId={accountId} currency="EUR" />
    </>
  );
}

function renderSheet() {
  const client = new QueryClient({ defaultOptions: { mutations: { retry: false } } });
  return render(
    <QueryClientProvider client={client}>
      <Harness accountId={nextAccount()} />
    </QueryClientProvider>,
  );
}

describe("AddMoneySheet", () => {
  beforeEach(() => vi.unstubAllGlobals());
  afterEach(() => vi.unstubAllGlobals());

  it("sends integer minor units, never a float", async () => {
    const { bodies } = fakeApi(created());
    renderSheet();
    await userEvent.type(screen.getByLabelText("Amount"), "12,50");
    await userEvent.click(screen.getByRole("button", { name: "Add €12.50" }));

    await screen.findByText(/added/);
    expect(bodies).toEqual([{ amount: { amountMinor: 1250, currency: "EUR" } }]);
  });

  it("retries with the SAME Idempotency-Key, so a timed-out top-up can't be added twice", async () => {
    const { keys } = fakeApi("network-error", created());
    renderSheet();
    await userEvent.click(screen.getByRole("button", { name: "€50" }));
    await userEvent.click(screen.getByRole("button", { name: "Add €50.00" }));
    await userEvent.click(await screen.findByRole("button", { name: "Try again" }));

    await screen.findByText(/added/);
    expect(keys).toHaveLength(2);
    expect(keys[0]).toBeTruthy();
    expect(keys[1]).toBe(keys[0]);
  });

  it("uses a NEW key for a new attempt (sheet closed and reopened)", async () => {
    const { keys } = fakeApi(created(), created());
    renderSheet();
    await userEvent.click(screen.getByRole("button", { name: "€10" }));
    await userEvent.click(screen.getByRole("button", { name: "Add €10.00" }));
    await userEvent.click(await screen.findByRole("button", { name: "Done" }));
    await userEvent.click(screen.getByRole("button", { name: "Reopen" }));
    await userEvent.click(await screen.findByRole("button", { name: "€10" }));
    await userEvent.click(screen.getByRole("button", { name: "Add €10.00" }));

    await waitFor(() => expect(keys).toHaveLength(2));
    expect(keys[1]).not.toBe(keys[0]);
  });

  it("checks the limits before calling the API", async () => {
    const { keys } = fakeApi();
    renderSheet();
    await userEvent.type(screen.getByLabelText("Amount"), "10000.01");
    await userEvent.click(screen.getByRole("button", { name: "Add €10,000.01" }));

    expect(await screen.findByText(/between €0.01 and €10,000.00/)).toBeInTheDocument();
    expect(keys).toHaveLength(0);
  });

  it("explains an API refusal by its code", async () => {
    fakeApi(
      Response.json(
        { type: "about:blank", title: "x", status: 409, code: "ACCOUNT_NOT_ACTIVE" },
        { status: 409, headers: { "Content-Type": "application/problem+json" } },
      ),
    );
    renderSheet();
    await userEvent.click(screen.getByRole("button", { name: "€10" }));
    await userEvent.click(screen.getByRole("button", { name: "Add €10.00" }));

    expect(await screen.findByText("This account can't receive money right now.")).toBeVisible();
  });

  it("after a lost answer, locks the amount, says the outcome is unknown, and reloads the balance", async () => {
    const { refetches } = fakeApi("network-error");
    renderSheet();
    await userEvent.click(screen.getByRole("button", { name: "€50" }));
    await userEvent.click(screen.getByRole("button", { name: "Add €50.00" }));

    expect(await screen.findByText(/couldn't confirm whether €50.00 was added/)).toBeVisible();
    expect(screen.getByLabelText("Amount")).toHaveAttribute("readonly");
    expect(screen.getByRole("button", { name: "€10" })).toBeDisabled();
    // Loaded once on render, and again after the failed attempt: the money may have arrived.
    await waitFor(() =>
      expect(refetches.filter((path) => path === "/v1/accounts").length).toBeGreaterThanOrEqual(2),
    );
  });

  it("resumes the unresolved attempt with the SAME key after closing and reopening", async () => {
    const { keys } = fakeApi("network-error", created());
    renderSheet();
    await userEvent.click(screen.getByRole("button", { name: "€50" }));
    await userEvent.click(screen.getByRole("button", { name: "Add €50.00" }));
    await screen.findByText(/couldn't confirm/);
    await userEvent.keyboard("{Escape}"); // close the sheet
    await userEvent.click(screen.getByRole("button", { name: "Reopen" }));

    expect(await screen.findByLabelText("Amount")).toHaveValue("50");
    await userEvent.click(screen.getByRole("button", { name: "Try again" }));
    await screen.findByText(/added/);
    expect(keys).toHaveLength(2);
    expect(keys[1]).toBe(keys[0]);
  });

  it("after a definite refusal, a different amount is a new attempt with a new key", async () => {
    const refused = () =>
      Response.json(
        { type: "about:blank", title: "x", status: 409, code: "ACCOUNT_NOT_ACTIVE" },
        { status: 409, headers: { "Content-Type": "application/problem+json" } },
      );
    const { keys, bodies } = fakeApi(refused(), created());
    renderSheet();
    await userEvent.click(screen.getByRole("button", { name: "€50" }));
    await userEvent.click(screen.getByRole("button", { name: "Add €50.00" }));
    await screen.findByText("This account can't receive money right now.");
    await userEvent.click(screen.getByRole("button", { name: "€10" }));
    await userEvent.click(screen.getByRole("button", { name: "Add €10.00" }));

    await screen.findByText(/added/);
    expect(bodies).toEqual([
      { amount: { amountMinor: 5000, currency: "EUR" } },
      { amount: { amountMinor: 1000, currency: "EUR" } },
    ]);
    expect(keys[1]).not.toBe(keys[0]); // never one key with two different bodies
  });
});
