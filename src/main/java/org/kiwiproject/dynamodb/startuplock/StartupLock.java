package org.kiwiproject.dynamodb.startuplock;

import static java.util.Objects.nonNull;
import static java.util.Objects.requireNonNull;

import com.amazonaws.services.dynamodbv2.AcquireLockOptions;
import com.amazonaws.services.dynamodbv2.AmazonDynamoDBLockClient;
import com.amazonaws.services.dynamodbv2.AmazonDynamoDBLockClientOptions;
import com.amazonaws.services.dynamodbv2.GetLockOptions;
import com.amazonaws.services.dynamodbv2.LockItem;
import com.amazonaws.services.dynamodbv2.model.LockCurrentlyUnavailableException;
import lombok.extern.slf4j.Slf4j;
import org.kiwiproject.io.KiwiIO;
import software.amazon.awssdk.core.exception.AbortedException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A lock held while a service starts, backed by a row in a DynamoDB table (via the AWS Labs lock client).
 * <p>
 * The lock client heartbeats in the background while the lock is held, and the lease expires on its own if the
 * process dies without releasing it. The lock is advisory and meant to be used best-effort: see
 * {@link AcquireResult} for the ways acquiring can fail.
 * <p>
 * The table must already exist, with a String partition key named {@code key} and no sort key. This class never
 * closes the {@link DynamoDbClient} it is given.
 */
@Slf4j
public final class StartupLock {

    private final AmazonDynamoDBLockClient lockClient;
    private final LockItem lockItem;
    private final AtomicBoolean released = new AtomicBoolean();

    private StartupLock(AmazonDynamoDBLockClient lockClient, LockItem lockItem) {
        this.lockClient = lockClient;
        this.lockItem = lockItem;
    }

    /**
     * Try to acquire the lock for {@code lockKey}, polling until {@code maxWait} has elapsed since this method was
     * called. While the lock is held it checks once per polling interval (1 second), so it does not flood DynamoDB.
     * <p>
     * If another owner holds the lock and keeps sending heartbeats, this returns {@link AcquireResult.TimedOut} after
     * {@code maxWait}. If the holder died, its lease (30 seconds) must expire first, so a {@code maxWait} shorter than
     * that cannot take over a lock from a dead holder. If the lock service fails, this returns
     * {@link AcquireResult.Failed} as soon as the failing call returns; it does not keep retrying until
     * {@code maxWait}.
     *
     * @throws InterruptedException if the thread is interrupted while waiting; nothing is left running
     */
    public static AcquireResult acquire(DynamoDbClient dynamoDb,
                                        String tableName,
                                        String lockKey,
                                        String ownerName,
                                        Duration maxWait) throws InterruptedException {
        return acquire(dynamoDb, tableName, lockKey, ownerName, maxWait, Timing.DEFAULT);
    }

    @SuppressWarnings("java:S2093") // ownership of the lock client passes to the StartupLock on success; see finally
    static AcquireResult acquire(DynamoDbClient dynamoDb,
                                 String tableName,
                                 String lockKey,
                                 String ownerName,
                                 Duration maxWait,
                                 Timing timing) throws InterruptedException {

        requireNonNull(dynamoDb, "dynamoDb must not be null");
        requireNonNull(tableName, "tableName must not be null");
        requireNonNull(lockKey, "lockKey must not be null");
        requireNonNull(ownerName, "ownerName must not be null");
        requireNonNull(maxWait, "maxWait must not be null");

        var startNanos = System.nanoTime();
        AmazonDynamoDBLockClient lockClient = null;
        AcquireResult result = null;
        try {
            lockClient = newLockClient(dynamoDb, tableName, ownerName, timing);
            result = pollForLock(lockClient, lockKey, ownerName, maxWait, timing, startNanos);
            return result;
        } catch (InterruptedException e) {
            // Same type, but with the lock key, since the original says only something like "sleep interrupted"
            throw interruptedWhileAcquiring(lockKey, e);
        } catch (RuntimeException e) {
            // An interrupt during an HTTP call surfaces as the SDK's AbortedException, which the lock client
            // swallows; it is still an interrupt, and must not be reported as a lock service failure.
            if (Thread.interrupted() || isInterruption(e)) {
                throw interruptedWhileAcquiring(lockKey, e);
            }
            // includes LockNotGrantedException (other than "currently unavailable") and AWS SDK exceptions
            return new AcquireResult.Failed(e);
        } finally {
            // Not try-with-resources: when the lock is acquired, the lock client is handed to the StartupLock, which
            // closes it on release. It is closed here only when we are not handing it over.
            if (nonNull(lockClient) && !(result instanceof AcquireResult.Acquired)) {
                KiwiIO.closeQuietly(lockClient);
            }
        }
    }

    private static AmazonDynamoDBLockClient newLockClient(DynamoDbClient dynamoDb,
                                                          String tableName,
                                                          String ownerName,
                                                          Timing timing) {
        return new AmazonDynamoDBLockClient(
                AmazonDynamoDBLockClientOptions.builder(dynamoDb, tableName)
                        .withOwnerName(ownerName)
                        .withTimeUnit(TimeUnit.MILLISECONDS)
                        .withLeaseDuration(timing.lease().toMillis())
                        .withHeartbeatPeriod(timing.heartbeat().toMillis())
                        .withCreateHeartbeatBackgroundThread(timing.heartbeatThread())
                        .build());
    }

