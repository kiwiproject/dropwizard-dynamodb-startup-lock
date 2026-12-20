package org.kiwiproject.dynamodb.startuplock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.dropwizard.core.Application;
import io.dropwizard.core.Configuration;
import io.dropwizard.core.ConfiguredBundle;
import io.dropwizard.core.setup.Bootstrap;
import io.dropwizard.core.setup.Environment;
import io.dropwizard.lifecycle.Managed;
import io.dropwizard.testing.ConfigOverride;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@Timeout(90)
class StartupLockBundleTest {

    private static final String CONFIG = ResourceHelpers.resourceFilePath("test-config.yml");
    private static final String HOST = "bundle-test-host";
    private static final String LOCK_KEY = StartupLockConfiguration.lockKeyForHost(HOST);
    private static final Timing FAST =
            new Timing(Duration.ofSeconds(2), Duration.ofMillis(500), Duration.ofMillis(100), true);

    private static DynamoDbClient observer;
    private static String table;

    private static final AtomicBoolean LOCK_HELD_DURING_START = new AtomicBoolean();
    private static final AtomicReference<Integer> UNREACHABLE_PORT = new AtomicReference<>();
    private static final AtomicReference<String> TABLE_SEEN_BY_CLIENT_FACTORY = new AtomicReference<>();

    private static final AtomicReference<ListAppender<ILoggingEvent>> LOGS = new AtomicReference<>();

    private ListAppender<ILoggingEvent> logs;
    private Logger bundleLogger;

    public static class TestConfig extends Configuration {
        @JsonProperty
        StartupLockConfiguration startupLock;
    }

    public static class TestApp extends Application<TestConfig> {
        @Override
        public void initialize(Bootstrap<TestConfig> bootstrap) {
            // Dropwizard reconfigures logging after parsing the config, which detaches appenders added earlier,
            // so attach ours from a bundle that runs just before the one under test
            bootstrap.addBundle(new ConfiguredBundle<>() {
                @Override
                public void run(TestConfig configuration, Environment environment) {
                    ((Logger) LoggerFactory.getLogger(StartupLockBundle.class)).addAppender(LOGS.get());
                }
            });
            bootstrap.addBundle(lockBundle());
        }

        StartupLockBundle<TestConfig> lockBundle() {
            return new StartupLockBundle<>(this::lockConfig, this::ownerName, clientFactory());
        }

        String ownerName(TestConfig config) {
            return "test-service-1.0-pid1234";
        }

        StartupLockConfiguration lockConfig(TestConfig config) {
            return config.startupLock;
        }

        DynamoDbClientFactory clientFactory() {
            return new DynamoDbClientFactory(DynamoDbLocalSupport::newClient);
        }

        @Override
        public void run(TestConfig configuration, Environment environment) {
            environment.lifecycle().manage(new Managed() {
                @Override
                public void start() {
                    try {
                        LOCK_HELD_DURING_START.set(DynamoDbLocalSupport.lockRowExists(
                                observer, lockConfig(configuration).tableName(), lockConfig(configuration).resolveLockKey()));
                    } catch (RuntimeException e) {
                        LOCK_HELD_DURING_START.set(false); // e.g. the table does not exist
                    }
                }
            });
        }
    }

    public static class FailingApp extends TestApp {
        @Override
        public void run(TestConfig configuration, Environment environment) {
            environment.lifecycle().manage(new Managed() {
                @Override
                public void start() {
                    throw new IllegalStateException("simulated startup failure");
                }
            });
        }
    }

    public static class UnreachableDynamoDbApp extends TestApp {
        @Override
        DynamoDbClientFactory clientFactory() {
            return new DynamoDbClientFactory(() -> DynamoDbLocalSupport.newClient(UNREACHABLE_PORT.get()));
        }
    }

    /** Named type so the apps above can override how the client is built. */
    static final class DynamoDbClientFactory implements java.util.function.Function<TestConfig, DynamoDbClient> {
        private final java.util.function.Supplier<DynamoDbClient> delegate;

