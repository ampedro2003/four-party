/**
 * What the till's proxy forwards to the processor (ADR 0027). The API key is added on the way, so
 * only these calls may go through; everything else answers 404 at the proxy. The nginx
 * configuration for Compose lists the same four routes.
 */
const ROUTES: ReadonlyArray<{ method: string; path: RegExp }> = [
  { method: "GET", path: /^\/api\/v1\/merchant$/ },
  { method: "POST", path: /^\/api\/v1\/terminal-sessions$/ },
  { method: "GET", path: /^\/api\/v1\/terminal-sessions\/ts_[0-9A-Z]{26}$/ },
  // Shipping an online order captures its payment (ADR 0042).
  { method: "POST", path: /^\/api\/v1\/payments\/pay_[0-9A-Z]{26}\/capture$/ },
];

export function allowed(method: string | undefined, url: string | undefined): boolean {
  const path = (url ?? "").split("?")[0] ?? "";
  return ROUTES.some((route) => route.method === method && route.path.test(path));
}
