package dev.fourparty.neobank.operation;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code neobank.operations.*}: the worker that drives external operations (ADR 0014).
 *
 * @param pollInterval how often the worker runs
 * @param batchSize at most this many operations per run
 * @param lease how long a claimed operation is reserved for the worker that claimed it; if that worker
 *     dies, another can take it after this
 * @param maxBackoff the longest wait between two retries of one operation
 * @param giveUpAfter a PENDING operation the bank has no record of is FAILED after this long
 * @param returnWindow how long a completed withdrawal is watched for a return
 * @param schedulerEnabled false in tests, which call the worker directly
 */
@ConfigurationProperties("neobank.operations")
public record OperationProperties(
        Duration pollInterval,
        int batchSize,
        Duration lease,
        Duration maxBackoff,
        Duration giveUpAfter,
        Duration returnWindow,
        boolean schedulerEnabled) {}