        DynamoDbClientFactory(java.util.function.Supplier<DynamoDbClient> delegate) {
            this.delegate = delegate;
        }

        @Override
        public DynamoDbClient apply(TestConfig configuration) {
            return delegate.get();
        }
    }

    /** Builds the client from the parsed configuration, using the Function constructor. */
    public static class ConfigDrivenClientApp extends TestApp {
        @Override
        StartupLockBundle<TestConfig> lockBundle() {
            return new StartupLockBundle<>(this::lockConfig, this::ownerName, configuration -> {
                TABLE_SEEN_BY_CLIENT_FACTORY.set(configuration.startupLock.tableName());
                return DynamoDbLocalSupport.newClient();
            });
        }
    }

    public static class BlankOwnerApp extends TestApp {
        @Override
        String ownerName(TestConfig config) {
            return " ";
        }
    }

    public static class ClientCannotBeCreatedApp extends TestApp {
        @Override
        DynamoDbClientFactory clientFactory() {
            return new DynamoDbClientFactory(() -> {
                throw software.amazon.awssdk.core.exception.SdkClientException.create("Unable to load region");
            });
        }
    }

    /** Like a shared base application might: the table name is supplied as a default, so the YAML does not need it. */
    public static class DefaultTableApp extends TestApp {
        @Override
        StartupLockConfiguration lockConfig(TestConfig config) {
            return config.startupLock.withTableNameIfMissing(table);
        }
    }

    public static class NoClientApp extends TestApp {
        @Override
        DynamoDbClientFactory clientFactory() {
            return new DynamoDbClientFactory(() -> {
                throw new AssertionError("No DynamoDbClient should be built when the lock is disabled");
            });
        }
    }

    @BeforeAll
    static void setUpAll() {
        observer = DynamoDbLocalSupport.newClient();
        table = DynamoDbLocalSupport.createLockTable();
    }

    @AfterAll
    static void tearDownAll() {
        observer.close();
    }

    @BeforeEach
    void setUp() {
        LOCK_HELD_DURING_START.set(false);
        TABLE_SEEN_BY_CLIENT_FACTORY.set(null);
        logs = new ListAppender<>();
        logs.start();
        LOGS.set(logs);
        bundleLogger = (Logger) LoggerFactory.getLogger(StartupLockBundle.class);
    }

    @AfterEach
    void tearDown() {
        bundleLogger.detachAppender(logs);
    }

    private DropwizardTestSupport<TestConfig> support(Class<? extends Application<TestConfig>> app, String maxWait) {
        return new DropwizardTestSupport<>(app, CONFIG,
                ConfigOverride.config("startupLock.tableName", table),
                ConfigOverride.config("startupLock.lockKey", LOCK_KEY),
                ConfigOverride.config("startupLock.maxWait", maxWait));
    }

    private boolean lockRowExists() {
        return DynamoDbLocalSupport.lockRowExists(observer, table, LOCK_KEY);
    }

    private boolean warned() {
        return loggedAt(Level.WARN);
    }

    private boolean loggedAt(Level level) {
        return logs.list.stream().anyMatch(e -> e.getLevel() == level
                && e.getFormattedMessage().contains("continuing startup without it")
                && e.getFormattedMessage().contains(LOCK_KEY));
    }

    @Test
    void lockIsHeldWhileStarting_andReleasedOnceServerHasStarted() throws Exception {
        var app = support(TestApp.class, "30 seconds");
        app.before();
        try {
            assertAll(
                    () -> assertThat(app.getLocalPort()).isPositive(),
                    () -> assertThat(LOCK_HELD_DURING_START).isTrue()
            );
            await().atMost(Duration.ofSeconds(5)).until(() -> !lockRowExists());
            assertThat(warned()).isFalse();
        } finally {
            app.after();
        }
    }

