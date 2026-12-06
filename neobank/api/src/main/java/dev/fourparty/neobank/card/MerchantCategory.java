package dev.fourparty.neobank.card;

/**
 * Groups of merchant category codes (MCCs) a user can block on a card (N3 design). Users think in
 * groups ("gambling"), not codes; N4 checks {@code ofMcc(mcc)} against the card's blocked groups.
 */
public enum MerchantCategory {
    GAMBLING,
    CRYPTO,
    ADULT,
    CASH,
    TRAVEL,
    ONLINE;

    /**
     * The group an MCC belongs to, or {@code null} if it is in none. ONLINE is not an MCC group: N4 sets
     * it from the payment's channel (card not present), so it never comes back from here.
     */
    public static MerchantCategory ofMcc(int mcc) {
        if (mcc == 7995 || mcc == 7800 || mcc == 7801 || mcc == 7802) {
            return GAMBLING;
        }
        if (mcc == 6051) {
            return CRYPTO; // quasi-cash, including crypto purchases
        }
        if (mcc == 5967 || mcc == 7273 || mcc == 7841) {
            return ADULT;
        }
        if (mcc == 6010 || mcc == 6011) {
            return CASH;
        }
        if ((mcc >= 3000 && mcc <= 3999) || mcc == 4511 || mcc == 4722 || mcc == 7011) {
            return TRAVEL; // airlines, car rental and hotels (3000-3999), airlines, travel agents, lodging
        }
        return null;
    }
}
