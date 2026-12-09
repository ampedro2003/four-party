# merchant-demo: Coffee Corner's till

A tiny shop that uses only the processor's public API, as any merchant would:
1. Build a basket.
2. Choose "In the shop" or "Online order".
3. Check out on the processor's hosted page.

Online orders stay authorized until you press "Ship and capture".

| Part | What | Port |
|---|---|---|
| [`till/`](till/) | The till (React), served by nginx that holds the merchant's key | 5175 |

## Run it

```sh
cd merchant-demo/till && pnpm install && pnpm dev    # http://localhost:5175, /api proxied to the processor on 8082
```

It needs the processor running, and the network and neobank behind it for a payment to go through. The
simplest way is the whole demo (root [README](../README.md)). `PROCESSOR_URL` and `MERCHANT_API_KEY`
override the defaults.

## Test it

```sh
cd merchant-demo/till && pnpm check && pnpm typecheck && pnpm test
```

## Read more

- **Rules:** [CLAUDE.md](CLAUDE.md).
- **Design doc:** [D1](../docs/design/D1-till.md).
- **Online orders:** [PR8](../docs/design/PR8-online-payments.md).
