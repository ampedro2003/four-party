import createClient from "openapi-fetch";
import type { components, paths } from "./schema";

export type Session = components["schemas"]["TerminalSession"];

/** A failed call; screens branch on `code` (conventions §5), never on the text. */
export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
  ) {
    super(code);
  }
}

// The till's own origin; its proxy adds the API key (ADR 0027). fetch is looked up per call, so
// tests can stub it.
const api = createClient<paths>({
  baseUrl: `${globalThis.location?.origin ?? ""}/api`,
  fetch: (request) => globalThis.fetch(request),
});

function fail(status: number, error: unknown): never {
  const code =
    typeof error === "object" && error !== null && "code" in error
      ? String((error as { code: unknown }).code)
      : status === 0
        ? "NETWORK"
        : "UNKNOWN";
  throw new ApiError(status, code);
}

async function call<T>(
  request: () => Promise<{ data?: T; error?: unknown; response: Response }>,
): Promise<T> {
  try {
    const { data, error, response } = await request();
    if (data) return data;
    return fail(response.status, error);
  } catch (e) {
    if (e instanceof ApiError) throw e;
    return fail(0, null);
  }
}

/** The shop's one demo customer: online, the checkout offers (and saves) their cards (ADR 0042). */
export const DEMO_CUSTOMER = "demo-customer";

export function createSession(
  amountMinor: number,
  orderKey: string,
  returnUrl: string,
  online = false,
): Promise<Session> {
  return call(() =>
    api.POST("/v1/terminal-sessions", {
      params: { header: { "Idempotency-Key": orderKey } },
      body: {
        amount: { amountMinor, currency: "EUR" },
        reference: `order-${orderKey.slice(0, 8)}`,
        returnUrl,
        ...(online ? { channel: "ONLINE" as const, customerRef: DEMO_CUSTOMER } : {}),
      },
    }),
  );
}

export type Payment = components["schemas"]["Payment"];

/**
 * Captures an online order's payment when it ships. The key is the payment's own, so pressing again
 * (or retrying after no answer) never captures twice.
 */
export function capturePayment(paymentId: string): Promise<Payment> {
  return call(() =>
    api.POST("/v1/payments/{id}/capture", {
      params: { path: { id: paymentId }, header: { "Idempotency-Key": `ship-${paymentId}` } },
    }),
  );
}

export function getSession(id: string): Promise<Session> {
  return call(() => api.GET("/v1/terminal-sessions/{id}", { params: { path: { id } } }));
}

export type Merchant = components["schemas"]["Merchant"];

export function getMerchant(): Promise<Merchant> {
  return call(() => api.GET("/v1/merchant"));
}
