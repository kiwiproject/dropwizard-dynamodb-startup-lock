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
 * The lock is per host: its key is always {@code startup-<hostname>}, so every service on a host competes for the
 * same lock. There is deliberately no way to set the whole key, so it cannot be keyed by service name by accident.
 *
 * @param tableName the existing DynamoDB table (String partition key named "key", no sort key); required
 * @param hostname  overrides the host name used in the lock key; optional, defaults to this machine's host name
 * @param maxWait   the longest to wait for the lock before starting without it; optional, defaults to 5 minutes
 */
public record StartupLockConfiguration(String tableName, @Nullable String hostname, Duration maxWait) {

    /** The default for {@code maxWait}: after a multi-service deploy, the last service on a host waits for the others. */
    public static final Duration DEFAULT_MAX_WAIT = Duration.minutes(5);

    public StartupLockConfiguration {
        if (tableName == null || tableName.isBlank()) {
            throw new IllegalArgumentException("tableName must not be blank");
        }
        if (hostname != null && hostname.isBlank()) {
            throw new IllegalArgumentException("hostname must not be blank when specified");
        }
        if (maxWait == null) {
            maxWait = DEFAULT_MAX_WAIT;
        }
    }

    /** Use the default host name and maximum wait. */
    public static StartupLockConfiguration ofTable(String tableName) {
        return new StartupLockConfiguration(tableName, null, null);
    }

    /**
     * The lock key, {@code startup-<hostname>}.
     *
     * @throws IllegalStateException if no hostname is configured and this machine's host name cannot be determined
     */
    public String lockKey() {
        return "startup-" + (hostname != null ? hostname : localHostName());
    }

    private static String localHostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            throw new IllegalStateException("Cannot determine this host's name; set 'hostname' explicitly", e);
        }
    }
}
