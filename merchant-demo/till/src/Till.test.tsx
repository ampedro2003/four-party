import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { Done } from "./Done";
import { allowed } from "./proxy";
import { Till } from "./Till";

const ID = "ts_01JDQ7ZK3M8X4VYB2N6T9RCWHF";
const URL_ = `http://localhost:5174/t/${ID}#token`;

function session(overrides: Record<string, unknown> = {}) {
  return {
    id: ID,
    status: "OPEN",
    amount: { amountMinor: 350, currency: "EUR" },
    reference: "order-1",
    returnUrl: "http://localhost:5175/done",
    url: URL_,
    attemptsLeft: 5,
    createdAt: new Date().toISOString(),
    expiresAt: new Date(Date.now() + 600_000).toISOString(),
    ...overrides,
  };
}

function respond(status: number, body: unknown) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

/** A fake processor behind the till's proxy; records what was asked. */
function processor(sessionReply: () => Response) {
  const calls: Request[] = [];
  vi.stubGlobal(
    "fetch",
    vi.fn(async (request: Request) => {
      calls.push(request);
      if (request.url.endsWith("/api/v1/merchant")) {
        return respond(200, {
          id: "mer_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
          code: "coffee-corner",
          name: "Coffee Corner",
          mcc: "5814",
          city: "Lisboa",
          country: "PT",
        });
      }
      return sessionReply();
    }),
  );
  return calls;
}

beforeEach(() => sessionStorage.clear());
afterEach(() => vi.unstubAllGlobals());

