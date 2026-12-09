import createClient from "openapi-fetch";
import type { components, paths } from "./schema";

export type Session = components["schemas"]["TerminalSession"];

/** A failed call. The screen branches on `code` (conventions §5), never on the text. */
export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
  ) {
    super(code);
  }
}

/** The session this page was opened for: `/t/<id>#<token>` (ADR 0026). */
export function sessionFromLocation(location: Location): { id: string; token: string } | null {
  const match = /^\/t\/(ts_[0-9A-Z]{26})\/?$/.exec(location.pathname);
  const token = location.hash.replace(/^#/, "");
  return match?.[1] && token ? { id: match[1], token } : null;
}

// Same origin as the page (ADR 0026); absolute, because fetch outside a browser needs a base.
// fetch is looked up per call, so tests can stub it.
const api = createClient<paths>({
  baseUrl: `${globalThis.location?.origin ?? ""}/terminal`,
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

export async function getSession(id: string, token: string): Promise<Session> {
  try {
    const { data, error, response } = await api.GET("/v1/sessions/{id}", {
      params: { path: { id } },
      headers: { Authorization: `Bearer ${token}` },
    });
    if (data) return data;
    return fail(response.status, error);
  } catch (e) {
    if (e instanceof ApiError) throw e;
    return fail(0, null);
  }
}

export type Card = { number: string; expMonth: number; expYear: number; cvv?: string };
export type SavedCard = components["schemas"]["SavedCard"];
export type EntryMode = "CONTACTLESS" | "CHIP" | "ECOMMERCE";

/** How an attempt pays: a card (and, online, whether to save it) or a saved card (ADR 0042). */
export type Method =
  | { card: Card; entryMode: EntryMode; saveCard?: boolean }
  | { savedCardId: string; entryMode: "ECOMMERCE" };

export async function paySession(
  id: string,
  token: string,
  attemptKey: string,
  method: Method,
  challengeCode?: string,
): Promise<Session> {
  try {
    const { data, error, response } = await api.POST("/v1/sessions/{id}/payments", {
      params: { path: { id }, header: { "Idempotency-Key": attemptKey } },
      headers: { Authorization: `Bearer ${token}` },
      body: { ...method, ...(challengeCode ? { challengeCode } : {}) },
    });
    if (data) return data;
    return fail(response.status, error);
  } catch (e) {
    if (e instanceof ApiError) throw e;
    return fail(0, null);
  }
}
