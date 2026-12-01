import { ApiError } from "./client";

/**
 * What to tell the user for each error code (conventions §5: branch on `code`, never on the text).
 * Copy follows the N1-app design: say what happened, then what to do. No "please", no "!".
 */
const MESSAGES: Record<string, string> = {
  NETWORK: "Couldn't reach Cais. Check your connection and try again.",
  INVALID_CREDENTIALS: "That email and password don't match. Try again.",
  USER_BLOCKED: "Your account is on hold. Contact support.",
  USER_CLOSED: "This account is closed.",
  EMAIL_ALREADY_REGISTERED: "This email already has an account. Log in instead.",
  USER_NOT_ACTIVE: "Your account isn't ready for this yet.",
  ACCOUNT_NOT_ACTIVE: "This account can't receive money right now.",
  AMOUNT_OUT_OF_RANGE: "You can add between €0.01 and €10,000.00 at a time.",
  CURRENCY_MISMATCH: "This account holds a different currency.",
  IDEMPOTENCY_KEY_REUSED:
    "An earlier request with these details may already have gone through. Check before trying again.",
};

export const GENERIC_ERROR = "Something went wrong. Try again.";

export function messageFor(error: unknown): string {
  if (error instanceof ApiError) return MESSAGES[error.code] ?? GENERIC_ERROR;
  return GENERIC_ERROR;
}
