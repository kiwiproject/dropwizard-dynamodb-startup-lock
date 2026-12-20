package org.kiwiproject.dynamodb.startuplock;

import static java.util.Objects.isNull;
import static java.util.Objects.nonNull;

import io.dropwizard.util.Duration;
import org.jspecify.annotations.Nullable;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Configuration for {@link StartupLockBundle}, deserializable from a service's YAML, for example:
 * <pre>
 * startupLock:
 *   tableName: service-leader-locks
 *   maxWait: 5 minutes
 * </pre>
 * <p>
 * The table name can be left out of the YAML if the application supplies a default with
 * {@link #withTableNameIfMissing(String)}. If the lock is enabled and there is still no table name, the bundle fails
 * startup with a clear error, because that is a configuration mistake and not something that went wrong at runtime.
 * <p>
 * Services that do not need the lock, such as those with static ports, can turn it off, in which case no table is
 * needed and DynamoDB is never contacted:
 * <pre>
 * startupLock:
 *   enabled: false
 * </pre>
 * <p>
 * The lock is per host: by default its key is {@code kiwi-startup-lock-<ip address>}, so every service on a host
 * competes for the same lock. The IP address is the one from {@code InetAddress.getLocalHost()}, as in the ZooKeeper startup lock this
 * replaces. Setting {@code lockKey} overrides that, for example to isolate functional tests in a shared table. The
 * key is then used verbatim, so keep it per host (and not per service) if it is meant to prevent port collisions.
 *
 * @param tableName the existing DynamoDB table (String partition key named "key", no sort key); required when
 *                  {@code enabled} is true, but it may be supplied by the application as a default
 * @param lockKey   overrides the whole lock key; optional, defaults to {@code kiwi-startup-lock-<ip address>}
 * @param maxWait   the longest to wait for the lock before starting without it; optional, defaults to 5 minutes
 * @param enabled   false to not take the lock at all; optional, defaults to true
 */
public record StartupLockConfiguration(@Nullable String tableName,
                                       @Nullable String lockKey,
                                       Duration maxWait,
                                       Boolean enabled) {

    private static final String LOCK_KEY_PREFIX = "kiwi-startup-lock-";

    /** The default for {@code maxWait}: after a multiservice deployment, the last service on a host waits for the others. */
    public static final Duration DEFAULT_MAX_WAIT = Duration.minutes(5);

    public StartupLockConfiguration {
        if (isNull(enabled)) {
            enabled = true;
        }
        if (nonNull(lockKey) && lockKey.isBlank()) {
            throw new IllegalArgumentException("lockKey must not be blank when specified");
        }
        if (isNull(maxWait)) {
            maxWait = DEFAULT_MAX_WAIT;
        }
    }

    /** Use the default lock key and maximum wait. */
    public static StartupLockConfiguration ofTable(String tableName) {
        requireNotBlank(tableName, "tableName");
        return new StartupLockConfiguration(tableName, null, null, null);
    }

    /**
     * Use the defaults for everything: the lock is enabled, with the default lock key and maximum wait, and no table
     * name, which the application can supply with {@link #withTableNameIfMissing(String)}. Use it as the initial value
     * of the field in the application's configuration class, so that {@code startupLock} can be left out of the YAML.
     */
    public static StartupLockConfiguration ofDefaults() {
        return new StartupLockConfiguration(null, null, null, null);
    }

    /** Do not take the startup lock. No table is needed and DynamoDB is never contacted. */
    public static StartupLockConfiguration disabled() {
        return new StartupLockConfiguration(null, null, null, false);
    }

    /**
     * Returns this configuration if it has a table name, otherwise a copy with the given one as the default. Use it so
     * services do not have to repeat the table name in their YAML, while still being able to override other settings.
     *
     * @param defaultTableName the table name to use when none is configured
     * @throws IllegalArgumentException if defaultTableName is blank
     */
    public StartupLockConfiguration withTableNameIfMissing(String defaultTableName) {
        requireNotBlank(defaultTableName, "defaultTableName");
        return hasTableName() ? this : new StartupLockConfiguration(defaultTableName, lockKey, maxWait, enabled);
    }

    boolean hasTableName() {
        return nonNull(tableName) && !tableName.isBlank();
    }

    private static void requireNotBlank(String value, String name) {
        if (isNull(value) || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }

    /**
     * The per-host lock key for the given host, {@code kiwi-startup-lock-<host>}, where the host is an IP address by
     * default. This is also the default key, so use it when setting {@code lockKey} (for example in functional tests)
     * to follow the same convention.
     *
     * @param host the host identifier, normally its IP address
     * @throws IllegalArgumentException if host is blank
     */
    public static String lockKeyForHost(String host) {
        if (isNull(host) || host.isBlank()) {
            throw new IllegalArgumentException("host must not be blank");
        }
        return LOCK_KEY_PREFIX + host;
    }

    /**
     * The key to lock: the configured {@code lockKey} if there is one, otherwise
     * {@code kiwi-startup-lock-<ip address>}.
     *
     * @throws IllegalStateException if no key is configured and this machine's IP address cannot be determined, or is a
     *                               loopback or wildcard address
     */
    public String resolveLockKey() {
        return nonNull(lockKey) ? lockKey : lockKeyForHost(localHostAddress());
    }

    /**
     * A loopback or wildcard address is the same on every host, so using it would make all hosts share one lock.
     */
    static String hostAddressOf(InetAddress address) {
        if (address.isLoopbackAddress() || address.isAnyLocalAddress()) {
            throw new IllegalStateException("This host's address (" + address.getHostAddress() + ") is a loopback or"
                    + " wildcard address, so it is not unique per host; set 'lockKey' explicitly");
        }
        return address.getHostAddress();
    }

    private static String localHostAddress() {
        try {
            return hostAddressOf(InetAddress.getLocalHost());
        } catch (UnknownHostException e) {
            throw new IllegalStateException("Cannot determine this host's IP address; set 'lockKey' explicitly", e);
        }
    }
}
