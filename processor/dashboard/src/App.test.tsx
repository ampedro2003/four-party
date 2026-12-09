import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { App } from "./App";
import { disputeState, parseAmount, paymentState, refundable, settlingTotal } from "./format";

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
    refundedAmount: { amountMinor: 1000, currency: "EUR" },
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

const refund = {
  id: "re_1",
  paymentId: "pay_A",
  amount: { amountMinor: 1000, currency: "EUR" },
  status: "PENDING",
  createdAt: "2026-12-07T12:00:00.000Z",
  updatedAt: "2026-12-07T12:00:00.000Z",
};

const dispute = {
  id: "dp_1",
  paymentId: "pay_A",
  amount: { amountMinor: 2000, currency: "EUR" },
  reasonCode: "NOT_RECEIVED",
  note: "Never arrived",
  status: "OPEN",
  respondBy: "2026-12-17T10:00:00.000Z",
  createdAt: "2026-12-07T12:00:00.000Z",
  updatedAt: "2026-12-07T12:00:00.000Z",
};

/** Refund requests the fake processor received: idempotency key and body. */
let refundCalls: { key: string | null; body: unknown }[] = [];
/** Dispute answers the fake processor received: path, idempotency key and body. */
let disputeCalls: { path: string; key: string | null; body: unknown }[] = [];
let disputeAnswered = false;

/** The merchant API as the processor answers it, for the key "sk_good". */
function processor() {
  return vi.fn(async (request: Request) => {
    if (request.headers.get("Authorization") !== "Bearer sk_good")
      return respond(401, { code: "UNAUTHORIZED" });
    const path = new URL(request.url).pathname;
    if (path === "/v1/refunds") return respond(200, { data: [refund] });
    if (path === "/v1/disputes")
      return respond(200, {
        data: [
          disputeAnswered ? { ...dispute, status: "REPRESENTED", respondBy: undefined } : dispute,
        ],
      });
    if (path.startsWith("/v1/disputes/dp_1/") && request.method === "POST") {
      const text = await request.text();
      disputeCalls.push({
        path,
        key: request.headers.get("Idempotency-Key"),
        body: text ? JSON.parse(text) : undefined,
      });
      if (disputeCalls.length === 1 && path.endsWith("representment"))
        return respond(503, { code: "NETWORK_UNAVAILABLE" });
      disputeAnswered = true;
      return respond(200, { ...dispute, status: "REPRESENTED" });
    }
    if (path === "/v1/payments/pay_A/refunds" && request.method === "POST") {
      const body = (await request.json()) as { amount: { amountMinor: number } };
      refundCalls.push({ key: request.headers.get("Idempotency-Key"), body });
      if (body.amount.amountMinor > 5000) return respond(422, { code: "REFUND_EXCEEDS_CAPTURE" });
      return respond(201, { ...refund, id: "re_2", amount: { ...body.amount, currency: "EUR" } });
    }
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
        refunds: [
          { refundId: "re_0", paymentId: "pay_Z", amount: { amountMinor: 500, currency: "EUR" } },
        ],
        disputes: [
          {
            disputeId: "dp_0",
            paymentId: "pay_Y",
            type: "CHARGEBACK",
            amount: { amountMinor: -300, currency: "EUR" },
          },
        ],
        carriedOver: { amountMinor: 200, currency: "EUR" },
      });
    return respond(404, { code: "NOT_FOUND" });
  });
}

