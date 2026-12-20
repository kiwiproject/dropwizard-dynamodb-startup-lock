package org.kiwiproject.dynamodb.startuplock;

import static java.util.Objects.isNull;
import static java.util.Objects.nonNull;
import static java.util.Objects.requireNonNull;
import static org.kiwiproject.dropwizard.lifecycle.KiwiDropwizardLifecycles.manageOnlyStop;
import static org.kiwiproject.io.KiwiIO.closeQuietly;

import com.amazonaws.services.dynamodbv2.model.LockTableDoesNotExistException;
import io.dropwizard.core.Configuration;
import io.dropwizard.core.ConfiguredBundle;
import io.dropwizard.core.setup.Environment;
import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;

import java.time.Duration;
import java.util.function.Function;

/**
 * Takes a per-host {@link StartupLock} when the bundle runs, and releases it once the Jetty server has started (so
 * the application and admin ports are bound). If startup fails, the lock is released when the application stops.
 * <p>
 * Add it <em>first</em> in {@code initialize()} so the lock is taken before other bundles do startup work, and take
 * care not to choose any ports before then:
 * <pre>{@code
 * bootstrap.addBundle(new StartupLockBundle<>(
 *         MyConfiguration::getStartupLock,
 *         config -> "my-service-1.2.3-pid" + ProcessHandle.current().pid()));
 * }</pre>
 * <p>
 * <strong>The lock is advisory and fails open.</strong> If it cannot be acquired within the configured maximum wait,
 * or DynamoDB is unreachable or errors, a warning is logged and startup continues without the lock. It reduces
 * port-collision races; it does not guarantee they cannot happen. Startup is stopped only by thread interruption, or
 * by a lock that is enabled with no table name configured, a blank owner name, or a client supplier that returns
 * null (mistakes in the application). A table that does not exist, access being denied, a wrong key schema, a client
 * that cannot be created (for example no region or credentials), or an IP address that cannot be determined also fail
 * open but are logged at ERROR, since they are almost certainly configuration problems.
 * <p>
 * The bundle closes the {@link DynamoDbClient} after releasing the lock: the default one it builds, or the one the
 * client factory you give it returns. The bundle must be added in {@code initialize()}, before the
 * configuration is available, so a service that does not need the lock (for example one with static ports) turns it
 * off with {@code enabled: false} in its {@link StartupLockConfiguration}; then no client is built and DynamoDB is
 * never contacted.
 *
 * @param <C> the application's configuration type
 */
@Slf4j
public class StartupLockBundle<C extends Configuration> implements ConfiguredBundle<C> {

    private final Function<C, StartupLockConfiguration> configurationProvider;
    private final Function<C, String> ownerNameProvider;
    private final Function<C, DynamoDbClient> dynamoDbClientFactory;

    /**
     * Uses a client with the default region and credentials and short, bounded timeouts (2 seconds per attempt, 5
     * seconds per call), so an unreachable DynamoDB delays startup by about 5 seconds and not minutes.
     *
     * @param configurationProvider gets the lock configuration from the application's configuration
     * @param ownerNameProvider     gets the owner name recorded in the lock row, which should identify the service
     *                              and its version, plus the process id to tell instances apart, so that it is clear
     *                              who holds the lock. It cannot include a dynamically assigned port, since the
     *                              port is chosen after the lock is taken
     */
    public StartupLockBundle(Function<C, StartupLockConfiguration> configurationProvider,
                             Function<C, String> ownerNameProvider) {
        this(configurationProvider, ownerNameProvider, configuration -> newBoundedClient());
    }

    /**
     * Use your own client, built from the application's configuration, for example to set a region, endpoint,
     * credentials, or key stores and trust stores from the YAML. Bound its timeouts yourself (see the README). The
     * bundle closes the client it gets from the factory.
     * <p>
     * The factory runs when the bundle runs, with the parsed configuration, and only if the lock is enabled. (It is a
     * function of the configuration, and not a supplier, because the bundle is created in {@code initialize()}, before
     * the configuration is available.) If it does not need the configuration, ignore it. If it throws, startup
     * continues without the lock, and the failure is logged at ERROR. If it returns {@code null}, startup fails.
     *
     * @param dynamoDbClientFactory builds the client from the application's configuration
     */
    public StartupLockBundle(Function<C, StartupLockConfiguration> configurationProvider,
                             Function<C, String> ownerNameProvider,
                             Function<C, DynamoDbClient> dynamoDbClientFactory) {
        this.configurationProvider = requireNonNull(configurationProvider, "configurationProvider must not be null");
        this.ownerNameProvider = requireNonNull(ownerNameProvider, "ownerNameProvider must not be null");
        this.dynamoDbClientFactory = requireNonNull(dynamoDbClientFactory, "dynamoDbClientFactory must not be null");
    }

    /**
     * One attempt may take at most 2 seconds, and all attempts (including retries) at most 5 seconds, which is also
     * the heartbeat period. So the worst case for a failed acquire is about 5 seconds.
     */
    @SuppressWarnings({"java:S6241", "java:S6242"}) // deliberately the default region and credentials chains
    private static DynamoDbClient newBoundedClient() {
        return DynamoDbClient.builder()
                .overrideConfiguration(ClientOverrideConfiguration.builder()
                        .apiCallAttemptTimeout(Duration.ofSeconds(2))
                        .apiCallTimeout(Duration.ofSeconds(5))
                        .build())
                .build();
    }

