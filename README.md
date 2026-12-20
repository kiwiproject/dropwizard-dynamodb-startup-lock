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
> does not guarantee they cannot happen. It must never be the reason a service cannot start.

## How it works

- By default the lock key is `kiwi-startup-lock-<ip address>` (from `InetAddress.getLocalHost()`, as in the ZooKeeper lock this
  replaces), so all services on a host compete for the same lock. You can set
  `lockKey` to override it (for example to isolate functional tests in a real AWS environment); it is then used
  verbatim, so keep it per host and not per service if it is meant to prevent port collisions.
  `StartupLockConfiguration.lockKeyForHost(host)` builds a key that follows the default `kiwi-startup-lock-<ip address>`
  convention.
- The owner name (you provide it; use service name, version, and port) is stored in the lock row so you can see who
  holds the lock.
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
@Valid
@NotNull
private StartupLockConfiguration startupLock;   // plus getter/setter
```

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
            config -> "my-service-1.2.3-" + config.getPort()));   // owner name: service, version, port
}
```

Services that do not need the lock, such as those with static ports, turn it off in their configuration. The bundle
is added in `initialize()`, before the configuration is available, so this is the way to opt out. No table is needed,
no client is built, and DynamoDB is never contacted:

```yaml
startupLock:
  enabled: false
```

The bundle builds its own `DynamoDbClient` (default region and credentials) and closes it after releasing the lock.
To customize the client, pass a factory as a third argument; the bundle still closes what the factory returns.

### Waiting and `maxWait`

After a multi-service deploy, the last service on a host waits for all the others, so the default `maxWait` is
5 minutes. `maxWait` is the **total** time to wait, measured from the start of acquiring. (The underlying AWS Labs lock
client would add the holder's lease on top of its own wait, and would keep retrying network failures for the whole
wait, so this library does its own polling.) A holder that died is only taken over after its lease expires (about 30s),
so keep `maxWait` comfortably longer than that.

### Failure behavior and timing

| Situation | Result |
|---|---|
| Lock still held by another owner after `maxWait` | Warning naming the holder; starts without the lock |
| DynamoDB unreachable, table missing, access denied | Warning with the cause; starts without the lock |
| Thread interrupted while waiting | Interrupt flag restored and `InterruptedException` propagates (shutdown was requested) |

Failures are not retried for `maxWait`; they are reported straight away. The default client allows 2 seconds per
attempt and 5 seconds in total per call, so an unreachable DynamoDB delays startup by a few seconds. These values are
unmeasured, so adjust them if you supply your own client (keep the total at or below the 5s heartbeat period).

## DynamoDB table and IAM

The table must already exist; the library never creates it. It needs a String partition key named `key` and no sort
key. It can be the same table as `dynamodb-leader-latch`, since the keys do not overlap.

Required permissions are `dynamodb:GetItem`, `dynamodb:PutItem`, `dynamodb:UpdateItem`, and `dynamodb:DeleteItem`.
Unlike the leader latch, `dynamodb:Scan` is not used.

The library never closes a `DynamoDbClient` it did not create.

## Testing

Tests run against an embedded, in-memory DynamoDB Local, so no Docker is needed. That does not prove IAM, network
access from restricted VPCs, or real-world timing, so do a manual smoke run against the real table before rolling out.
