package dev.fourparty.neobank.web;

/**
 * Money as the API shows it (conventions §1): integer minor units plus an ISO 4217 currency, matching
 * {@code Money} in contracts/common/v1/common.yaml. Never floating point.
 */
public record Money(long amountMinor, String currency) {}
