# N2 app: visual refresh and money screens

- **Status:** Built (PR `feature/app-n2`)
- **Date:** 2026-12-06
- **Builds on:** N1-app design, ADR 0013, the N2 design (`N2-money-in-and-out.md`)

The N1 app was judged too plain, without motion, and weak on type and brand. N2 also needs the screens
for moving money. The user delegated the visual decisions (no mockup round); they are recorded here.

## Visual direction

| Decision | Why |
|---|---|
| **Display typeface: Space Grotesk** (variable, self-hosted via Fontsource) for balances, titles and the wordmark; Inter stays for body text | Geometric, a little quirky, very legible in figures; gives the brand a voice without hurting reading |
| **Brand gradient** blue → violet (`--gradient-brand`) on the balance card, primary buttons, logo mark and success discs | One recognisable signature instead of a flat accent; used sparingly so it still means "this is Cais" |
| **Balance card** on Home: the gradient with a soft highlight and a coloured shadow; actions as frosted round buttons on it (Add, Send, Withdraw, Details) | Colour and depth where the eye lands first; the four money actions in reach |
| **Tinted backdrop**: a faint brand glow at the top of every screen | Surfaces stop looking flat without adding noise |
| **A real logo mark**: an open "C" with a dot (a coin landing), drawn as SVG | Replaces the letter in a box |
| **Status colours**: amber for "Processing", red for failed or returned, green for money in | Operations now have states; they need a quiet, consistent signal |
| **Illustrated empty state**: a small card-and-coin drawing in brand colours | An empty account should feel like a start, not an error |

## Motion

**Decided: CSS only, no motion library.** ADR 0013 is therefore unchanged. Everything N2 needs (screens
rising in, list rows arriving one after another, the sheet sliding up, a success tick that pops and draws
itself, a pulsing "Processing" dot, the balance counting to its new value) is a few keyframes and one
small `requestAnimationFrame` hook that already existed. A library (Framer Motion, ~50 KB) would earn its
place for shared-element or gesture-driven transitions, which no screen has yet. Revisit then.

- All durations come from tokens; `prefers-reduced-motion: reduce` sets them to zero, and the count-up
  and tick drawing are skipped.
- List stagger: each row sets `--i` (its index); delay is `--i × --stagger` (40 ms).

## Money screens

- **Send** (`/send`): email → lookup (`USER_NOT_FOUND`, `CANNOT_TRANSFER_TO_SELF` explained) → amount
  with "€x available" and an optional note → confirm ("You're sending €12.50 to Ana S.") → success.
- **Add money** (`/add`, replaces the N1 sheet and stops using the sandbox top-up): choose a linked card,
  add a card (number, MM/YY, security code; sandbox cards are listed under the form), or see your IBAN for
  a bank transfer. Then amount (presets) → `202` → the screen follows the operation every second until
  it settles: "Processing", then the success moment or the reason it failed.
- **Withdraw** (`/withdraw`): choose or add a bank account → amount → follows the operation the same way.
  "Carry on in the background" leaves; history keeps showing "Processing".
- **Activity rows** show the counterparty's note, an icon per transaction type, and the operation's
  status chip ("Processing", "Returned", "Failed").
- **Profile** lists cards and bank accounts, each removable. Adding happens where it is needed (in Add
  money and Withdraw), so there is one form for each, not two.

## Idempotency in the app

The N1 sheet's rules are now one hook, `useAttempt(scope)` (`api/attempts.ts`), used by every screen that
moves money or links something:

- one key per attempt; the key is reused only for exactly the same body;
- a definite answer (success or a 4xx) clears the attempt;
- an unknown outcome (network, 5xx, in progress) locks the inputs and offers only "Try again" with the
  same key and body. The attempt survives leaving the screen; coming back reopens it on the locked step.

Card details are never kept outside the form's own state (ADR 0016).