describe("Till", () => {
  it("charges the basket total and opens the terminal", async () => {
    const calls = processor(() => respond(201, session()));
    const navigate = vi.fn();
    render(<Till navigate={navigate} />);

    await userEvent.click(screen.getByRole("button", { name: "Add Espresso, €1.20" }));
    await userEvent.click(screen.getByRole("button", { name: "Add Espresso, €1.20" }));
    await userEvent.click(screen.getByRole("button", { name: "Add Pastel de nata, €1.30" }));
    await userEvent.click(screen.getByRole("button", { name: "Remove one Espresso" }));
    expect(screen.getByTestId("total")).toHaveTextContent("€2.50");

    await userEvent.click(screen.getByRole("button", { name: "Charge €2.50" }));
    await waitFor(() => expect(navigate).toHaveBeenCalledWith(URL_));

    const create = calls.find((c) => c.method === "POST");
    expect(create?.url).toBe(`${window.location.origin}/api/v1/terminal-sessions`);
    expect(create?.headers.get("Authorization")).toBeNull(); // the proxy adds it (ADR 0027)
    const key = create?.headers.get("Idempotency-Key");
    expect(key).toBeTruthy();
    const body = await create?.json();
    expect(body).toEqual({
      amount: { amountMinor: 250, currency: "EUR" },
      reference: `order-${key?.slice(0, 8)}`,
      returnUrl: `${window.location.origin}/done`,
    });
  });

  it("an online order opens the checkout for the shop's customer", async () => {
    const calls = processor(() => respond(201, session({ channel: "ONLINE" })));
    const navigate = vi.fn();
    render(<Till navigate={navigate} />);
    await userEvent.click(screen.getByRole("button", { name: "Add Croissant, €1.80" }));
    await userEvent.click(screen.getByLabelText("Online order"));

    await userEvent.click(screen.getByRole("button", { name: "Check out €1.80" }));
    await waitFor(() => expect(navigate).toHaveBeenCalledWith(URL_));
    const body = await calls.find((c) => c.method === "POST")?.json();
    expect(body.channel).toBe("ONLINE");
    expect(body.customerRef).toBe("demo-customer");
  });

  it("ships an online order by capturing its payment, once", async () => {
    const calls: Request[] = [];
    const paid = session({
      status: "COMPLETED",
      channel: "ONLINE",
      payment: { id: "pay_01JDQ7ZK3M8X4VYB2N6T9RCWHF", status: "AUTHORIZED", last4: "0015" },
    });
    vi.stubGlobal(
      "fetch",
      vi.fn(async (request: Request) => {
        calls.push(request);
        if (request.method === "GET") return respond(200, paid);
        return respond(200, {
          id: "pay_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
          status: "CAPTURED",
          amount: { amountMinor: 350, currency: "EUR" },
          card: { bin: "489537", last4: "0015", expMonth: 12, expYear: 2029 },
          entryMode: "ECOMMERCE",
          createdAt: new Date().toISOString(),
          updatedAt: new Date().toISOString(),
        });
      }),
    );
    render(<Done sessionId={ID} />);

    await userEvent.click(await screen.findByRole("button", { name: "Ship and capture" }));
    expect(await screen.findByText("Shipped · payment captured")).toBeInTheDocument();
    const capture = calls.find((c) => c.method === "POST");
    expect(capture?.url).toBe(
      `${window.location.origin}/api/v1/payments/pay_01JDQ7ZK3M8X4VYB2N6T9RCWHF/capture`,
    );
    expect(capture?.headers.get("Idempotency-Key")).toBe("ship-pay_01JDQ7ZK3M8X4VYB2N6T9RCWHF");
  });

  it("reuses the order's key for the same basket and makes a new one when it changes", async () => {
    const calls = processor(() => respond(500, { code: "INTERNAL_ERROR" }));
    render(<Till navigate={vi.fn()} />);
    await userEvent.click(screen.getByRole("button", { name: "Add Croissant, €1.80" }));

    await userEvent.click(screen.getByRole("button", { name: "Charge €1.80" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("couldn't be started");
    await userEvent.click(screen.getByRole("button", { name: "Charge €1.80" }));
    await screen.findByRole("alert");
    await userEvent.click(screen.getByRole("button", { name: "Add one Croissant" }));
    await userEvent.click(screen.getByRole("button", { name: "Charge €3.60" }));
    await screen.findByRole("alert");

    const keys = calls
      .filter((c) => c.method === "POST")
      .map((c) => c.headers.get("Idempotency-Key"));
    expect(keys).toHaveLength(3);
    expect(keys[1]).toBe(keys[0]);
    expect(keys[2]).not.toBe(keys[0]);
  });

  it("keeps the basket when the processor can't be reached", async () => {
    processor(() => {
      throw new TypeError("Failed to fetch");
    });
    const navigate = vi.fn();
    render(<Till navigate={navigate} />);
    await userEvent.click(screen.getByRole("button", { name: "Add Orange juice, €2.50" }));
    await userEvent.click(screen.getByRole("button", { name: "Charge €2.50" }));

    expect(await screen.findByRole("alert")).toHaveTextContent("didn't answer");
    expect(screen.getByTestId("qty-juice")).toHaveTextContent("1");
    expect(navigate).not.toHaveBeenCalled();
  });

  it("can't charge an empty basket", () => {
    processor(() => respond(201, session()));
    render(<Till navigate={vi.fn()} />);
    expect(screen.getByRole("button", { name: "Charge €0.00" })).toBeDisabled();
  });
});

describe("Done", () => {
  it("shows the receipt for a paid session and clears the order", async () => {
    sessionStorage.setItem("till.basket", JSON.stringify({ lines: { nata: 1 }, orderKey: "k" }));
    processor(() =>
      respond(
        200,
        session({
          status: "COMPLETED",
          payment: {
            id: "pay_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
            status: "AUTHORIZED",
            last4: "0015",
            authorizationCode: "A1B2C3",
          },
        }),
      ),
    );
    render(<Done sessionId={ID} />);

    expect(await screen.findByRole("heading", { name: "Paid" })).toBeInTheDocument();
    expect(screen.getByTestId("receipt")).toHaveTextContent("€3.50");
    expect(screen.getByTestId("receipt")).toHaveTextContent("Card ending 0015");
    expect(screen.getByTestId("receipt")).toHaveTextContent("Auth A1B2C3");
    expect(JSON.parse(sessionStorage.getItem("till.basket") ?? "{}")).toEqual({
      lines: {},
      orderKey: null,
    });
  });

  it("links back to the payment while the session is open", async () => {
    processor(() => respond(200, session()));
    render(<Done sessionId={ID} />);
    expect(await screen.findByRole("link", { name: "Back to payment" })).toHaveAttribute(
      "href",
      URL_,
    );
  });

  it("keeps the order but drops its key when the session closed unpaid", async () => {
    sessionStorage.setItem("till.basket", JSON.stringify({ lines: { nata: 1 }, orderKey: "k" }));
    processor(() => respond(200, session({ status: "CLOSED", attemptsLeft: 0 })));
    render(<Done sessionId={ID} />);

    expect(await screen.findByRole("heading", { name: "Not paid" })).toBeInTheDocument();
    expect(JSON.parse(sessionStorage.getItem("till.basket") ?? "{}")).toEqual({
      lines: { nata: 1 },
      orderKey: null,
    });
  });

  it("says so for a missing or unknown session", async () => {
    processor(() => respond(404, { code: "NOT_FOUND" }));
    const { unmount } = render(<Done sessionId={null} />);
    expect(
      screen.getByRole("heading", { name: "We couldn't find this payment" }),
    ).toBeInTheDocument();
    unmount();

    render(<Done sessionId={ID} />);
    expect(
      await screen.findByRole("heading", { name: "We couldn't find this payment" }),
    ).toBeInTheDocument();
  });
});

describe("proxy allowlist (ADR 0027)", () => {
  it("forwards only the till's four calls", () => {
    expect(allowed("POST", "/api/v1/payments/pay_01JDQ7ZK3M8X4VYB2N6T9RCWHF/capture")).toBe(true);
    expect(allowed("POST", "/api/v1/payments/pay_01JDQ7ZK3M8X4VYB2N6T9RCWHF/refunds")).toBe(false);
    expect(allowed("GET", "/api/v1/payments/pay_01JDQ7ZK3M8X4VYB2N6T9RCWHF/capture")).toBe(false);
    expect(allowed("GET", "/api/v1/merchant")).toBe(true);
    expect(allowed("POST", "/api/v1/terminal-sessions")).toBe(true);
    expect(allowed("GET", `/api/v1/terminal-sessions/${ID}`)).toBe(true);
    expect(allowed("GET", `/api/v1/terminal-sessions/${ID}?x=1`)).toBe(true);

    expect(allowed("POST", "/api/v1/payments")).toBe(false);
    expect(allowed("GET", "/api/v1/payments")).toBe(false);
    expect(allowed("POST", `/api/v1/terminal-sessions/${ID}`)).toBe(false);
    expect(allowed("GET", "/api/v1/terminal-sessions")).toBe(false);
    expect(allowed("GET", "/api/v1/terminal-sessions/../payments")).toBe(false);
    expect(allowed("DELETE", "/api/v1/merchant")).toBe(false);
    expect(allowed("GET", "/api/admin/v1/merchants")).toBe(false);
    expect(allowed(undefined, undefined)).toBe(false);
  });
});
