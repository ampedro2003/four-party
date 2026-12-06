package dev.fourparty.network.registry;

import java.time.Instant;
import java.util.UUID;

public record BinRange(UUID id, String prefix, String issuerCode, Instant createdAt) {}
