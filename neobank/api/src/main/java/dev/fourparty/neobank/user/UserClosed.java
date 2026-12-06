package dev.fourparty.neobank.user;

import java.time.Instant;
import java.util.UUID;

/**
 * Published inside the close transaction, after the user and accounts are closed. Other parts of the
 * neobank (cards) end what belongs to the user without the user package depending on them.
 */
public record UserClosed(UUID userId, Instant at) {}
