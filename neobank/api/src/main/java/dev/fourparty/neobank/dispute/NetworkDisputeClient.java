package dev.fourparty.neobank.dispute;

/** The card network's issuer API for disputes (contracts/network/v1/issuer-api.yaml). */
public interface NetworkDisputeClient {

    /** What the network answered. */
    sealed interface Answer {
        /** 2xx: the dispute as it is now. */
        record Done(NetworkDispute dispute) implements Answer {}

        /** 4xx: refused for good, with the network's error code. */
        record Refused(int status, String code) implements Answer {}

        /** No usable answer (timeout, 5xx, unreadable): safe to try again. */
        record Unavailable(String why) implements Answer {}
    }

    Answer file(
            String issuerDisputeId,
            String originalMessageId,
            long amountMinor,
            String currency,
            String reasonCode,
            String note);

    Answer accept(String networkId);

    Answer escalate(String networkId);
}
