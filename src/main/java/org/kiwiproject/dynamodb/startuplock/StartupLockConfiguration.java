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
 * @param tableName the existing DynamoDB table (String partition key named "key", no sort key); required unless
 *                  {@code enabled} is false
 * @param lockKey   overrides the whole lock key; optional, defaults to {@code kiwi-startup-lock-<ip address>}
 * @param maxWait   the longest to wait for the lock before starting without it; optional, defaults to 5 minutes
 * @param enabled   false to not take the lock at all; optional, defaults to true
 */
public record StartupLockConfiguration(@Nullable String tableName,
                                       @Nullable String lockKey,
                                       Duration maxWait,
                                       Boolean enabled) {

    private static final String LOCK_KEY_PREFIX = "kiwi-startup-lock-";

    /** The default for {@code maxWait}: after a multi-service deploy, the last service on a host waits for the others. */
    public static final Duration DEFAULT_MAX_WAIT = Duration.minutes(5);

    public StartupLockConfiguration {
        if (enabled == null) {
            enabled = true;
        }
        if (enabled && (tableName == null || tableName.isBlank())) {
            throw new IllegalArgumentException("tableName must not be blank when the startup lock is enabled");
        }
        if (lockKey != null && lockKey.isBlank()) {
            throw new IllegalArgumentException("lockKey must not be blank when specified");
        }
        if (maxWait == null) {
            maxWait = DEFAULT_MAX_WAIT;
        }
    }

    /** Use the default lock key and maximum wait. */
    public static StartupLockConfiguration ofTable(String tableName) {
        return new StartupLockConfiguration(tableName, null, null, null);
    }

    /** Do not take the startup lock. No table is needed and DynamoDB is never contacted. */
    public static StartupLockConfiguration disabled() {
        return new StartupLockConfiguration(null, null, null, false);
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
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("host must not be blank");
        }
        return LOCK_KEY_PREFIX + host;
    }

    /**
     * The key to lock: the configured {@code lockKey} if there is one, otherwise
     * {@code kiwi-startup-lock-<ip address>}.
     *
     * @throws IllegalStateException if no key is configured and this machine's IP address cannot be determined
     */
    public String resolveLockKey() {
        return lockKey != null ? lockKey : lockKeyForHost(localHostAddress());
    }

    private static String localHostAddress() {
        try {
            return InetAddress.getLocalHost().getHostAddress();
        } catch (UnknownHostException e) {
            throw new IllegalStateException("Cannot determine this host's IP address; set 'lockKey' explicitly", e);
        }
    }
}