    @Test
    void lockIsReleasedWhenStartupFails() {
        var app = support(FailingApp.class, "30 seconds");
        try {
            assertThatThrownBy(app::before).isInstanceOf(Exception.class);
            await().atMost(Duration.ofSeconds(5)).until(() -> !lockRowExists());
        } finally {
            app.after();
        }
    }

    @Test
    void startsWithoutLock_andWarns_whenHeldByAnotherPastMaxWait() throws Exception {
        var holder = ((AcquireResult.Acquired) StartupLock.acquire(
                observer, table, LOCK_KEY, "other-service-9.9-9090", Duration.ofSeconds(5), FAST)).lock();
        var app = support(TestApp.class, "1 second");
        try {
            app.before();
            assertAll(
                    () -> assertThat(app.getLocalPort()).isPositive(),
                    () -> assertThat(warned()).isTrue(),
                    () -> assertThat(logs.list.stream().map(ILoggingEvent::getFormattedMessage))
                            .anyMatch(m -> m.contains("other-service-9.9-9090")
                                    && m.contains("test-service-1.0-pid1234")),
                    // not ours to release: the other owner still holds it
                    () -> assertThat(lockRowExists()).isTrue()
            );
        } finally {
            app.after();
            holder.release();
        }
    }

    @Test
    void startsWithoutLock_butLogsAnError_whenTableDoesNotExist() throws Exception {
        var missingTable = "no-such-table-" + UUID.randomUUID();
        var app = new DropwizardTestSupport<>(TestApp.class, CONFIG,
                ConfigOverride.config("startupLock.tableName", missingTable),
                ConfigOverride.config("startupLock.lockKey", LOCK_KEY));
        try {
            app.before();
            assertAll(
                    () -> assertThat(app.getLocalPort()).isPositive(),
                    () -> assertThat(loggedAt(Level.ERROR)).isTrue(),
                    () -> assertThat(warned()).isFalse(),
                    () -> assertThat(logs.list.stream().map(ILoggingEvent::getFormattedMessage))
                            .anyMatch(m -> m.contains(missingTable) && m.contains("configuration problem"))
            );
        } finally {
            app.after();
        }
    }

    @Test
    void startsWithoutLock_withinBoundedTime_whenDynamoDbIsUnreachable() throws Exception {
        UNREACHABLE_PORT.set(DynamoDbLocalSupport.freePort());
        var app = support(UnreachableDynamoDbApp.class, "5 minutes");
        try {
            var start = System.nanoTime();
            app.before();
            var elapsed = Duration.ofNanos(System.nanoTime() - start);

            assertAll(
                    () -> assertThat(app.getLocalPort()).isPositive(),
                    // unreachable could be an outage, so it is a warning and not the configuration-problem error
                    () -> assertThat(warned()).isTrue(),
                    () -> assertThat(loggedAt(Level.ERROR)).isFalse(),
                    () -> assertThat(elapsed).isLessThan(Duration.ofSeconds(30))
            );
        } finally {
            app.after();
        }
    }

    @Test
    void whenDisabled_startsWithoutBuildingAClientOrTouchingDynamoDb() throws Exception {
        // No table is configured either: it is not needed when disabled
        var app = new DropwizardTestSupport<>(NoClientApp.class, CONFIG,
                ConfigOverride.config("startupLock.enabled", "false"));
        try {
            app.before();
            assertAll(
                    () -> assertThat(app.getLocalPort()).isPositive(),
                    () -> assertThat(LOCK_HELD_DURING_START).isFalse(),
                    () -> assertThat(warned()).isFalse()
            );
        } finally {
            app.after();
        }
    }

    @Test
    void whenEnabledWithNoTable_startupFailsWithAClearError_andNoClientIsBuilt() {
        // Only maxWait is configured, and this app does not supply a default table
        var app = new DropwizardTestSupport<>(NoClientApp.class, CONFIG,
                ConfigOverride.config("startupLock.maxWait", "1 second"));
        try {
            assertThatThrownBy(app::before).hasStackTraceContaining("no tableName is configured");
        } finally {
            app.after();
        }
    }

