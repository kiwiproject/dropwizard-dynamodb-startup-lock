### Dropwizard DynamoDB Startup Lock

[![Build](https://github.com/kiwiproject/dropwizard-dynamodb-startup-lock/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/kiwiproject/dropwizard-dynamodb-startup-lock/actions/workflows/build.yml?query=branch%3Amain)
[![Quality Gate Status](https://sonarcloud.io/api/project_badges/measure?project=kiwiproject_dropwizard-dynamodb-startup-lock&metric=alert_status)](https://sonarcloud.io/dashboard?id=kiwiproject_dropwizard-dynamodb-startup-lock)
[![Coverage](https://sonarcloud.io/api/project_badges/measure?project=kiwiproject_dropwizard-dynamodb-startup-lock&metric=coverage)](https://sonarcloud.io/dashboard?id=kiwiproject_dropwizard-dynamodb-startup-lock)
[![CodeQL](https://github.com/kiwiproject/dropwizard-dynamodb-startup-lock/actions/workflows/codeql.yml/badge.svg)](https://github.com/kiwiproject/dropwizard-dynamodb-startup-lock/actions/workflows/codeql.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](https://opensource.org/licenses/MIT)
[![Maven Central](https://img.shields.io/maven-central/v/org.kiwiproject/dropwizard-dynamodb-startup-lock)](https://central.sonatype.com/artifact/org.kiwiproject/dropwizard-dynamodb-startup-lock/)

A small Dropwizard bundle that takes a **per-host** lock in DynamoDB while a service starts, so that services starting
on the same host at the same time do not choose the same ports.

> **Temporary.** This is a stopgap for host-level port conflicts, replacing the Curator/ZooKeeper startup lock while we
> remove ZooKeeper. It goes away once we run on ECS/containers, and then this repository will be archived. The version
> stays at 0.x.

> **The lock is advisory.** It fails open: if the lock cannot be acquired in time, or DynamoDB is unreachable or
> returns an error, a warning is logged and the service starts *without* the lock. It reduces port-collision races but
> does not guarantee they cannot happen. Apart from thread interruption, the only things that stop startup are
> mistakes in the application's own setup: the lock is enabled with no table name, or the owner name is blank.

## How it works

- By default, the lock key is `kiwi-startup-lock-<ip address>` (from `InetAddress.getLocalHost()`, as in the ZooKeeper
  lock this replaces), so all services on a host compete for the same lock. If the address is a loopback or wildcard
  address (some hosts map their own name to `127.0.0.1` or `127.0.1.1`), it is not unique per host, so no key is made:
  an error is logged, and the service starts without the lock until you set `lockKey`. You can set
  `lockKey` to override it (for example to isolate functional tests in a real AWS environment); it is then used
  verbatim, so keep it per host and not per service if it is meant to prevent port collisions.
  `StartupLockConfiguration.lockKeyForHost(host)` builds a key that follows the default `kiwi-startup-lock-<ip address>`
  convention.
- The owner name (you provide it) is stored in the lock row so you can see who holds the lock. The port cannot be part
  of it when ports are assigned dynamically, because they are chosen after the lock is taken. Use the service name
  and version, plus the process id to tell apart two instances of the same service on a host.
- The lock is acquired when the bundle runs, so add the bundle **first** and choose no ports before then.
- It is released once the Jetty server has started (application and admin connectors are bound). If startup fails
  after the lock was taken, it is released when the application stops.
- A heartbeat keeps the lease alive (30s lease, 5s heartbeat). If the process dies, the lease expires and another
  service can take the lock over after it has seen the row unchanged for one lease (about 30s).

## Usage

```xml
<dependency>
    <groupId>org.kiwiproject</groupId>
    <artifactId>dropwizard-dynamodb-startup-lock</artifactId>
    <version>[current-version]</version>
</dependency>
```

In your configuration class:

```java
@NotNull
private StartupLockConfiguration startupLock = StartupLockConfiguration.ofDefaults();   // plus getter/setter
```

Starting from `ofDefaults()` (the lock enabled, with the default key and wait, and no table) means the `startupLock`
section can be left out of the YAML completely when the application supplies the table name, as described below.
Without an initial value, the section is required in every service's YAML.

`@NotNull` matters: the bundle needs the configuration, and a missing one would otherwise fail startup with a
`NullPointerException` instead of a clear configuration error. A blank `lockKey` is rejected when the YAML is parsed.

The table name can also be left out of the YAML if the application supplies a default, which is how a shared base
application can avoid repeating it in every service's YAML while still letting a service override other settings:

```java
bootstrap.addBundle(new StartupLockBundle<>(
        config -> config.getStartupLock().withTableNameIfMissing("service-leader-locks"),
        config -> "my-service-1.2.3-pid" + ProcessHandle.current().pid()));
```

If the lock is enabled and there is still no table name, startup fails with an error naming the setting. This is
checked before anything else happens, so no ports have been chosen and DynamoDB has not been contacted.

```yaml
startupLock:
  tableName: service-leader-locks
  maxWait: 5 minutes          # optional, default 5 minutes
  # lockKey: my-test-key      # optional, default is kiwi-startup-lock-<this machine's IP address>
```

In your application:

```java
@Override
public void initialize(Bootstrap<MyConfiguration> bootstrap) {
    // Add it first, so the lock is taken before other bundles do startup work
    bootstrap.addBundle(new StartupLockBundle<>(
            MyConfiguration::getStartupLock,
            config -> "my-service-1.2.3-pid" + ProcessHandle.current().pid()));   // service, version, process id
}
```

Services that do not need the lock, such as those with static ports, turn it off in their configuration. The bundle
is added in `initialize()`, before the configuration is available, so this is the way to opt out. No table is needed,
no client is built, and DynamoDB is never contacted:

```yaml
startupLock:
  enabled: false
```

The bundle builds its own `DynamoDbClient` (default region and credentials, 2s per attempt and 5s per call
timeouts) and closes it after releasing the lock. To customize the client (for example to set an endpoint, region, or
credentials), pass a `Function<C, DynamoDbClient>` as a third argument, which builds the client from the application's
configuration; the bundle closes what it returns (see below).

### Custom client (custom key stores and trust stores, endpoints, timeouts)

Where the default client is not enough, such as an environment with its own certificate authority, a mutual TLS
requirement, or a private DynamoDB endpoint, pass a function that builds the client from the application's
configuration, so its settings (such as the key store and trust store paths) can come from the YAML:

```java
bootstrap.addBundle(new StartupLockBundle<MyConfiguration>(
        MyConfiguration::getStartupLock,
        MyConfiguration::startupLockOwnerName,
        MyApplication::newDynamoDbClient));
```

```java
static DynamoDbClient newDynamoDbClient(MyConfiguration configuration) {
    TrustManager[] trustManagers;
    KeyManager[] keyManagers;
    try {
        // load these from the trust store and key store named in the configuration, with KeyStore,
        // TrustManagerFactory and KeyManagerFactory
        trustManagers = loadTrustManagers(configuration);
        keyManagers = loadKeyManagers(configuration);
    } catch (GeneralSecurityException | IOException e) {
        throw new IllegalStateException("Unable to load the key store or trust store", e);
    }

    var httpClientBuilder = Apache5HttpClient.builder()
            .tlsTrustManagersProvider(() -> trustManagers)
            .tlsKeyManagersProvider(() -> keyManagers)
            .connectionTimeout(Duration.ofSeconds(2))
            .socketTimeout(Duration.ofSeconds(3))
            .connectionAcquisitionTimeout(Duration.ofSeconds(3));

    return DynamoDbClient.builder()
            .httpClientBuilder(httpClientBuilder)
            .region(Region.US_EAST_1)
            .endpointOverride(URI.create(configuration.getDynamoDbEndpoint()))
            .overrideConfiguration(ClientOverrideConfiguration.builder()
                    .apiCallAttemptTimeout(Duration.ofSeconds(2))
                    .apiCallTimeout(Duration.ofSeconds(5))
                    .build())
            .build();
}
```

Things to know when supplying your own client:

- The function runs only when the lock is enabled, with the parsed configuration (it has to be a function of the
  configuration, because the bundle is created in `initialize()`, before the configuration exists). If your client does
  not depend on the configuration, ignore the parameter: `configuration -> newDynamoDbClient()`. The bundle closes the
  client it returns, after releasing the lock (or straight away if the lock was not acquired). Pass the HTTP client as a
  *builder*, as above, so that closing the `DynamoDbClient` also closes the HTTP client.
- If the function throws, the bundle logs an ERROR and starts without the lock, as for any other configuration
  problem. If it returns `null`, startup fails.
- Set the timeouts yourself: the 2s per attempt and 5s per call limits only apply to the default client. Keep
  `apiCallTimeout` at or below the 5s heartbeat period, so that a stalled call cannot outlast the heartbeat.
- `Apache5HttpClient` comes from `software.amazon.awssdk:apache5-client`, which this library has only at runtime. If
  your code uses it, declare that dependency yourself.
- A TLS problem that only shows up on the first call (for example `PKIX path building failed`) is swallowed by the AWS
  Labs lock client, so the bundle can only report the generic "Didn't acquire lock" warning. The real cause is in the
  `com.amazonaws.services.dynamodbv2.AmazonDynamoDBLockClient` logger, so check it the first time you run against a new
  environment.

### Waiting and `maxWait`

After a multiservice deployment, the last service on a host waits for all the others, so the default `maxWait` is
5 minutes. `maxWait` is the **total** time to wait, measured from the start of acquiring. While the lock is held by
another owner, this library checks once per second, so waiting services do not flood the table. (The underlying AWS
Labs lock client would add the holder's lease on top of its own wait, would keep retrying network failures for the
whole wait, and does not pause between checks when told not to block, so this library does its own polling.) A holder
that died is only taken over after its lease expires (about 30s), so keep `maxWait` comfortably longer than that.

While waiting, it logs at INFO the first time it finds the lock held (naming the holder and the `maxWait`), and a single
WARN if the lock is still held after the 30s lease, since a wait that long means the holder is slow to start or has died.
A short wait logs nothing above INFO. Because services usually log only WARN and above, the WARN is what shows up there;
the INFO line needs the `org.kiwiproject.dynamodb.startuplock` logger set to INFO.

### Failure behavior and timing

| Situation | Result |
|---|---|
| Lock still held by another owner after `maxWait` | Warning naming the holder; starts without the lock |
| The table does not exist, access to it is denied, or its key schema is wrong (it needs a String partition key named `key` and no sort key) | **ERROR** with the cause, saying this is almost certainly a configuration problem; starts without the lock |
| The `DynamoDbClient` cannot be created (for example no AWS region is configured) | **ERROR**; starts without the lock |
| DynamoDB unreachable, timeouts, throttling, other service errors | Warning with the cause; starts without the lock |
| This machine's IP address cannot be determined, or is a loopback address, and no `lockKey` is set | **ERROR**; starts without the lock |
| The lock is enabled and no `tableName` is configured (after any default), or the owner name is blank | Startup fails with an error: this is a mistake in the application's setup, not a runtime problem |
| Thread interrupted while waiting | Interrupt flag restored and `InterruptedException` propagates, so startup stops (shutdown was requested) |

A missing table, denied access, or a wrong key schema still fails open, because making service startup depend on infrastructure that may
lag behind or be disrupted would turn an advisory lock into a deployment dependency for every service at once. It is logged
at ERROR so it is easy to alert on, since until it is fixed the lock is silently off.

Service failures are not retried until `maxWait`; they are reported as soon as the failing call returns. With the default
client a refused connection or a missing table fails in well under a second, and a connection that hangs (measured with
a non-routable address) fails after about 5 seconds, the per-call timeout. These were measured on one machine only, so
check them in your network, and keep the total per-call timeout at or below the 5s heartbeat period if you supply
your own client.

If the application, or another bundle, throws before the server has started, Dropwizard never stops the lock's
managed objects, so the lock is not released explicitly. The process exits, the heartbeat stops with it, and the lease
expires on its own, so other services on the host may wait up to about 30 seconds.

### Commands other than `server`

`run()` also executes for any custom command that extends Dropwizard's `EnvironmentCommand`, not only `server`. Such a
command would take the lock and exit without releasing it, so other services on the host could wait up to about 30
seconds for the lease to expire. The bundle is meant for the `server` command, so disable the lock for services where
that matters, or avoid running other environment commands on a host while services are starting.

### Using `StartupLock` directly

The bundle is the intended way to use the library, but `StartupLock.acquire(...)` is public. It returns an
`AcquireResult` instead of throwing for expected outcomes, and it never closes the `DynamoDbClient` you pass in:

```java
var result = StartupLock.acquire(dynamoDb, tableName, lockKey, ownerName, Duration.ofMinutes(5));
if (result instanceof AcquireResult.Acquired acquired) {
    try {
        // ... do the work that needs the lock
    } finally {
        acquired.lock().release();   // idempotent, and never throws
    }
} else if (result instanceof AcquireResult.TimedOut timedOut) {
    // still held by timedOut.heldBy() after timedOut.waited()
} else if (result instanceof AcquireResult.Failed failed) {
    // the lock service failed: failed.cause()
}
```

## DynamoDB table and IAM

The table must already exist; the library never creates it. It needs a String partition key named `key` and no sort
key. It can be the same table as `dynamodb-leader-latch`, because the schema is the same and the keys are different:
leader latch keys are chosen by the service, while these start with `kiwi-startup-lock-` unless you set `lockKey`.

The calls this library makes are `GetItem`, `PutItem`, `UpdateItem`, and `DeleteItem`, so those are the permissions
needed. Unlike the leader latch, `dynamodb:Scan` is not used (I checked the lock client's source for the code paths
used here; DynamoDB Local does not enforce IAM, so confirm this in a smoke run against the real table).

`StartupLock` never closes a `DynamoDbClient` it is given. The bundle closes the client that it builds or gets from
its client factory.

## Testing

Tests run against an embedded, in-memory DynamoDB Local, so no Docker is needed. That does not prove IAM, network
access from restricted VPCs, or real-world timing, so do a manual smoke run against the real table before rolling out.
