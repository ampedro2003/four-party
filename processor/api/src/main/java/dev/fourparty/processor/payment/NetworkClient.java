package dev.fourparty.processor.payment;

import dev.fourparty.processor.merchant.Merchant;

/** The card network's acquirer interface (contracts/network/v1/acquirer.yaml), as the processor uses it. */
public interface NetworkClient {

    /** What came back from an authorization. */
    sealed interface Outcome permits Answered, Unknown, Rejected {}

    /** A valid answer: approved or declined. */
    record Answered(String responseCode, String authorizationCode) implements Outcome {}

    /** No answer, or none that is valid: the network may have authorized (ADR 0025). */
    record Unknown() implements Outcome {}

    /** The network refused the request itself (4xx): nothing was authorized. */
    record Rejected(int status) implements Outcome {}

    Outcome authorize(String messageId, Merchant merchant, PaymentRequest request);

    /** True once the network has accepted the reversal. */
    boolean reverse(String messageId, String originalMessageId, String reason);
}
