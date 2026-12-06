package dev.fourparty.neobank.ledger;

/** What a ledger transaction is. The database CHECK lists the same values. */
public enum TransactionType {
    TOP_UP,
    TRANSFER,
    /** Money leaves the customer's balance for an external bank (into "in transit"). */
    WITHDRAWAL,
    /** Internal only: the external bank confirmed it; in transit → our money at the external bank. */
    WITHDRAWAL_SETTLED,
    /** The external bank sent a completed withdrawal back; the customer gets it again. */
    WITHDRAWAL_RETURN,
    /** Money from an external bank to the customer's IBAN. */
    INCOMING_TRANSFER,
    /** Undoes another transaction ({@code reverses_id}), for example a withdrawal the bank refused. */
    REVERSAL,
    /** An approved charge on the customer's funding card: the card provider owes us, the customer gets it. */
    CARD_TOP_UP,
    /** An approved card payment: the amount is held (customer → card holds) until clearing (ADR 0019). */
    CARD_PAYMENT,
    /** A card payment's hold released, after a reversal ({@code reverses_id} is the hold). */
    CARD_PAYMENT_REVERSAL
}
