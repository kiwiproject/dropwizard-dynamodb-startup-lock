package org.kiwiproject.dynamodb.startuplock;

import static java.util.Objects.nonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

@Timeout(60)
class StartupLockTest {

    // 2s lease, 500ms heartbeat, 100ms poll; keeps the lease-expiry tests fast
    private static final Timing FAST =
            new Timing(Duration.ofSeconds(2), Duration.ofMillis(500), Duration.ofMillis(100), true);

    // same lease, but nothing renews it: simulates a process that died while holding the lock
    private static final Timing NO_HEARTBEAT =
            new Timing(Duration.ofSeconds(2), Duration.ofMillis(500), Duration.ofMillis(100), false);

    private static DynamoDbClient dynamoDb;
    private static String table;

    @BeforeAll
    static void setUp() {
        dynamoDb = DynamoDbLocalSupport.newClient();
        table = DynamoDbLocalSupport.createLockTable();
    }

    @AfterAll
    static void tearDown() {
        dynamoDb.close();
    }

    private ListAppender<ILoggingEvent> logs;
    private Logger lockLogger;

    @BeforeEach
    void attachLogAppender() {
        logs = new ListAppender<>();
        logs.start();
        lockLogger = (Logger) LoggerFactory.getLogger(StartupLock.class);
        lockLogger.addAppender(logs);
    }

    @AfterEach
    void detachLogAppender() {
        lockLogger.detachAppender(logs);
    }

