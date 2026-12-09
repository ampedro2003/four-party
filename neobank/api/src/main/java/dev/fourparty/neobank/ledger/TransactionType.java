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
    CARD_PAYMENT_REVERSAL,
    /**
     * A card payment's final amount (N5): from the hold to what we owe the network, or, if the hold was
     * already released, straight from the customer (a forced debit).
     */
    CARD_CLEARING,
    /** Internal only: a settlement report booked (N5): owed to the network, interchange, fees, paid. */
    CARD_SETTLEMENT,
    /** A merchant's refund (ADR 0033): what we will get from the network, credited to the customer. */
    CARD_REFUND,
    /** A dispute filed (ADR 0036): what the network will take back from the merchant, credited to the customer. */
    CARD_CHARGEBACK,
    /** The merchant contested a dispute: the chargeback's money goes back to the network. */
    CARD_REPRESENTMENT,
    /** The network ruled for the customer after arbitration: credited again. */
    CARD_ARBITRATION,
    /** An exchange between two of the customer's accounts (N7, ADR 0040), through the bank's FX positions. */
    FX_EXCHANGE,
    /** Euros paid for an asset (N8, ADR 0041), into the bank's investment custody account. */
    INVESTMENT_BUY,
    /** Euros received for an asset sold, out of the bank's investment custody account. */
    INVESTMENT_SELL
}
