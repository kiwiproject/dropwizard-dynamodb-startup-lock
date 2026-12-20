package org.kiwiproject.dynamodb.startuplock;

import java.time.Duration;
import java.util.Optional;

/**
 * The outcome of trying to acquire a {@link StartupLock}.
 * <p>
 * Failing to get the lock is an expected outcome, not an error, so it is modeled as a value. There are exactly three
 * cases, so a caller can handle all of them with {@code instanceof} patterns (or a pattern {@code switch} on
 * Java 21+).
 */
public sealed interface AcquireResult {

    /**
     * The lock was acquired. Call {@link StartupLock#release()} when it is no longer needed.
     *
     * @param lock the acquired lock
     */
    record Acquired(StartupLock lock) implements AcquireResult {
    }

    /**
     * The lock was still held by another owner when the maximum wait time elapsed.
     *
     * @param waited the time spent waiting
     * @param heldBy the owner that held the lock, if it could be determined
     */
    record TimedOut(Duration waited, Optional<String> heldBy) implements AcquireResult {
    }

    /**
     * The lock service failed, for example because DynamoDB is unreachable, the table does not exist, or access is
     * denied. Nothing is left running after this result.
     *
     * @param cause the failure, for logging
     */
    record Failed(Throwable cause) implements AcquireResult {
    }
}
