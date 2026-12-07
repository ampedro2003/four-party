import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "./App";
import { paymentState, settlingTotal } from "./format";

const merchant = {
  id: "mer_1",
  code: "coffee-corner",
  name: "Coffee Corner",
  mcc: "5814",
  city: "Lisboa",
  country: "PT",
};

const payments = [
  {
    id: "pay_A",
    status: "SETTLED",
    amount: { amountMinor: 6000, currency: "EUR" },
    capturedAmount: { amountMinor: 6000, currency: "EUR" },
    clearing: { status: "ACCEPTED", clearingId: "clr_1" },
    card: { bin: "489537", last4: "0015", expMonth: 12, expYear: 2029 },
    entryMode: "CONTACTLESS",
    createdAt: "2026-12-07T10:00:00.000Z",
    updatedAt: "2026-12-07T10:00:00.000Z",
    settledAt: "2026-12-07T22:00:00.000Z",
  },
  {
    id: "pay_B",
    status: "CAPTURED",
    amount: { amountMinor: 3000, currency: "EUR" },
    capturedAmount: { amountMinor: 2500, currency: "EUR" },
    card: { bin: "489537", last4: "0023", expMonth: 12, expYear: 2029 },
    entryMode: "CONTACTLESS",
    createdAt: "2026-12-07T11:00:00.000Z",
    updatedAt: "2026-12-07T11:00:00.000Z",
  },
];

const payout = {
  id: "po_1",
  status: "PAID",
  amount: { amountMinor: 5916, currency: "EUR" },
  paymentCount: 1,
  settlementReportId: "str_1",
  businessDate: "2026-12-07",
  createdAt: "2026-12-07T22:05:00.000Z",
  paidAt: "2026-12-07T22:05:00.000Z",
};

function respond(status: number, body: unknown) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

/** The merchant API as the processor answers it, for the key "sk_good". */
function processor() {
  return vi.fn(async (request: Request) => {
    if (request.headers.get("Authorization") !== "Bearer sk_good")
      return respond(401, { code: "UNAUTHORIZED" });
    const path = new URL(request.url).pathname;
    if (path === "/v1/merchant") return respond(200, merchant);
    if (path === "/v1/payments") return respond(200, { data: payments });
    if (path === "/v1/payouts") return respond(200, { data: [payout] });
    if (path === "/v1/payouts/po_1")
      return respond(200, {
        ...payout,
        payments: [
          {
            paymentId: "pay_A",
            amount: { amountMinor: 6000, currency: "EUR" },
            fee: { amountMinor: 84, currency: "EUR" },
            net: { amountMinor: 5916, currency: "EUR" },
          },
        ],
      });
    return respond(404, { code: "NOT_FOUND" });
  });
}

beforeEach(() => {
  sessionStorage.clear();
  vi.stubGlobal("fetch", processor());
});

afterEach(() => {
  vi.unstubAllGlobals();
});

describe("signing in", () => {
  it("refuses a key the processor doesn't know", async () => {
    render(<App />);
    await userEvent.type(screen.getByLabelText("Secret API key"), "sk_bad");
    await userEvent.click(screen.getByRole("button", { name: "Sign in" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("isn't valid");
    expect(sessionStorage.length).toBe(0);
  });

  it("keeps a good key in this tab only, and forgets it on sign out", async () => {
    render(<App />);
    await userEvent.type(screen.getByLabelText("Secret API key"), "sk_good");
    await userEvent.click(screen.getByRole("button", { name: "Sign in" }));
    expect(await screen.findByRole("heading", { name: "Coffee Corner" })).toBeInTheDocument();
    expect(sessionStorage.getItem("mooring.merchantKey")).toBe("sk_good");

    await userEvent.click(screen.getByRole("button", { name: "Sign out" }));
    expect(screen.getByLabelText("Secret API key")).toBeInTheDocument();
    expect(sessionStorage.length).toBe(0);
  });
});

describe("the dashboard", () => {
  beforeEach(() => sessionStorage.setItem("mooring.merchantKey", "sk_good"));

  it("shows what is settling, what was paid out, and each payment's state", async () => {
    render(<App />);
    const summary = await screen.findByRole("region", { name: "Summary" });
    expect(within(summary).getByText("€25.00")).toBeInTheDocument(); // captured, not settled
    expect(within(summary).getAllByText("€59.16")).toHaveLength(2); // paid out, and the last payout

    expect(screen.getByText("Settled")).toBeInTheDocument();
    expect(screen.getByText("Captured")).toBeInTheDocument();
    expect(screen.getByText("of €30.00")).toBeInTheDocument(); // a partial capture
  });

  it("opens a payout with its payments, fees and net", async () => {
    render(<App />);
    await userEvent.click(await screen.findByRole("button", { name: "Payouts" }));
    await userEvent.click(screen.getByRole("button", { name: "7 Dec 2026" }));

    const detail = await screen.findByRole("region", { name: "Payout" });
    const row = within(detail).getAllByRole("row")[1];
    expect(row).toHaveTextContent("€60.00");
    expect(row).toHaveTextContent("−€0.84");
    expect(row).toHaveTextContent("€59.16");
  });

  it("signs out when the key stops working", async () => {
    sessionStorage.setItem("mooring.merchantKey", "sk_revoked");
    render(<App />);
    expect(await screen.findByLabelText("Secret API key")).toBeInTheDocument();
  });
});

describe("payment states", () => {
  it("names each state in the merchant's words", () => {
    expect(
      paymentState({
        status: "CAPTURED",
        clearing: { status: "REJECTED", rejectionReason: "REVERSED" },
      }),
    ).toEqual({
      label: "Not settled",
      tone: "bad",
      hint: "REVERSED",
    });
    expect(paymentState({ status: "CAPTURED", clearing: { status: "ACCEPTED" } }).label).toBe(
      "Settling",
    );
    expect(paymentState({ status: "SOMETHING_NEW" }).label).toBe("SOMETHING_NEW");
  });

  it("counts only captured money still to come", () => {
    expect(
      settlingTotal([
        { status: "CAPTURED", capturedAmount: { amountMinor: 100 } },
        {
          status: "CAPTURED",
          capturedAmount: { amountMinor: 50 },
          clearing: { status: "REJECTED" },
        },
        { status: "SETTLED", capturedAmount: { amountMinor: 999 } },
      ]),
    ).toBe(100);
  });
});
