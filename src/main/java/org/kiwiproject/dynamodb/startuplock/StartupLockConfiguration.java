package org.kiwiproject.dynamodb.startuplock;

import io.dropwizard.util.Duration;
import java.net.InetAddress;
import java.net.UnknownHostException;
import org.jspecify.annotations.Nullable;

/**
 * Configuration for {@link StartupLockBundle}, deserializable from a service's YAML, for example:
 * <pre>
 * startupLock:
 *   tableName: service-leader-locks
 *   maxWait: 5 minutes
 * </pre>
 * <p>
 * The lock is per host: by default its key is {@code startup-<hostname>}, so every service on a host competes for the
 * same lock. Setting {@code lockKey} overrides that, for example to isolate functional tests in a shared table. The
 * key is then used verbatim, so keep it per host (and not per service) if it is meant to prevent port collisions.
 *
 * @param tableName the existing DynamoDB table (String partition key named "key", no sort key); required
 * @param lockKey   overrides the whole lock key; optional, defaults to {@code startup-<hostname>}
 * @param maxWait   the longest to wait for the lock before starting without it; optional, defaults to 5 minutes
 */
public record StartupLockConfiguration(String tableName, @Nullable String lockKey, Duration maxWait) {

    /** The default for {@code maxWait}: after a multi-service deploy, the last service on a host waits for the others. */
    public static final Duration DEFAULT_MAX_WAIT = Duration.minutes(5);

    public StartupLockConfiguration {
        if (tableName == null || tableName.isBlank()) {
            throw new IllegalArgumentException("tableName must not be blank");
        }
        if (lockKey != null && lockKey.isBlank()) {
            throw new IllegalArgumentException("lockKey must not be blank when specified");
        }
        if (maxWait == null) {
            maxWait = DEFAULT_MAX_WAIT;
        }
    }

    private static final String LOCK_KEY_PREFIX = "startup-";

    /** Use the default lock key and maximum wait. */
    public static StartupLockConfiguration ofTable(String tableName) {
        return new StartupLockConfiguration(tableName, null, null);
    }

    /**
     * The per-host lock key for the given host name, {@code startup-<hostname>}. This is also the default key, so
     * use it when setting {@code lockKey} (for example in functional tests) to follow the same convention.
     *
     * @throws IllegalArgumentException if hostname is blank
     */
    public static String lockKeyForHost(String hostname) {
        if (hostname == null || hostname.isBlank()) {
            throw new IllegalArgumentException("hostname must not be blank");
        }
        return LOCK_KEY_PREFIX + hostname;
    }

    /**
     * The key to lock: the configured {@code lockKey} if there is one, otherwise {@code startup-<hostname>}.
     *
     * @throws IllegalStateException if no key is configured and this machine's host name cannot be determined
     */
    public String resolveLockKey() {
        return lockKey != null ? lockKey : lockKeyForHost(localHostName());
    }

    private static String localHostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            throw new IllegalStateException("Cannot determine this host's name; set 'lockKey' explicitly", e);
        }
    }
}
