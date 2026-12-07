package dev.fourparty.processor.merchant;

import java.time.Instant;
import java.util.UUID;

/** An API key's public facts (ADR 0024). The key itself is never stored, so it isn't here. */
public record ApiKey(UUID id, String name, String prefix, Instant createdAt, Instant lastUsedAt) {}