    @Override
    public void run(C configuration, Environment environment) throws Exception {
        var lockConfig = configurationProvider.apply(configuration);
        if (Boolean.FALSE.equals(lockConfig.enabled())) {
            LOG.info("Startup lock is disabled; starting without it");
            return;
        }
        if (!lockConfig.hasTableName()) {
            // A missing setting is a configuration mistake, not something that went wrong at runtime, so it is not
            // failed open: otherwise the lock would silently be off and port collisions would return unexplained.
            throw new IllegalStateException("The startup lock is enabled but no tableName is configured. Set"
                    + " startupLock.tableName, supply a default with StartupLockConfiguration.withTableNameIfMissing,"
                    + " or set startupLock.enabled to false.");
        }

        var ownerName = ownerNameProvider.apply(configuration);
        if (isNull(ownerName) || ownerName.isBlank()) {
            // Like a missing table name, a blank owner name is a mistake in the application's code or configuration
            throw new IllegalStateException("The startup lock owner name must not be blank. Provide the service"
                    + " name, version, and process id (the port is not known yet when ports are assigned dynamically).");
        }

        String lockKey;
        try {
            lockKey = lockConfig.resolveLockKey();
        } catch (IllegalStateException e) {
            LOG.error("Cannot determine the startup lock key for {}; set startupLock.lockKey. Continuing startup"
                    + " without it", ownerName, e);
            return;
        }

        DynamoDbClient dynamoDb;
        try {
            dynamoDb = dynamoDbClientFactory.apply(configuration);
        } catch (RuntimeException e) {
            LOG.error("The startup lock {} is NOT working for {}: could not create the DynamoDbClient, which is almost"
                            + " certainly a configuration problem (check the AWS region and credentials); continuing"
                            + " startup without it",
                    lockKey, ownerName, e);
            return;
        }
        if (isNull(dynamoDb)) {
            throw new IllegalStateException("The DynamoDbClient factory returned null");
        }

        try {
            var result = StartupLock.acquire(dynamoDb, lockConfig.tableName(), lockKey, ownerName,
                    lockConfig.maxWait().toJavaDuration());

            if (result instanceof AcquireResult.Acquired acquired) {
                manageLock(environment, dynamoDb, acquired.lock());
                return;
            }

            logNotAcquired(ownerName, lockKey, lockConfig, result);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            closeQuietly(dynamoDb);
            throw e;
        } catch (RuntimeException e) {
            LOG.warn("Could not acquire startup lock {} for {}; continuing startup without it", lockKey, ownerName, e);
        }

        // Only reached when no lock is held, so nothing needs the client anymore
        closeQuietly(dynamoDb);
    }

    private static void manageLock(Environment environment, DynamoDbClient dynamoDb, StartupLock lock) {
        // Registered before the lock's own Managed. Dropwizard stops managed objects in reverse registration
        // order, so the lock is released first and the client closed after it.
        manageOnlyStop(environment.lifecycle(), dynamoDb::close);

        // Normal path: the server has started, so its ports are bound
        environment.lifecycle().addServerLifecycleListener(server -> lock.release());

        // Failed startup: the server never started, so release when the application stops
        manageOnlyStop(environment.lifecycle(), lock::release);
    }

    private static void logNotAcquired(String ownerName,
                                       String lockKey,
                                       StartupLockConfiguration lockConfig,
                                       AcquireResult result) {
        if (result instanceof AcquireResult.TimedOut timedOut) {
            LOG.warn("Could not acquire startup lock {} for {} within {} (still held by {}); continuing startup without it",
                    lockKey, ownerName, lockConfig.maxWait(), timedOut.heldBy().orElse("unknown"));
        } else if (result instanceof AcquireResult.Failed failed) {
            if (isLikelyMisconfiguration(failed.cause())) {
                // Still fails open, but loudly: the lock is silently off until someone fixes the configuration
                LOG.error("The startup lock {} is NOT working for {}: table {} does not exist, access to it is denied,"
                                + " or it is not set up as expected (it needs a String partition key named 'key' and no"
                                + " sort key). This is almost certainly a configuration problem (check the table name,"
                                + " its key schema, and IAM permissions); continuing startup without it",
                        lockKey, ownerName, lockConfig.tableName(), failed.cause());
            } else {
                LOG.warn("Could not acquire startup lock {} for {} because the lock service failed; continuing startup"
                                + " without it. If the cause below has no details, the underlying error is logged by"
                                + " the lock client's own logger (com.amazonaws.services.dynamodbv2.AmazonDynamoDBLockClient)",
                        lockKey, ownerName, failed.cause());
            }
        }
    }

    /**
     * Whether DynamoDB gave a definite answer that points at configuration and not at an outage: the table does not
     * exist, access to it is denied, or the request is invalid for the table (for example its key schema is wrong).
     * Unreachable endpoints, timeouts, and throttling are not included.
     */
    static boolean isLikelyMisconfiguration(Throwable failure) {
        for (var t = failure; nonNull(t); t = t.getCause()) {
            if (t instanceof ResourceNotFoundException || t instanceof LockTableDoesNotExistException) {
                return true;
            }
            if (t instanceof AwsServiceException serviceException && isConfigurationError(serviceException)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isConfigurationError(AwsServiceException e) {
        var errorCode = isNull(e.awsErrorDetails()) ? null : e.awsErrorDetails().errorCode();
        return e.statusCode() == 403
                || "AccessDeniedException".equals(errorCode)
                || "UnrecognizedClientException".equals(errorCode)
                || "ValidationException".equals(errorCode);  // e.g. the table's key schema is not what we need
    }
}
