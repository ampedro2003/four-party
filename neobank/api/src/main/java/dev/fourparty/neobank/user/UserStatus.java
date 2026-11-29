package dev.fourparty.neobank.user;

/**
 * A user's lifecycle (design doc, "Users"):
 *
 * <pre>
 * PENDING_VERIFICATION ──► ACTIVE ◄──► BLOCKED
 *        │    │              │
 *        │    ▼              ▼
 *        │  REJECTED ──►  CLOSED
 *        └──────────────────►
 * </pre>
 *
 * Every transition is a status-guarded update (ADR 0008). CLOSED is final.
 */
public enum UserStatus {
    PENDING_VERIFICATION,
    ACTIVE,
    REJECTED,
    BLOCKED,
    CLOSED
}
