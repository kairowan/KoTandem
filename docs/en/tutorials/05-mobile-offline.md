# Tutorial 05: Mobile Offline-First, Batched Room Queue & Auto-Refreshing Sessions

Mobile networks are inherently unreliable: subway dropouts, flaky Wi-Fi, OS process kills, and account switching happen every day. `kotandem-offline` and `kotandem-offline-room` package offline caching, ordered idempotent write queues, secure token rotation, and crash recovery into reusable KMP building blocks.

## 1. Offline-First Reads: `OfflineRepository` & 5 Fetch Policies

Wrap network calls in your shared KMP `client` layer with `OfflineRepository`:

```kotlin
val product = cache.read(
    account = currentAccount,
    key = "product:$id",
    policy = FetchPolicy.NETWORK_FIRST,
) {
    remoteProductApi.getProduct(id)
}
```

Every cache entry is strictly isolated by `account` namespace and supports 5 policies:

- `NETWORK_FIRST`: tries the server first and falls back to non-expired cache **only on transport/timeout errors** (never silently masks `401`/`403` auth errors).
- `CACHE_AND_NETWORK`: via `observe()`, renders cached data immediately while concurrently fetching fresh state and deduplicating identical emissions.
- `CACHE_FIRST` / `CACHE_ONLY` / `NETWORK_ONLY`: covers instant cold launch, strict offline views, and forced fresh reads.

## 2. Offline Writes, Idempotency & Conflict Handling: `OfflineWriteQueue`

When a user edits data offline, persist the mutation intent with an idempotency key and replay in strict FIFO order once connectivity returns:

```kotlin
// 1. Enqueue while offline (deduplicates identical operation + idempotencyKey)
queue.enqueue(
    account = account,
    operation = "v1.user.update.versioned",
    payload = "Han",
    idempotencyKey = RequestIds.next(),
    expectedVersion = currentRevision,
)

// 2. Replay strictly in order once online; stops immediately on head failure to preserve causality
queue.flushInOrder(account) { mutation ->
    try {
        remoteUserApi.update(mutation.payload, mutation.idempotencyKey, mutation.expectedVersion!!)
        MutationResult.Applied
    } catch (error: RpcFailure) {
        when (error.error) {
            RpcError.CONFLICT -> MutationResult.Conflict
            RpcError.INVALID_REQUEST, RpcError.FORBIDDEN -> MutationResult.Rejected
            else -> MutationResult.Retryable
        }
    }
}
```

- **Batched Room performance**: `LocalStore` and `RoomLocalStore` provide batched `getAllStrings` / `putStrings` / `deleteAll` operations (auto-chunked at 500 keys to respect SQLite bind limits), so reading a large `OfflineWriteQueue` takes **1 SQL query** instead of N+1 calls.
- **No silent overwrites**: when concurrent edits trigger `CONFLICT`, the mutation remains paused at the head of the queue until the user explicitly chooses `reapply` (rebinding the latest revision + new idempotency key) or `discard`.

## 3. Secure Refresh Token Storage & Single-Flight Rotation

Short-lived access tokens (14 minutes) expire after hours offline. Enable `allowRefresh = true` on `RememberedAccess` (enabled by default in `AndroidProfiles`):

```kotlin title="RememberedAccess.kt · Single-Flight Refresh Token Rotation"
val access = RememberedAccess(
    store = AndroidCredentialStore(context, "io.kotandem.app"), // @tip: Encrypted via Android Keystore hardware/OS keys, kept strictly separate from Room
    endpoint = endpoint,
    login = username,
    file = context.getDatabasePath("kotandem-profiles.db").absolutePath,
    allowRefresh = true, // @tip: Persists refresh token securely and merges concurrent expirations into one single-flight rotation
)
```

- **Credential isolation**: refresh tokens stay exclusively in platform secure storage (Android Keystore / Apple Keychain / Linux Secret Service) — never in Room or plaintext JSON.
- **Single-flight coalescing**: when multiple concurrent requests hit expiration or `401 UNAUTHENTICATED`, only one coroutine invokes `v1.auth.refresh` and rotates `(access, refresh)`; peers await and reuse the fresh token, preventing server replay detection from revoking the session.
- **Offline safety**: transient network errors during refresh preserve the refresh token; local sessions are cleared only when the server explicitly rejects/revokes the token.

## 4. Android Room + WorkManager Crash Recovery & Foreground Yield

[AndroidProfiles](../../../samples/android-client/src/main/kotlin/io/kotandem/app/android/repository/AndroidProfiles.kt) and [ProfileSyncWorker](../../../samples/android-client/src/main/kotlin/io/kotandem/app/android/repository/ProfileSyncWorker.kt) harden all four mobile interruption windows:

:::tabs
=== Android (Room + WorkManager)
```kotlin title="AndroidProfiles.kt · Crash Recovery & Background Sync"
// 1. Reconcile pending Room mutations with active WorkManager jobs on cold start / resume
profiles.recoverBackgroundSync() // @tip: Re-schedules automatically if the process died before WorkManager registered; reuses existing active job otherwise

// 2. Persist to Room and schedule connected background sync
profiles.enqueueAndSchedule("NewName") // @tip: Rolls back the job descriptor automatically if WorkManager scheduling throws, leaving zero orphaned state

// 3. Cleanly wipe local data on logout or account switch
profiles.clearLocalAccountData() // @tip: Atomically clears cache, cursors, queue, and credentials for this account without touching other accounts on the device
```
=== iOS (SwiftUI + XCFramework)
```swift title="ios/Sources/GreetingViewModel.swift"
import MyShopClient // @tip: Directly imports the static XCFramework exported by `./build.sh xcframework`

@MainActor
final class GreetingViewModel: ObservableObject {
    @Published var status: String = "Ready"
    private let client = GreetingClient(baseUrl: "http://127.0.0.1:8080", tokenProvider: { nil })

    func load() async {
        status = (try? await client.hello(name: "iOS")) ?? "Offline" // @tip: Kotlin suspend functions bridge directly to native Swift async/await
    }
}
```
:::

When the foreground UI holds an active subscription lock for an extended time, the background Worker waits briefly and yields cleanly **without consuming its retry budget**, resuming automatically once the foreground releases ownership.

## 5. Integrating with iOS SwiftUI

Export the static `<App>Client.xcframework` with `./build.sh xcframework`, drag it into Xcode, and call the shared KMP client via native Swift `async/await` (see the generated `ios/README.md` for step-by-step Xcode setup).

---

← Previous: [Tutorial 04: Realtime Subscriptions & Multi-Instance Sync](04-realtime-sync.md) · **Next Chapter**: [Tutorial 06: Observability, Hot Reload & Zero-JVM Native Deployment](06-production-ops.md) →