    /** Counts GetItem calls, which is what polling a held lock costs. */
    private static DynamoDbClient countingGetItems(DynamoDbClient delegate, AtomicInteger getItemCalls) {
        return (DynamoDbClient) Proxy.newProxyInstance(
                DynamoDbClient.class.getClassLoader(),
                new Class<?>[]{DynamoDbClient.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getItem")) {
                        getItemCalls.incrementAndGet();
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static String newKey() {
        return "startup-host-" + UUID.randomUUID();
    }

    private static StartupLock acquired(AcquireResult result) {
        if (result instanceof AcquireResult.Acquired acquired) {
            return acquired.lock();
        }
        return fail("Expected Acquired but was " + result);
    }

    private static long lockClientThreadCount() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().startsWith("dynamodb-lock-client-"))
                .filter(Thread::isAlive)
                .count();
    }

    @Test
    void release_deletesRow_andIsIdempotent() throws InterruptedException {
        var key = newKey();
        var lock = acquired(StartupLock.acquire(dynamoDb, table, key, "owner-1", Duration.ofSeconds(5), FAST));
        assertThat(DynamoDbLocalSupport.lockRowExists(dynamoDb, table, key)).isTrue();

        lock.release();
        assertThat(DynamoDbLocalSupport.lockRowExists(dynamoDb, table, key)).isFalse();

        assertThatCode(lock::release).doesNotThrowAnyException();
    }

    @Test
    void acquire_returnsTimedOutWhenHeldPastMaxWait() throws InterruptedException {
        var key = newKey();
        var holder = acquired(StartupLock.acquire(dynamoDb, table, key, "holder", Duration.ofSeconds(5), FAST));
        try {
            var maxWait = Duration.ofSeconds(1);
            var result = StartupLock.acquire(dynamoDb, table, key, "waiter", maxWait, FAST);

            assertThat(result).isInstanceOfSatisfying(AcquireResult.TimedOut.class, timedOut -> assertAll(
                    () -> assertThat(timedOut.waited()).isGreaterThanOrEqualTo(maxWait),
                    () -> assertThat(timedOut.heldBy()).contains("holder")
            ));
        } finally {
            holder.release();
        }
    }

    @Test
    void acquire_whenHeld_logsInfoOnceNamingTheHolder_andDoesNotWarnForAShortWait() throws InterruptedException {
        var key = newKey();
        var holder = acquired(StartupLock.acquire(dynamoDb, table, key, "holder", Duration.ofSeconds(5), FAST));
        try {
            // Shorter than the 2s lease, so many polls find the lock held, but not for long enough to warn
            StartupLock.acquire(dynamoDb, table, key, "waiter", Duration.ofSeconds(1), FAST);

            assertAll(
                    () -> assertThat(logs.list)
                            .filteredOn(e -> e.getFormattedMessage().contains("is held by holder"))
                            .singleElement()
                            .satisfies(e -> assertAll(
                                    () -> assertThat(e.getLevel()).isEqualTo(Level.INFO),
                                    () -> assertThat(e.getFormattedMessage())
                                            .contains(key)
                                            .contains("waiting up to 1s")
                            )),
                    () -> assertThat(logs.list).noneMatch(e -> e.getLevel() == Level.WARN)
            );
        } finally {
            holder.release();
        }
    }

    @Test
    void acquire_whenStillHeldAfterALease_warnsOnceNamingTheHolder() throws InterruptedException {
        var key = newKey();
        var holder = acquired(StartupLock.acquire(dynamoDb, table, key, "holder", Duration.ofSeconds(5), FAST));
        try {
            // Longer than the 2s lease, and the holder keeps heartbeating, so it is still held when we give up
            var result = StartupLock.acquire(dynamoDb, table, key, "waiter", Duration.ofSeconds(4), FAST);
            assertThat(result).isInstanceOf(AcquireResult.TimedOut.class);

            assertAll(
                    () -> assertThat(logs.list)
                            .filteredOn(e -> e.getLevel() == Level.WARN)
                            .singleElement()
                            .satisfies(e -> assertThat(e.getFormattedMessage())
                                    .contains(key)
                                    .contains("still held by holder")
                                    .containsPattern("after waiting [23]s")   // the lease is 2s; allow a late poll
                                    .contains("up to 4s in total")),
                    () -> assertThat(logs.list)
                            .filteredOn(e -> e.getFormattedMessage().contains("is held by holder"))
                            .hasSize(1)
            );
        } finally {
            holder.release();
        }
    }

    @Test
    void acquire_maxWaitIsTotalWaitAndNotAddedToTheLease() throws InterruptedException {
        var key = newKey();
        var holder = acquired(StartupLock.acquire(dynamoDb, table, key, "holder", Duration.ofSeconds(5), FAST));
        try {
            var start = System.nanoTime();
            StartupLock.acquire(dynamoDb, table, key, "waiter", Duration.ofMillis(500), FAST);
            var elapsed = Duration.ofNanos(System.nanoTime() - start);

            // The lease is 2s; if the lock client's own wait was in play we would wait at least that long
            assertThat(elapsed).isLessThan(Duration.ofSeconds(2));
        } finally {
            holder.release();
        }
    }

    @Test
    void acquire_whileHeld_pollsOncePerInterval_andDoesNotFloodDynamoDb() throws InterruptedException {
        var key = newKey();
        var holder = acquired(StartupLock.acquire(dynamoDb, table, key, "holder", Duration.ofSeconds(5), FAST));
        var getItemCalls = new AtomicInteger();
        try {
            // 1 second of waiting with a 100ms poll interval should be on the order of 10 checks
            var result = StartupLock.acquire(
                    countingGetItems(dynamoDb, getItemCalls), table, key, "waiter", Duration.ofSeconds(1), FAST);

            assertAll(
                    () -> assertThat(result).isInstanceOf(AcquireResult.TimedOut.class),
                    // Without a pause between polls this was thousands of calls a second
                    () -> assertThat(getItemCalls.get()).isBetween(5, 40)
            );
        } finally {
            holder.release();
        }
    }

    @Test
    void release_warnsWhenTheLockWasTakenOver() throws InterruptedException {
        var key = newKey();
        var deadHolder = acquired(
                StartupLock.acquire(dynamoDb, table, key, "dead-holder", Duration.ofSeconds(5), NO_HEARTBEAT));
        var newOwner = acquired(StartupLock.acquire(dynamoDb, table, key, "new-owner", Duration.ofSeconds(15), FAST));
        try {
            logs.list.clear();

            deadHolder.release();

            assertAll(
                    () -> assertThat(logs.list).anyMatch(e -> e.getLevel() == Level.WARN
                            && e.getFormattedMessage().contains("no longer held")),
                    () -> assertThat(logs.list)
                            .noneMatch(e -> e.getFormattedMessage().startsWith("Released startup lock")),
                    // and it must not have deleted the new owner's row
                    () -> assertThat(DynamoDbLocalSupport.lockRowExists(dynamoDb, table, key)).isTrue()
            );
        } finally {
            newOwner.release();
        }
    }

    @Test
    void acquire_blocksUntilHolderReleases() throws Exception {
        var key = newKey();
        var holder = acquired(StartupLock.acquire(dynamoDb, table, key, "holder", Duration.ofSeconds(5), FAST));
        var executor = Executors.newSingleThreadExecutor();
        try {
            var waiter = executor.submit(() ->
                    StartupLock.acquire(dynamoDb, table, key, "waiter", Duration.ofSeconds(30), FAST));

            // still held, and still sending heartbeats well past its 2s lease, so the waiter must still be waiting
            assertThatThrownBy(() -> waiter.get(3, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);

            holder.release();

            var waiterLock = acquired(waiter.get(15, TimeUnit.SECONDS));
            waiterLock.release();
        } finally {
            holder.release();
            executor.shutdownNow();
        }
    }

    @Test
    void acquire_succeedsAfterHolderDies() throws Exception {
        var key = newKey();
        var deadHolder = acquired(
                StartupLock.acquire(dynamoDb, table, key, "dead-holder", Duration.ofSeconds(5), NO_HEARTBEAT));
        try {
            // no heartbeat, so the lease expires and the lock can be taken over
            var lock = acquired(StartupLock.acquire(dynamoDb, table, key, "new-owner", Duration.ofSeconds(15), FAST));
            lock.release();
        } finally {
            deadHolder.release();
        }
    }

    @Test
    void servicesOnTheSameHostCompete_whileDifferentHostsDoNot() throws InterruptedException {
        var sameHostKey = "startup-host-a-" + UUID.randomUUID();
        var otherHostKey = "startup-host-b-" + UUID.randomUUID();

        var serviceOne = acquired(StartupLock.acquire(
                dynamoDb, table, sameHostKey, "service-one-1.0-pid1", Duration.ofSeconds(5), FAST));
        StartupLock otherHost = null;
        try {
            var serviceTwo = StartupLock.acquire(
                    dynamoDb, table, sameHostKey, "service-two-2.0-pid2", Duration.ofMillis(500), FAST);
            assertThat(serviceTwo).isInstanceOf(AcquireResult.TimedOut.class);

            otherHost = acquired(StartupLock.acquire(
                    dynamoDb, table, otherHostKey, "service-two-2.0-pid2", Duration.ofMillis(500), FAST));
        } finally {
            serviceOne.release();
            if (nonNull(otherHost)) {
                otherHost.release();
            }
        }
    }

    @Test
    void acquire_returnsFailedAndLeavesNothingRunning_whenTableDoesNotExist() throws InterruptedException {
        var threadsBefore = lockClientThreadCount();

        var result = StartupLock.acquire(dynamoDb, "no-such-table-" + UUID.randomUUID(), newKey(), "owner",
                Duration.ofSeconds(30), FAST);

        assertAll(
                () -> assertThat(result).isInstanceOfSatisfying(AcquireResult.Failed.class,
                        failed -> assertThat(failed.cause()).isNotNull()),
                () -> assertThat(lockClientThreadCount()).isLessThanOrEqualTo(threadsBefore)
        );
    }

    @Test
    void acquire_returnsFailedQuickly_whenDynamoDbIsUnreachable() throws InterruptedException {
        var threadsBefore = lockClientThreadCount();

        try (var unreachable = DynamoDbLocalSupport.newClient(DynamoDbLocalSupport.freePort())) {
            var start = System.nanoTime();
            // A long maxWait: the failure must not be retried until it elapses
            var result = StartupLock.acquire(unreachable, table, newKey(), "owner", Duration.ofMinutes(5), FAST);
            var elapsed = Duration.ofNanos(System.nanoTime() - start);

            assertAll(
                    () -> assertThat(result).isInstanceOf(AcquireResult.Failed.class),
                    () -> assertThat(elapsed).isLessThan(Duration.ofSeconds(20))
            );
        }
        assertThat(lockClientThreadCount()).isLessThanOrEqualTo(threadsBefore);
    }

    @Test
    void acquire_propagatesInterruptAndLeavesNothingRunning() throws Exception {
        var key = newKey();
        var holder = acquired(StartupLock.acquire(dynamoDb, table, key, "holder", Duration.ofSeconds(5), FAST));
        var threadsWithHolder = lockClientThreadCount();
        var thrown = new AtomicReference<Throwable>();
        var waiter = new Thread(() -> {
            try {
                StartupLock.acquire(dynamoDb, table, key, "waiter", Duration.ofMinutes(5), FAST);
            } catch (InterruptedException e) {
                thrown.set(e);
            }
        });
        try {
            waiter.start();
            // TIMED_WAITING means it has seen the held lock and is pausing before its next check
            await().atMost(Duration.ofSeconds(10)).until(() -> waiter.getState() == Thread.State.TIMED_WAITING);
            waiter.interrupt();
            waiter.join(10_000);

            assertAll(
                    () -> assertThat(waiter.isAlive()).isFalse(),
                    () -> assertThat(thrown.get())
                            .isInstanceOf(InterruptedException.class)
                            .hasMessageContaining("Interrupted while acquiring startup lock " + key)
                            .hasCauseInstanceOf(Exception.class),
                    () -> assertThat(lockClientThreadCount()).isLessThanOrEqualTo(threadsWithHolder)
            );
        } finally {
            holder.release();
        }
    }

    @Test
    void release_doesNotThrow_whenDynamoDbHasGoneAway() throws InterruptedException {
        // Its own client, which we close, so we can see that release never throws
        var shortLived = DynamoDbLocalSupport.newClient();
        var lock = acquired(StartupLock.acquire(shortLived, table, newKey(), "owner", Duration.ofSeconds(5), FAST));
        shortLived.close();

        assertThatCode(lock::release).doesNotThrowAnyException();
    }
}
