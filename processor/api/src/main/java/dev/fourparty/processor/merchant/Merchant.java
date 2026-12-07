package dev.fourparty.processor.merchant;

import java.time.Instant;
import java.util.UUID;

/** A merchant (PR1 design). Name, MCC, city and country are what card network messages carry. */
public record Merchant(
        UUID id, String code, String name, String mcc, String city, String country, String status, Instant createdAt) {

    public boolean active() {
        return "ACTIVE".equals(status);
    }
}
