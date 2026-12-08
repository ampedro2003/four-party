import createClient from "openapi-fetch";
import type { components, paths } from "./schema";

export type Merchant = components["schemas"]["Merchant"];
export type Payment = components["schemas"]["Payment"];
export type Payout = components["schemas"]["Payout"];
export type Refund = components["schemas"]["Refund"];
export type Dispute = components["schemas"]["Dispute"];

/** A failed call. The screen branches on `code` (conventions §5), never on the text. */
export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
  ) {
    super(code);
  }
}

// Same origin as the page (Vite or nginx forward /v1 to the processor); absolute, because fetch
// outside a browser needs a base. fetch is looked up per call, so tests can stub it.
const api = createClient<paths>({
  baseUrl: globalThis.location?.origin ?? "",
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
  send: () => Promise<{ data?: T; error?: unknown; response: Response }>,
): Promise<T> {
  try {
    const { data, error, response } = await send();
    if (data) return data;
    return fail(response.status, error);
  } catch (e) {
    if (e instanceof ApiError) throw e;
    return fail(0, null);
  }
}

/** The merchant API, with the key the merchant signed in with (ADR 0032). */
export function merchantApi(key: string) {
  const headers = { Authorization: `Bearer ${key}` };
  return {
    merchant: () => call(() => api.GET("/v1/merchant", { headers })),
    payments: () => call(() => api.GET("/v1/payments", { headers })).then((page) => page.data),
    payouts: () => call(() => api.GET("/v1/payouts", { headers })).then((page) => page.data),
    payout: (id: string) =>
      call(() => api.GET("/v1/payouts/{id}", { headers, params: { path: { id } } })),
    refunds: () => call(() => api.GET("/v1/refunds", { headers })).then((page) => page.data),
    /** Empty against a processor older than 1.5.0, so the rest of the dashboard still loads. */
    disputes: () =>
      call(() => api.GET("/v1/disputes", { headers }))
        .then((page) => page.data)
        .catch((): Dispute[] => []),
    /** Answering is naturally idempotent (the network returns an answered dispute as it is). */
    acceptDispute: (id: string, idempotencyKey: string) =>
      call(() =>
        api.POST("/v1/disputes/{id}/acceptance", {
          headers,
          params: { path: { id }, header: { "Idempotency-Key": idempotencyKey } },
        }),
      ),
    representDispute: (id: string, evidence: string, idempotencyKey: string) =>
      call(() =>
        api.POST("/v1/disputes/{id}/representment", {
          headers,
          params: { path: { id }, header: { "Idempotency-Key": idempotencyKey } },
          body: { evidence },
        }),
      ),
    /** One key per refund the merchant means to make: a retry with it never refunds twice. */
    refund: (paymentId: string, amountMinor: number, currency: string, idempotencyKey: string) =>
      call(() =>
        api.POST("/v1/payments/{id}/refunds", {
          headers,
          params: { path: { id: paymentId }, header: { "Idempotency-Key": idempotencyKey } },
          body: { amount: { amountMinor, currency } },
        }),
      ),
  };
}

export type MerchantApi = ReturnType<typeof merchantApi>;
