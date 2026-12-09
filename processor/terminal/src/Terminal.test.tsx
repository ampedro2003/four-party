import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { sessionFromLocation } from "./api/client";
import { parseExpiry } from "./format";
import { Terminal } from "./Terminal";

const ID = "ts_01JDQ7ZK3M8X4VYB2N6T9RCWHF";

function session(overrides: Record<string, unknown> = {}) {
  return {
    id: ID,
    status: "OPEN",
    merchant: { name: "Coffee Corner", city: "Lisboa" },
    amount: { amountMinor: 350, currency: "EUR" },
    returnUrl: "http://localhost:5175/done",
    attemptsLeft: 5,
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

afterEach(() => vi.unstubAllGlobals());

describe("Terminal", () => {
  it("shows the merchant and amount, pays, and links back to the shop", async () => {
    const calls: Request[] = [];
    vi.stubGlobal(
      "fetch",
      vi.fn(async (request: Request) => {
        calls.push(request);
        if (request.method === "GET") return respond(200, session());
        return respond(
          201,
          session({
            status: "COMPLETED",
            payment: {
              id: "pay_1",
              status: "AUTHORIZED",
              last4: "0015",
              authorizationCode: "A1B2C3",
            },
          }),
        );
      }),
    );
    render(<Terminal id={ID} token="tok" />);

    expect(await screen.findByTestId("amount")).toHaveTextContent("€3.50");
    expect(screen.getByText("Coffee Corner")).toBeInTheDocument();

    await userEvent.type(screen.getByLabelText("Card number"), "4895370000000015");
    await userEvent.type(screen.getByLabelText("Expiry"), "12/29");
    await userEvent.click(screen.getByRole("button", { name: "Pay" }));

    expect(await screen.findByText("Approved")).toBeInTheDocument();
    const back = screen.getByRole("link", { name: "Back to Coffee Corner" });
    expect(back).toHaveAttribute("href", `http://localhost:5175/done?session=${ID}`);

    const pay = calls.find((c) => c.method === "POST");
    expect(pay?.headers.get("Authorization")).toBe("Bearer tok");
    expect(pay?.headers.get("Idempotency-Key")).toBeTruthy();
    expect(await pay?.json()).toEqual({
      card: { number: "4895370000000015", expMonth: 12, expYear: 2029 },
      entryMode: "CONTACTLESS",
    });
  });

  it("explains a decline and lets the customer try another card", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn(async (request: Request) =>
        request.method === "GET"
          ? respond(200, session())
          : respond(
              201,
              session({
                attemptsLeft: 4,
                payment: {
                  id: "pay_1",
                  status: "DECLINED",
                  last4: "0015",
                  declineReason: "INSUFFICIENT_FUNDS",
                },
              }),
            ),
      ),
    );
    render(<Terminal id={ID} token="tok" />);
    await userEvent.type(await screen.findByLabelText("Card number"), "4895370000000015");
    await userEvent.type(screen.getByLabelText("Expiry"), "12/29");
    await userEvent.click(screen.getByRole("button", { name: "Pay" }));

    expect(await screen.findByText("Not enough money on this card.")).toBeInTheDocument();
    expect(screen.getByText(/4 attempts left/)).toBeInTheDocument();
    expect(screen.getByLabelText("Card number")).toHaveValue("");
  });

  it("retries an unknown outcome with the same key", async () => {
    const keys: (string | null)[] = [];
    let posts = 0;
    vi.stubGlobal(
      "fetch",
      vi.fn(async (request: Request) => {
        if (request.method === "GET") return respond(200, session());
        keys.push(request.headers.get("Idempotency-Key"));
        posts++;
        if (posts === 1) throw new TypeError("network down");
        return respond(
          201,
          session({
            status: "COMPLETED",
            payment: { id: "p", status: "AUTHORIZED", last4: "0015", authorizationCode: "A1B2C3" },
          }),
        );
      }),
    );
    render(<Terminal id={ID} token="tok" />);
    await userEvent.type(await screen.findByLabelText("Card number"), "4895370000000015");
    await userEvent.type(screen.getByLabelText("Expiry"), "12/29");
    await userEvent.click(screen.getByRole("button", { name: "Pay" }));
    await userEvent.click(await screen.findByRole("button", { name: "Try again" }));

    await waitFor(() => expect(screen.getByText("Approved")).toBeInTheDocument());
    expect(keys).toHaveLength(2);
    expect(keys[0]).toBe(keys[1]);
  });

  it("online: asks for the bank's code and sends the same attempt with it", async () => {
    const posts: { key: string | null; body: Record<string, unknown> }[] = [];
    vi.stubGlobal(
      "fetch",
      vi.fn(async (request: Request) => {
        if (request.method === "GET") {
          return respond(
            200,
            session({ channel: "ONLINE", amount: { amountMinor: 4500, currency: "EUR" } }),
          );
        }
        const body = await request.json();
        posts.push({ key: request.headers.get("Idempotency-Key"), body });
        if (!body.challengeCode) return respond(422, { code: "AUTHENTICATION_REQUIRED" });
        return respond(
          201,
          session({
            channel: "ONLINE",
            status: "COMPLETED",
            payment: { id: "p", status: "AUTHORIZED", last4: "0015", authorizationCode: "A1B2C3" },
          }),
        );
      }),
    );
    render(<Terminal id={ID} token="tok" />);
    await userEvent.type(await screen.findByLabelText("Card number"), "4895370000000015");
    await userEvent.type(screen.getByLabelText("Expiry"), "12/29");
    await userEvent.type(screen.getByLabelText("Security code"), "123");
    await userEvent.click(screen.getByRole("button", { name: "Pay" }));

    expect(await screen.findByText("Confirm it's you")).toBeInTheDocument();
    await userEvent.type(screen.getByLabelText("Code"), "123456");
    await userEvent.click(screen.getByRole("button", { name: "Confirm" }));

    expect(await screen.findByText("Paid")).toBeInTheDocument();
    expect(posts).toHaveLength(2);
    expect(posts[1]?.key).toBe(posts[0]?.key);
    expect(posts[0]?.body).toEqual({
      card: { number: "4895370000000015", expMonth: 12, expYear: 2029, cvv: "123" },
      entryMode: "ECOMMERCE",
    });
    expect(posts[1]?.body.challengeCode).toBe("123456");
    expect(screen.getByText("Mooring · secure checkout")).toBeInTheDocument();
  });

  it("online: pays with a saved card by its id, and offers to save a new one", async () => {
    const bodies: Record<string, unknown>[] = [];
    const saved = [{ id: "sc_1", last4: "0015", expMonth: 12, expYear: 2029, status: "ACTIVE" }];
    vi.stubGlobal(
      "fetch",
      vi.fn(async (request: Request) => {
        if (request.method === "GET")
          return respond(200, session({ channel: "ONLINE", savedCards: saved }));
        bodies.push(await request.json());
        return respond(
          201,
          session({
            channel: "ONLINE",
            savedCards: saved,
            status: "COMPLETED",
            payment: { id: "p", status: "AUTHORIZED", last4: "0015", authorizationCode: "A1B2C3" },
          }),
        );
      }),
    );
    render(<Terminal id={ID} token="tok" />);

    expect(await screen.findByLabelText("Card ••0015 · 12/29")).toBeChecked();
    await userEvent.click(screen.getByLabelText("Another card"));
    expect(screen.getByLabelText("Save this card for next time")).toBeInTheDocument();
    await userEvent.click(screen.getByLabelText("Card ••0015 · 12/29"));
    await userEvent.click(screen.getByRole("button", { name: "Pay" }));

    expect(await screen.findByText("Saved for next time")).toBeInTheDocument();
    expect(bodies).toEqual([{ savedCardId: "sc_1", entryMode: "ECOMMERCE" }]);
  });

  it("says when the link is broken", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn(async () => respond(401, { code: "UNAUTHORIZED" })),
    );
    render(<Terminal id={ID} token="bad" />);
    expect(await screen.findByText("This payment link doesn't work")).toBeInTheDocument();
  });
});

describe("helpers", () => {
  it("reads the session from the URL, token from the fragment", () => {
    expect(sessionFromLocation({ pathname: `/t/${ID}`, hash: "#abc" } as Location)).toEqual({
      id: ID,
      token: "abc",
    });
    expect(sessionFromLocation({ pathname: `/t/${ID}`, hash: "" } as Location)).toBeNull();
    expect(sessionFromLocation({ pathname: "/", hash: "#abc" } as Location)).toBeNull();
  });

  it("parses expiry", () => {
    expect(parseExpiry("12/29")).toEqual({ month: 12, year: 2029 });
    expect(parseExpiry("13/29")).toBeNull();
    expect(parseExpiry("1229")).toBeNull();
  });
});
