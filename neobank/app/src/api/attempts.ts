import { useState } from "react";
import { isAmbiguous, newIdempotencyKey } from "./client";

/** One user attempt at a money movement: its Idempotency-Key and exactly what was sent with it. */
export type Attempt<B> = { key: string; body: B };

/**
 * Attempts whose outcome we couldn't learn (the answer was lost), per scope (for example
 * "transfer:acc_…"). Kept outside components so leaving and coming back resumes the attempt instead of
 * starting a new one with a new key, which could move the money twice. In memory only: after a reload
 * the balance is fetched fresh anyway.
 */
const unresolved = new Map<string, Attempt<unknown>>();

const same = (a: unknown, b: unknown) => JSON.stringify(a) === JSON.stringify(b);

/**
 * The one-key-per-attempt rules of ADR 0013 and conventions §6–7, shared by every screen that moves money:
 * - `begin(body)` reuses the current key only for exactly the same body; anything else is a new attempt.
 * - After a definite answer (success or a 4xx) nothing is pending.
 * - After an unknown outcome (network, 5xx) the attempt is `ambiguous`: the screen locks its inputs and
 *   offers only "Try again", which resends the SAME body with the SAME key. The server then either does
 *   it once or replays the earlier result.
 */
export function useAttempt<B>(scope: string) {
  const [attempt, setAttempt] = useState<Attempt<B> | undefined>(
    () => unresolved.get(scope) as Attempt<B> | undefined,
  );
  const ambiguous = attempt !== undefined && unresolved.get(scope) === attempt;

  return {
    attempt,
    ambiguous,
    begin(body: B): Attempt<B> {
      const next =
        attempt && same(attempt.body, body) ? attempt : { key: newIdempotencyKey(), body };
      setAttempt(next);
      return next;
    },
    succeeded() {
      unresolved.delete(scope);
    },
    failed(attemptThatFailed: Attempt<B>, error: unknown) {
      if (isAmbiguous(error)) unresolved.set(scope, attemptThatFailed);
      else unresolved.delete(scope);
    },
    /** Start over (for example after a success, to send another). */
    clear() {
      unresolved.delete(scope);
      setAttempt(undefined);
    },
  };
}
