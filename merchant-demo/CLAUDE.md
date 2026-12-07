# merchant-demo

A tiny shop with a till. It exists only to make the end-to-end demo possible. It is a **client** of
the processor: it uses the processor's public API from `contracts/processor/` exactly like any real
merchant would, with an API key.

Keep it small: a basket, a total, and a "Charge" button that hands over to the processor's virtual
terminal. No business logic beyond that. Added in D1 ([design](../docs/design/D1-till.md)).

## Rules

- The API key never reaches the browser (ADR 0027). The page calls `/api/...` on its own origin; a
  proxy adds `Authorization: Bearer <key>` and forwards only the three calls the till makes. The
  allowlist is in `till/src/proxy.ts` (Vite, development) and `till/nginx.conf.template` (Compose);
  change both together.
- Results come from `GET /v1/terminal-sessions/{id}`, never from the URL the customer comes back with.

## Commands

From `merchant-demo/till/`:

- `pnpm dev`: the till on 5175, proxying `/api` to the processor on 8082 (`PROCESSOR_URL` and
  `MERCHANT_API_KEY` override; the default key is the development merchant's).
- `pnpm gen:api`: regenerates `src/api/schema.ts` from `contracts/processor/v1/payments.yaml`.
- `pnpm check`, `pnpm typecheck`, `pnpm test`, `pnpm build`: what CI runs.
- `docker build -t till .`: the Compose image (nginx serving the page and holding the key).
