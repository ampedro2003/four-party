# merchant-demo

A tiny shop with a till. It exists only to make the end-to-end demo possible. It is a **client** of
the processor: it uses the processor's public API from `contracts/processor/` exactly like any real
merchant would, with an API key.

Keep it small: a basket, a total, and a "pay" button that hands over to the processor's virtual
terminal. No business logic beyond that. Added in D1.
