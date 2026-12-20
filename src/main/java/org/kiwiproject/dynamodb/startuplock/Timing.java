package org.kiwiproject.dynamodb.startuplock;

import java.time.Duration;

/**
 * Lease, heartbeat, and polling settings. Package-private so tests can use short values; the defaults match the
 * leader latch libraries.
 *
 * @param heartbeatThread false simulates a process that died while holding the lock (nothing renews the lease)
 */
record Timing(Duration lease, Duration heartbeat, Duration pollInterval, boolean heartbeatThread) {

    static final Timing DEFAULT =
            new Timing(Duration.ofSeconds(30), Duration.ofSeconds(5), Duration.ofSeconds(1), true);
}
