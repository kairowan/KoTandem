# Tutorial 04: Realtime Subscriptions (WebSocket / SSE) & Multi-Instance Sync

Modern mobile and collaborative apps need more than request-response — server updates must flow to clients in real time. In KoTandem, realtime streams are **first-class members of the shared contract**: clients consume a plain Kotlin `Flow` without hand-writing WebSocket framing or reconnect state machines.

## 1. Declare a Streaming Method in the Contract

Annotate a `Flow<T>` method with `@StreamMethod`:

```kotlin
package io.kotandem.feature.user.contract.api

import io.kotandem.contract.codec.StreamMethod
import io.kotandem.feature.user.contract.dto.UserDto
import kotlinx.coroutines.flow.Flow

interface UserUpdates {
    @StreamMethod("v1.user.observe")
    fun observeUser(id: String): Flow<UserDto>
}
```

Compile-time codegen automatically exposes two transport endpoints:
- **WebSocket incremental sync**: `GET /sync/v1.user.observe` (cursor resume, per-item ACK backpressure & heartbeats)
- **Server-Sent Events (SSE)**: `GET /events/v1.user.observe` (lightweight browser streaming)

## 2. Collect Like Any Normal Kotlin Flow

Clients reuse the exact same `KoTandemClient` and simply `collect`:

```kotlin
RemoteUserUpdates(connection).observeUser(userId).collect { user ->
    renderProfile(user)
}
```

The underlying sync protocol handles every tricky edge case automatically:

1. **Secure first-frame handshake**: the bearer token is sent in the initial JSON frame — never in URL query parameters (keeping tokens out of proxy and access logs).
2. **Snapshot + ordered deltas**: initial connection emits the current snapshot, followed by ordered changes carrying a monotonic `cursor` revision.
3. **Per-item ACK backpressure**: the client sends `ACK` only after the collector finishes processing the item (such as committing to Room), preventing unbounded memory growth on slow devices.
4. **Heartbeats & cursor resume**: sends heartbeats every ~3s while idle; automatically reconnects with exponential backoff after drops and resumes from the last acknowledged `cursor`.

> [!TIP]
> Open the [Online Debugger → WebSocket / SSE tab](../../../debugger/?lang=en) and connect to `ws://127.0.0.1:8080/sync/v1.user.observe` to inspect the live handshake, snapshot frames, and manual `ACK` flow.

## 3. Partitioned PostgreSQL `LISTEN / NOTIFY` Across Instances

When scaling horizontally across multiple native server instances, Client A may connect to Instance 1 while Client B updates a record on Instance 2. How does Instance 1 wake up immediately with zero busy-polling?

KoTandem combines PostgreSQL native `LISTEN / NOTIFY` with a versioned history table:

1. The write transaction updates the primary row and appends a revision record, firing a lightweight partitioned notification (e.g. `v1:17` — only partition ID and revision, **never usernames or sensitive payloads**).
2. Each server instance holds just **1 dedicated listener connection** and wakes up only the subscriptions belonging to that partition.
3. Even if a notification is missed during a listener reconnect, periodic catch-up reads against the revision table guarantee **eventual consistency with zero lost updates**.

| Applied SQL Scripts | Startup Event | Idle Subscription Behavior |
|---|---|---|
| In-memory / `001` + `003` | `sync.polling` | ~300 ms version-table polling |
| + `004` notify trigger | `sync.listening` | Wakes all active subscriptions on commit |
| + `005` partitioned notify | `sync.listening` | Wakes only subscriptions in the matching partition (64 partitions) |

---

← Previous: [Tutorial 03: Tri-Database Persistence & Redis](03-database-and-cache.md) · **Next Chapter**: [Tutorial 05: Mobile Offline-First, Batched Room Queue & Auto-Refreshing Sessions](05-mobile-offline.md) →
