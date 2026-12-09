import createClient, { type Middleware } from "openapi-fetch";
import { session } from "../session/session";
import type { components, paths } from "./schema";

export type User = components["schemas"]["User"];
export type Account = components["schemas"]["Account"];
export type Transaction = components["schemas"]["Transaction"];
export type Operation = components["schemas"]["Operation"];
export type FundingCard = components["schemas"]["FundingCard"];
export type BankAccount = components["schemas"]["BankAccount"];
export type UserLookup = components["schemas"]["UserLookup"];
export type IssuedCard = components["schemas"]["Card"];
export type RevealedCard = components["schemas"]["RevealedCard"];
export type MerchantCategory = components["schemas"]["MerchantCategory"];
export type UpdateCard = components["schemas"]["UpdateCardRequest"];
export type Dispute = components["schemas"]["Dispute"];
export type DisputeReason = components["schemas"]["DisputeReason"];
export type FxQuote = components["schemas"]["FxQuote"];
export type Asset = components["schemas"]["Asset"];
export type Holding = components["schemas"]["Holding"];
export type InvestmentQuote = components["schemas"]["InvestmentQuote"];
export type InvestmentOrder = components["schemas"]["InvestmentOrder"];
export type Problem = {
  code: string;
  title: string;
  status: number;
  detail?: string;
  errors?: { field: string; message: string }[];
};

/** A failed call. Screens branch on `code` (conventions §5), never on the text. */
export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly problem: Problem | null,
  ) {
    super(problem?.detail ?? problem?.title ?? `HTTP ${status}`);
  }

  get code(): string {
    return this.problem?.code ?? (this.status === 0 ? "NETWORK" : "UNKNOWN");
  }

  fieldError(field: string): string | undefined {
    return this.problem?.errors?.find((error) => error.field === field)?.message;
  }
}

/** Adds the bearer token; a 401 on an authenticated call ends the session. */
const auth: Middleware = {
  onRequest({ request }) {
    const token = session.token();
    if (token) request.headers.set("Authorization", `Bearer ${token}`);
    return request;
  },
  onResponse({ request, response }) {
    if (response.status === 401 && request.headers.has("Authorization")) session.logOut();
    return response;
  },
};

export const api = createClient<paths>({
  baseUrl: globalThis.location?.origin ?? "",
  // Look fetch up on every call instead of capturing it once, so tests (and polyfills) can replace it.
  fetch: (request) => globalThis.fetch(request),
});
api.use(auth);

type Result<T> = { data?: T; error?: unknown; response: Response };

/** Unwraps an openapi-fetch result: the data, or an ApiError carrying the Problem Details body. */
export async function call<T>(request: Promise<Result<T>>): Promise<T> {
  let result: Result<T>;
  try {
    result = await request;
  } catch {
    throw new ApiError(0, null); // network failure: the request may or may not have arrived
  }
  // A 204 (a DELETE) has no body: it succeeded all the same.
  if (result.response.ok && (result.data !== undefined || result.response.status === 204)) {
    return result.data as T;
  }
  throw new ApiError(result.response.status, (result.error as Problem | undefined) ?? null);
}

/**
 * True when we can't know whether the server did the work: the request may have committed and only the
 * answer got lost (no response, a 5xx, or "still in progress"). A timeout means "unknown", not "failed"
 * (conventions §7): the only safe next step is to retry the SAME request with the SAME key.
 */
export function isAmbiguous(error: unknown): boolean {
  if (!(error instanceof ApiError)) return true;
  return (
    error.code === "NETWORK" || error.status >= 500 || error.code === "IDEMPOTENCY_KEY_IN_PROGRESS"
  );
}

/** A fresh Idempotency-Key for one user attempt (ADR 0013). */
export function newIdempotencyKey(): string {
  return crypto.randomUUID();
}
