/** €3.50, in the customer's locale conventions for EUR (en-IE keeps the symbol in front). */
export function formatMoney(amountMinor: number, currency: string): string {
  return new Intl.NumberFormat("en-IE", { style: "currency", currency }).format(amountMinor / 100);
}

/** "4895 3700 0000 0015" while typing; digits only are sent. */
export function groupDigits(digits: string): string {
  return digits.replace(/(\d{4})(?=\d)/g, "$1 ");
}

/** "12/29" → { month: 12, year: 2029 }, or null. */
export function parseExpiry(text: string): { month: number; year: number } | null {
  const match = /^(\d{2})\s*\/\s*(\d{2})$/.exec(text.trim());
  if (!match) return null;
  const month = Number(match[1]);
  if (month < 1 || month > 12) return null;
  return { month, year: 2000 + Number(match[2]) };
}

export const DECLINE_MESSAGES: Record<string, string> = {
  INSUFFICIENT_FUNDS: "Not enough money on this card.",
  EXPIRED_CARD: "This card has expired.",
  INVALID_CARD: "This card can't be used here.",
  LIMIT_EXCEEDED: "This payment is over the card's limit.",
  CARD_RESTRICTED: "This card is frozen or restricted.",
  NOT_PERMITTED: "This card can't be used for this kind of purchase.",
  INVALID_SECURITY_CODE: "The security code is wrong.",
  ISSUER_UNAVAILABLE: "The card's bank didn't answer. Try again.",
  NETWORK_UNAVAILABLE: "No answer from the card network. Nothing was charged; try again.",
  NETWORK_REJECTED: "The payment couldn't be sent. Ask staff for help.",
};

export function declineMessage(reason: string | undefined): string {
  return (reason && DECLINE_MESSAGES[reason]) ?? "The card was declined.";
}
