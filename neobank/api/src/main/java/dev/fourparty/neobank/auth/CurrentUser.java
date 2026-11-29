package dev.fourparty.neobank.auth;

import dev.fourparty.neobank.web.PublicId;
import java.util.Optional;
import java.util.UUID;
import org.springframework.security.oauth2.jwt.Jwt;

/** The calling user, from the verified token's {@code sub} claim (a public {@code usr_} ID). */
public final class CurrentUser {

    private CurrentUser() {}

    /** The user ID in a token, or empty if {@code sub} is not a valid user ID. */
    public static Optional<UUID> idIn(Jwt jwt) {
        return PublicId.decode(PublicId.USER, jwt.getSubject());
    }

    /**
     * For controllers: by then {@link UserStatusFilter} has already refused tokens whose {@code sub} is
     * not a valid, existing, usable user, so a failure here is a bug, not a client error.
     */
    public static UUID id(Jwt jwt) {
        return idIn(jwt).orElseThrow(() -> new IllegalStateException("Token subject is not a user ID"));
    }
}