    private static AcquireResult pollForLock(AmazonDynamoDBLockClient lockClient,
                                             String lockKey,
                                             String ownerName,
                                             Duration maxWait,
                                             Timing timing,
                                             long startNanos) throws InterruptedException {

        // We do the waiting here and not in the lock client: the client keeps retrying network failures until
        // its wait time is up, which would make an unreachable DynamoDB look like a held lock for minutes.
        // Skipping its blocking wait makes it fail fast, and "held by someone else" (the only case we keep
        // polling for) is the distinct LockCurrentlyUnavailableException. That exception is rethrown without
        // the client sleeping, so we must pause between polls ourselves (see below).
        var options = AcquireLockOptions.builder(lockKey)
                .withTimeUnit(TimeUnit.MILLISECONDS)
                .withShouldSkipBlockingWait(true)
                .withAdditionalTimeToWaitForLock(0L)
                .withRefreshPeriod(timing.pollInterval().toMillis())
                .withDeleteLockOnRelease(true)
                .build();

        var waitLogger = new WaitLogger(lockClient, lockKey, maxWait, timing.lease());

        while (true) {
            if (Thread.interrupted()) {
                throw new InterruptedException("The interrupt flag was set");
            }
            try {
                var lockItem = lockClient.acquireLock(options);
                LOG.info("Acquired startup lock {} as {}", lockKey, ownerName);
                return new AcquireResult.Acquired(new StartupLock(lockClient, lockItem));
            } catch (LockCurrentlyUnavailableException e) {
                var waited = Duration.ofNanos(System.nanoTime() - startNanos);
                if (waited.compareTo(maxWait) >= 0) {
                    return new AcquireResult.TimedOut(waited, currentOwner(lockClient, lockKey));
                }
                LOG.debug("Startup lock {} is held by another owner; waited {} of {}", lockKey, waited, maxWait);
                waitLogger.lockIsHeld(waited);

                // Without this pause the loop would call DynamoDB continuously (thousands of calls a second)
                var remaining = maxWait.minus(waited);
                var pause = timing.pollInterval().compareTo(remaining) < 0 ? timing.pollInterval() : remaining;
                TimeUnit.NANOSECONDS.sleep(pause.toNanos());
            }
        }
    }

    /**
     * Says something useful while waiting, since otherwise a waiting service looks hung. Services usually log only
     * WARN and above, so there is an INFO line the first time the lock is found held, for anyone who has this logger
     * at INFO, and one WARN if it is still held after a lease: by then the holder is either slow to start, or died
     * and is waiting for its lease to be taken over. Only one of each, so a long wait does not fill the log.
     */
    private static final class WaitLogger {

        private final AmazonDynamoDBLockClient lockClient;
        private final String lockKey;
        private final Duration maxWait;
        private final Duration warnAfter;
        private boolean loggedHeld;
        private boolean warnedLongWait;

        WaitLogger(AmazonDynamoDBLockClient lockClient, String lockKey, Duration maxWait, Duration warnAfter) {
            this.lockClient = lockClient;
            this.lockKey = lockKey;
            this.maxWait = maxWait;
            this.warnAfter = warnAfter;
        }

        void lockIsHeld(Duration waited) {
            if (!loggedHeld) {
                loggedHeld = true;
                LOG.info("Startup lock {} is held by {}; waiting up to {}s for it to be released",
                        lockKey, holder(), maxWait.toSeconds());
            }

            if (!warnedLongWait && waited.compareTo(warnAfter) >= 0) {
                warnedLongWait = true;
                LOG.warn("Startup lock {} is still held by {} after waiting {}s; will keep waiting up to {}s in total",
                        lockKey, holder(), waited.toSeconds(), maxWait.toSeconds());
            }
        }

        private String holder() {
            return currentOwner(lockClient, lockKey).orElse("unknown");
        }
    }

    private static InterruptedException interruptedWhileAcquiring(String lockKey, Throwable cause) {
        var interrupted = new InterruptedException("Interrupted while acquiring startup lock " + lockKey);
        interrupted.initCause(cause);
        return interrupted;
    }

    private static boolean isInterruption(Throwable e) {
        for (var t = e; nonNull(t); t = t.getCause()) {
            if (t instanceof InterruptedException || t instanceof AbortedException) {
                return true;
            }
        }
        return false;
    }

    private static Optional<String> currentOwner(AmazonDynamoDBLockClient lockClient, String lockKey) {
        try {
            return lockClient.getLockFromDynamoDB(GetLockOptions.builder(lockKey).build())
                    .map(LockItem::getOwnerName);
        } catch (RuntimeException e) {
            LOG.debug("Unable to determine the current owner of startup lock {}", lockKey, e);
            return Optional.empty();
        }
    }

    /**
     * Release the lock. Idempotent, and never throws: if DynamoDB cannot be reached the lease simply expires.
     */
    public void release() {
        if (!released.compareAndSet(false, true)) {
            return;
        }
        var lockKey = lockItem.getPartitionKey();
        try {
            if (lockClient.releaseLock(lockItem)) {
                LOG.info("Released startup lock {}", lockKey);
            } else {
                LOG.warn("Startup lock {} was no longer held when it was released: it expired or another service took"
                        + " it over, so two services may have been starting at the same time", lockKey);
            }
        } catch (RuntimeException e) {
            LOG.warn("Could not release startup lock {}; it will expire when its lease runs out", lockKey, e);
        } finally {
            KiwiIO.closeQuietly(lockClient);
        }
    }
}
