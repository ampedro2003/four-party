import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { act, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { MemoryRouter, Route, Routes } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { IssuedCard } from "../api/client";
import { CardDetails, Cards, groupInFours, REVEAL_MS } from "./Cards";

const CARD: IssuedCard = {
  id: "crd_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
  name: "Online shopping",
  last4: "4821",
  expMonth: 12,
  expYear: 2029,
  status: "ACTIVE",
  limits: { perPaymentMinor: 100_000, dailyMinor: 200_000, currency: "EUR" },
  blockedCategories: [],
  accountId: "acc_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
  createdAt: "2026-12-01T10:00:00.000Z",
} as IssuedCard;

type Sent = { method: string; path: string; body: unknown; key: string | null };

function fakeApi(card: IssuedCard, extra?: (r: Request) => Response | undefined) {
  const sent: Sent[] = [];
  let current = card;
  vi.stubGlobal(
    "fetch",
    vi.fn(async (request: Request) => {
      const path = new URL(request.url).pathname;
      const body =
        request.method === "GET" || request.method === "DELETE"
          ? undefined
          : await request.clone().json();
      sent.push({
        method: request.method,
        path,
        body,
        key: request.headers.get("Idempotency-Key"),
      });
      const answer = extra?.(request);
      if (answer) return answer;
      if (request.method === "PATCH") {
        current = { ...current, ...(body as object) } as IssuedCard;
        return Response.json(current);
      }
      if (path.endsWith("/details"))
        return Response.json({
          number: "4895370000004821",
          expMonth: 12,
          expYear: 2029,
          cvv: "123",
        });
      if (path === "/v1/cards") return Response.json({ data: [current] });
      return Response.json({});
    }),
  );
  return sent;
}

function renderAt(url: string) {
  const client = new QueryClient({
    defaultOptions: { mutations: { retry: false }, queries: { retry: false } },
  });
  return render(
    <QueryClientProvider client={client}>
      <MemoryRouter initialEntries={[url]}>
        <Routes>
          <Route path="/cards" element={<Cards />} />
          <Route path="/cards/:cardId" element={<CardDetails />} />
        </Routes>
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

describe("Cards", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.useRealTimers();
  });

  it("groups the number in fours", () => {
    expect(groupInFours("4895370000004821")).toBe("4895 3700 0000 4821");
  });

  it("lists cards by name and last four digits only", async () => {
    fakeApi(CARD);
    renderAt("/cards");
    expect(await screen.findByRole("link", { name: "Online shopping, ending 4821" })).toBeTruthy();
    expect(screen.getByText("•••• •••• •••• 4821")).toBeTruthy();
  });

  it("issues a card with an idempotency key", async () => {
    const sent = fakeApi(CARD, (r) =>
      r.method === "POST" ? Response.json(CARD, { status: 201 }) : undefined,
    );
    const user = userEvent.setup();
    renderAt("/cards");
    await user.click(await screen.findByRole("button", { name: "New card" }));
    await user.type(screen.getByLabelText("Name"), "Travel");
    await user.click(screen.getByRole("button", { name: "Create card" }));
    await waitFor(() => expect(sent.some((s) => s.method === "POST")).toBe(true));
    const post = sent.find((s) => s.method === "POST");
    expect(post?.body).toEqual({ name: "Travel" });
    expect(post?.key).toBeTruthy();
  });

  it("reveals details and hides them again after 30 seconds", async () => {
    fakeApi(CARD);
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    renderAt(`/cards/${CARD.id}`);
    await user.click(await screen.findByRole("button", { name: "Show details" }));
    expect(await screen.findByText("4895 3700 0000 4821")).toBeTruthy();
    expect(screen.getByText("123")).toBeTruthy();
    act(() => {
      vi.advanceTimersByTime(REVEAL_MS);
    });
    await waitFor(() => expect(screen.queryByText("4895 3700 0000 4821")).toBeNull());
  });

  it("freezes with a PATCH of the status", async () => {
    const sent = fakeApi(CARD);
    const user = userEvent.setup();
    renderAt(`/cards/${CARD.id}`);
    await user.click(await screen.findByRole("button", { name: "Freeze card" }));
    await waitFor(() =>
      expect(sent.find((s) => s.method === "PATCH")?.body).toEqual({ status: "FROZEN" }),
    );
  });

  it("blocks a category and sends the whole list", async () => {
    const sent = fakeApi(CARD);
    const user = userEvent.setup();
    renderAt(`/cards/${CARD.id}`);
    await user.click(await screen.findByRole("button", { name: "Gambling" }));
    await waitFor(() =>
      expect(sent.find((s) => s.method === "PATCH")?.body).toEqual({
        blockedCategories: ["GAMBLING"],
      }),
    );
  });

  it("refuses a per-payment limit above the daily one without calling the API", async () => {
    const sent = fakeApi(CARD);
    const user = userEvent.setup();
    renderAt(`/cards/${CARD.id}`);
    const perPayment = await screen.findByLabelText("Per payment (€)");
    await user.clear(perPayment);
    await user.type(perPayment, "3000");
    await user.click(screen.getByRole("button", { name: "Save limits" }));
    expect(await screen.findByText(/can't be lower than the per-payment/)).toBeTruthy();
    expect(sent.some((s) => s.method === "PATCH")).toBe(false);
  });

  it("cancels only after confirming", async () => {
    const sent = fakeApi(CARD);
    const user = userEvent.setup();
    renderAt(`/cards/${CARD.id}`);
    await user.click(await screen.findByRole("button", { name: "Cancel card" }));
    expect(sent.some((s) => s.method === "DELETE")).toBe(false);
    await user.click(screen.getByRole("button", { name: "Keep it" }));
    expect(sent.some((s) => s.method === "DELETE")).toBe(false);
  });
});
