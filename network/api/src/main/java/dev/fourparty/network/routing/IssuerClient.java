package dev.fourparty.network.routing;

import dev.fourparty.network.registry.RegistryService.IssuerConnection;
import java.util.Optional;

/**
 * Talks to issuers through the issuer interface (contracts/network/v1/issuer.yaml). Empty or false
 * means "no usable answer" (timeout, error, unreadable): the caller treats it as a timeout (ADR 0023).
 */
public interface IssuerClient {

    record IssuerAnswer(String responseCode, String authorizationCode) {}

    Optional<IssuerAnswer> authorize(
            IssuerConnection issuer, String messageId, String acquirerCode, AuthorizationRequest request);

    boolean reverse(IssuerConnection issuer, String messageId, String originalMessageId, String reason);
}