    @Test
    void tableNameSuppliedAsADefault_isUsed_whenTheYamlOmitsIt() throws Exception {
        var app = new DropwizardTestSupport<>(DefaultTableApp.class, CONFIG,
                ConfigOverride.config("startupLock.lockKey", LOCK_KEY),
                ConfigOverride.config("startupLock.maxWait", "30 seconds"));
        app.before();
        try {
            assertAll(
                    () -> assertThat(app.getLocalPort()).isPositive(),
                    () -> assertThat(LOCK_HELD_DURING_START).isTrue()
            );
            await().atMost(Duration.ofSeconds(5)).until(() -> !lockRowExists());
        } finally {
            app.after();
        }
    }

    @Test
    void clientFactoryFunction_receivesTheParsedConfiguration_andItsClientTakesTheLock() throws Exception {
        var app = support(ConfigDrivenClientApp.class, "30 seconds");
        try {
            app.before();

            // The table name only exists in the parsed configuration (it was set as a config override)
            assertAll(
                    () -> assertThat(TABLE_SEEN_BY_CLIENT_FACTORY.get()).isEqualTo(table),
                    () -> assertThat(LOCK_HELD_DURING_START).isTrue()
            );
        } finally {
            app.after();
        }
        assertThat(lockRowExists()).isFalse();
    }

    @Test
    void blankOwnerName_failsStartup() {
        var app = support(BlankOwnerApp.class, "30 seconds");
        try {
            assertThatThrownBy(app::before).hasStackTraceContaining("owner name must not be blank");
            assertThat(lockRowExists()).isFalse();
        } finally {
            app.after();
        }
    }

    @Test
    void clientThatCannotBeCreated_startsWithoutLock_butLogsAnError() throws Exception {
        var app = support(ClientCannotBeCreatedApp.class, "30 seconds");
        try {
            app.before();
            assertAll(
                    () -> assertThat(app.getLocalPort()).isPositive(),
                    () -> assertThat(loggedAt(Level.ERROR)).isTrue(),
                    () -> assertThat(warned()).isFalse(),
                    () -> assertThat(logs.list.stream().map(ILoggingEvent::getFormattedMessage))
                            .anyMatch(m -> m.contains("could not create the DynamoDbClient"))
            );
        } finally {
            app.after();
        }
    }

    @Test
    void interruptWhileWaitingIsNotSwallowed() throws Exception {
        var holder = ((AcquireResult.Acquired) StartupLock.acquire(
                observer, table, LOCK_KEY, "other-service", Duration.ofSeconds(5), FAST)).lock();
        var bundle = new StartupLockBundle<TestConfig>(
                c -> c.startupLock, c -> "owner", c -> DynamoDbLocalSupport.newClient());
        var config = new TestConfig();
        config.startupLock = new StartupLockConfiguration(table, LOCK_KEY, io.dropwizard.util.Duration.minutes(5), null);

        var thrown = new AtomicReference<Throwable>();
        var interruptedFlag = new AtomicBoolean();
        var thread = new Thread(() -> {
            try {
                bundle.run(config, new Environment("interrupt-test"));
            } catch (Exception e) {
                thrown.set(e);
                interruptedFlag.set(Thread.currentThread().isInterrupted());
            }
        });
        try {
            thread.start();
            // TIMED_WAITING means it has seen the held lock and is pausing before its next check
            await().atMost(Duration.ofSeconds(10)).until(() -> thread.getState() == Thread.State.TIMED_WAITING);
            thread.interrupt();
            thread.join(15_000);

            assertAll(
                    () -> assertThat(thread.isAlive()).isFalse(),
                    () -> assertThat(thrown.get())
                            .isInstanceOf(InterruptedException.class)
                            .hasMessageContaining(LOCK_KEY),
                    () -> assertThat(interruptedFlag).isTrue()
            );
        } finally {
            holder.release();
        }
    }
}