beforeEach(() => {
  refundCalls = [];
  disputeCalls = [];
  disputeAnswered = false;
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
    const refundRow = within(detail).getAllByRole("row")[2];
    expect(refundRow).toHaveTextContent("Refund of pay_Z");
    expect(refundRow).toHaveTextContent("−€5.00");
    const disputeRow = within(detail).getAllByRole("row")[3];
    expect(disputeRow).toHaveTextContent("Chargeback of pay_Y");
    expect(disputeRow).toHaveTextContent("−€3.00");
    expect(
      within(detail).getByText("Owed from earlier refunds and disputes").closest("tr"),
    ).toHaveTextContent("−€2.00");
  });

  it("answers a dispute with evidence, retrying with the same key after no answer", async () => {
    render(<App />);
    const tab = await screen.findByRole("button", { name: /Disputes/ });
    expect(tab).toHaveTextContent("1"); // one waits on the merchant
    await userEvent.click(tab);
    expect(screen.getByText("Needs your answer")).toBeInTheDocument();
    expect(screen.getByText("Never received it")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Answer" }));

    const form = screen.getByRole("form", { name: "Answer dispute" });
    expect(within(form).getByText(/Never arrived/)).toBeInTheDocument();
    await userEvent.type(within(form).getByLabelText("Evidence"), "Signed delivery note");
    await userEvent.click(within(form).getByRole("button", { name: "Send evidence" }));
    expect(await within(form).findByRole("alert")).toHaveTextContent("didn't answer");
    await userEvent.click(within(form).getByRole("button", { name: "Send evidence" }));

    expect(await screen.findByText("Evidence sent")).toBeInTheDocument();
    expect(disputeCalls).toHaveLength(2);
    expect(disputeCalls[1]).toEqual(disputeCalls[0]);
    expect(disputeCalls[0]?.body).toEqual({ evidence: "Signed delivery note" });
    expect(screen.queryByRole("button", { name: "Answer" })).not.toBeInTheDocument();
  });

  it("refunds part of a payment once, however often it is retried", async () => {
    render(<App />);
    expect(await screen.findByText(/€10.00 refunded/)).toBeInTheDocument();
    // Only what was captured and not yet refunded can be; the partly captured one too.
    expect(screen.getAllByRole("button", { name: /^Refund payment/ })).toHaveLength(2);
    await userEvent.click(screen.getByRole("button", { name: "Refund payment ending 0015" }));

    const form = screen.getByRole("form", { name: "Refund" });
    const amount = within(form).getByLabelText("Amount (EUR)");
    expect(amount).toHaveValue("50.00"); // €60 captured, €10 refunded
    await userEvent.clear(amount);
    await userEvent.type(amount, "50.01");
    expect(within(form).getByRole("button", { name: /^Refund €/ })).toBeDisabled();

    await userEvent.clear(amount);
    await userEvent.type(amount, "12.5");
    await userEvent.click(within(form).getByRole("button", { name: "Refund €12.50" }));

    await vi.waitFor(() => expect(screen.queryByRole("form", { name: "Refund" })).toBeNull());
    expect(refundCalls).toHaveLength(1);
    expect(refundCalls[0]?.body).toEqual({ amount: { amountMinor: 1250, currency: "EUR" } });
    expect(refundCalls[0]?.key).toMatch(/^[0-9a-f-]{36}$/);
  });

  it("explains a refund the processor refuses, and retries with the same key", async () => {
    render(<App />);
    await userEvent.click(
      await screen.findByRole("button", { name: "Refund payment ending 0015" }),
    );
    const form = screen.getByRole("form", { name: "Refund" });
    // Another tab refunded meanwhile: the processor says there is less left than the page thinks.
    const amount = within(form).getByLabelText("Amount (EUR)");
    await userEvent.clear(amount);
    await userEvent.type(amount, "50");
    vi.stubGlobal(
      "fetch",
      vi.fn(async (request: Request) => {
        refundCalls.push({ key: request.headers.get("Idempotency-Key"), body: null });
        return respond(422, { code: "REFUND_EXCEEDS_CAPTURE" });
      }),
    );
    await userEvent.click(within(form).getByRole("button", { name: "Refund €50.00" }));
    expect(await within(form).findByRole("alert")).toHaveTextContent("more than is left");
    await userEvent.click(within(form).getByRole("button", { name: "Refund €50.00" }));
    await vi.waitFor(() => expect(refundCalls).toHaveLength(2));
    expect(refundCalls[0]?.key).toBe(refundCalls[1]?.key);
  });

  it("lists refunds with their state", async () => {
    render(<App />);
    await userEvent.click(await screen.findByRole("button", { name: "Refunds" }));
    expect(screen.getByText("Pending")).toBeInTheDocument();
    expect(screen.getByText("−€10.00")).toBeInTheDocument();
  });

  it("signs out when the key stops working", async () => {
    sessionStorage.setItem("mooring.merchantKey", "sk_revoked");
    render(<App />);
    expect(await screen.findByLabelText("Secret API key")).toBeInTheDocument();
  });
});

describe("refund helpers", () => {
  it("knows what is left to refund", () => {
    expect(
      refundable({
        status: "SETTLED",
        capturedAmount: { amountMinor: 600 },
        refundedAmount: { amountMinor: 100 },
      }),
    ).toBe(500);
    expect(refundable({ status: "AUTHORIZED" })).toBe(0);
    expect(
      refundable({
        status: "CAPTURED",
        capturedAmount: { amountMinor: 600 },
        clearing: { status: "REJECTED" },
      }),
    ).toBe(0);
  });

  it("reads amounts the way people type them", () => {
    expect(parseAmount("12.5")).toBe(1250);
    expect(parseAmount("12,50")).toBe(1250);
    expect(parseAmount(" 7 ")).toBe(700);
    expect(parseAmount("1.234")).toBeNull();
    expect(parseAmount("-3")).toBeNull();
    expect(parseAmount("")).toBeNull();
  });
});

describe("dispute states", () => {
  it("says whose move it is", () => {
    expect(disputeState({ status: "OPEN" })).toMatchObject({ yourMove: true });
    expect(disputeState({ status: "REPRESENTED" }).yourMove).toBe(false);
    expect(disputeState({ status: "CLOSED", outcome: "WON" }).label).toBe("Won");
    expect(disputeState({ status: "CLOSED", outcome: "LOST" }).label).toBe("Lost");
    expect(disputeState({ status: "SOMETHING_NEW" }).label).toBe("SOMETHING_NEW");
  });

  it("keeps what disputes hold from refunds", () => {
    expect(
      refundable({
        status: "SETTLED",
        capturedAmount: { amountMinor: 6000 },
        refundedAmount: { amountMinor: 1000 },
        disputedAmount: { amountMinor: 2000 },
      }),
    ).toBe(3000);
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
