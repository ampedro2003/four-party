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
  AMOUNT_OUT_OF_RANGE: "Amounts go from €0.01 to €10,000.00 at a time.",
  INSUFFICIENT_FUNDS: "You don't have enough in your balance for this.",
  USER_NOT_FOUND: "No one on Cais has that email. Check it and try again.",
  CANNOT_TRANSFER_TO_SELF: "That's you. Send to someone else.",
  CARD_INVALID: "That card isn't valid. Check the number and security code.",
  CARD_EXPIRED: "That card has expired.",
  CARD_NOT_SUPPORTED: "Only Visa and Mastercard debit cards can be added.",
  CARD_ALREADY_LINKED: "You've already added this card.",
  TOO_MANY_CARDS: "You can have up to 3 cards. Cancel one first.",
  CARD_CANCELLED: "This card is cancelled.",
  LIMIT_OUT_OF_RANGE: "Limits go up to €5,000 per payment and €10,000 a day.",
  TOO_MANY_FUNDING_CARDS: "You can add up to 5 cards. Remove one first.",
  IBAN_INVALID: "That IBAN isn't valid. Check it and try again.",
  IBAN_IS_CAIS: "That's a Cais account. Send money to them instead.",
  BANK_ACCOUNT_ALREADY_LINKED: "You've already added this bank account.",
  TOO_MANY_BANK_ACCOUNTS: "You can add up to 5 bank accounts. Remove one first.",
  OPERATIONS_IN_PROGRESS: "Some money is still on its way. Try again when it has arrived.",
  CURRENCY_MISMATCH: "This account holds a different currency.",
  NOT_DISPUTABLE: "This payment can't be disputed. Only completed card payments can.",
  DISPUTE_EXCEEDS_PAYMENT: "That's more than is left of this payment.",
  INVALID_TRANSITION: "This dispute has moved on. Refresh to see where it stands.",
  NETWORK_UNAVAILABLE: "Couldn't reach the card network. Try again in a moment.",
  ACCOUNT_ALREADY_OPEN: "You already have an account in that currency.",
  CURRENCY_NOT_SUPPORTED: "Cais doesn't hold that currency.",
  QUOTE_EXPIRED: "That price has expired. Get a new one.",
  QUOTE_ALREADY_USED: "That exchange already went through.",
  ASSET_NOT_SUPPORTED: "Cais doesn't trade that.",
  INSUFFICIENT_HOLDINGS: "You don't hold that much.",
  HOLDINGS_NOT_EMPTY: "Sell your investments before closing.",
  IDEMPOTENCY_KEY_REUSED:
    "An earlier request with these details may already have gone through. Check before trying again.",
};

export const GENERIC_ERROR = "Something went wrong. Try again.";

export function messageForCode(code: string): string {
  return MESSAGES[code] ?? GENERIC_ERROR;
}

export function messageFor(error: unknown): string {
  if (error instanceof ApiError) return MESSAGES[error.code] ?? GENERIC_ERROR;
  return GENERIC_ERROR;
}

/** Why an operation FAILED or was RETURNED (its failureCode), in the user's words. */
const FAILURES: Record<string, string> = {
  CARD_DECLINED: "Your card's bank declined the payment.",
  CARD_INSUFFICIENT_FUNDS: "Your card doesn't have enough money for this.",
  CARD_INVALID: "Your card couldn't be charged.",
  ACCOUNT_INVALID: "The other bank says that account doesn't exist.",
  ACCOUNT_CLOSED: "The other bank sent it back: the account is closed.",
  RAIL_UNAVAILABLE: "We couldn't reach the other bank. Nothing was taken.",
};

export function failureMessage(code: string | undefined): string {
  return (
    (code && FAILURES[code]) ?? "It didn't go through. Any money taken is back in your balance."
  );
}
