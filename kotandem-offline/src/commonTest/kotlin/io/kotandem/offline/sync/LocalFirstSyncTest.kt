package io.kotandem.offline.sync

import io.kotandem.offline.cache.FetchPolicy
import io.kotandem.offline.cache.OfflineRepository
import io.kotandem.offline.queue.MutationResult
import io.kotandem.offline.queue.OfflineWriteQueue
import io.kotandem.offline.store.InMemoryLocalStore
import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** 离线并发编辑测试使用的用户资料模型。 */
@Serializable
internal data class SyncProfile(
    val username: String,
    val bio: String,
    val avatar: String? = null,
)

/**
 * Project Name: KoTandem
 * Class Name: LocalFirstSyncTest
 * Description: 验证 SyncHealthMonitor 状态流转与 AutoConflictResolver 的三路自动合并、人工冲突 Diff 及策略收敛闭环。
 */
class LocalFirstSyncTest {
    @Test
    fun syncHealthMonitorTracksQueueCountsConnectionAndLiveRevisions() = runTest {
        val store = InMemoryLocalStore()
        val queue = OfflineWriteQueue(store)
        val repo = OfflineRepository(store, offlineJsonCodec<SyncProfile>())
        val cursors = OfflineCursorStore(store)
        var now = 5_000L
        val monitor = SyncHealthMonitor(account = "alice", queue = queue, clock = { now })

        assertEquals(SyncConnectionState.OFFLINE, monitor.health.value.connection)
        assertFalse(monitor.health.value.hasPendingWork)

        queue.enqueue("alice", "profile.update", """{"username":"Alice2","bio":"hi"}""", "k-1", expectedVersion = 1L)
        monitor.refreshFromQueue()
        assertEquals(1, monitor.health.value.pendingCount)
        assertTrue(monitor.health.value.hasPendingWork)

        // 结合 observeLiveWithHealth：首屏零延迟发射缓存，随后应用增量流并更新游标与连接态。
        repo.writeThrough("alice", "profile:alice", SyncProfile("Alice0", "init"))
        val emitted = monitor.observeLiveWithHealth(
            repository = repo,
            key = "profile:alice",
            subscription = "v1.profile.observe:alice",
            cursors = cursors,
            stream = flowOf(
                Change(revision = 2L, value = SyncProfile("Alice1", "synced"), snapshot = true),
                Change(revision = 3L, value = SyncProfile("Alice2", "synced2"), snapshot = false),
            ),
        ).toList()
        assertEquals(listOf("Alice0", "Alice1", "Alice2"), emitted.map { it.username })
        assertEquals(3L, monitor.health.value.lastSyncedRevision)
        assertEquals(5_000L, monitor.health.value.lastSyncedAtMillis)
        assertEquals(3L, cursors.load("alice", "v1.profile.observe:alice"))
    }

    @Test
    fun autoConflictResolverMergesDisjointFieldsAutomaticallyAndSurfacesTrueFieldConflicts() = runTest {
        val store = InMemoryLocalStore()
        val queue = OfflineWriteQueue(store)
        val codec = offlineJsonCodec<SyncProfile>()
        val repo = OfflineRepository(store, codec)
        val resolver = AutoConflictResolver(queue)

        val base = SyncProfile(username = "Ada", bio = "Engineer", avatar = "v1.png")
        val localEdit = base.copy(bio = "Native Engineer") // 本地只改 bio
        val serverLatest = base.copy(username = "Ada Lovelace", avatar = "v2.png") // 服务端改了 username & avatar

        val m1 = queue.enqueue("alice", "profile.update", codec.encode(localEdit), "idem-1", expectedVersion = 1L)
        queue.flush("alice") { MutationResult.Conflict }
        assertEquals(1, queue.conflicts("alice").size)

        var submittedVersion: Long? = null
        var submittedProfile: SyncProfile? = null
        val autoResult = resolver.resolve(
            account = "alice",
            mutationId = m1.id,
            cacheKey = "profile:alice",
            repository = repo,
            policy = ConflictPolicy.THREE_WAY_MERGE,
            fetchServer = { VersionedSnapshot(serverLatest, version = 2L) },
            loadBase = { base },
            decodeLocal = codec::decode,
            merge = { b, l, s ->
                SyncProfile(
                    username = field("username", b.username, l.username, s.username),
                    bio = field("bio", b.bio, l.bio, s.bio),
                    avatar = field("avatar", b.avatar, l.avatar, s.avatar),
                )
            },
            encodePayload = codec::encode,
            submitMerged = { merged, expectedVersion, _ ->
                submittedVersion = expectedVersion
                submittedProfile = merged
                VersionedSnapshot(merged, version = expectedVersion + 1L)
            },
        )
        val resolved = assertIs<AutoConflictOutcome.AutoResolved<SyncProfile>>(autoResult)
        assertEquals(2L, submittedVersion)
        assertEquals(SyncProfile("Ada Lovelace", "Native Engineer", "v2.png"), submittedProfile)
        assertEquals(3L, resolved.serverVersion)
        assertTrue(queue.conflicts("alice").isEmpty())
        assertEquals(
            SyncProfile("Ada Lovelace", "Native Engineer", "v2.png"),
            repo.observe("alice", "profile:alice", FetchPolicy.CACHE_ONLY) { null }.first(),
        )

        // 当两端同时修改同一字段 username 时，应精确输出 FieldConflict 交由人工解决。
        val conflictingLocal = base.copy(username = "Ada Local")
        val m2 = queue.enqueue("alice", "profile.update", codec.encode(conflictingLocal), "idem-2", expectedVersion = 1L)
        queue.flush("alice") { MutationResult.Conflict }

        val manualResult = resolver.resolve(
            account = "alice",
            mutationId = m2.id,
            cacheKey = "profile:alice",
            repository = repo,
            policy = ConflictPolicy.THREE_WAY_MERGE,
            fetchServer = { VersionedSnapshot(serverLatest, version = 2L) },
            loadBase = { base },
            decodeLocal = codec::decode,
            merge = { b, l, s ->
                SyncProfile(
                    username = field("username", b.username, l.username, s.username),
                    bio = field("bio", b.bio, l.bio, s.bio),
                    avatar = field("avatar", b.avatar, l.avatar, s.avatar),
                )
            },
            encodePayload = codec::encode,
            submitMerged = { _, _, _ -> error("Should not auto-submit when manual conflicts exist") },
        )
        val needsManual = assertIs<AutoConflictOutcome.NeedsManualResolution<SyncProfile>>(manualResult)
        assertEquals(1, needsManual.conflicts.size)
        assertEquals("username", needsManual.conflicts.single().field)
        assertEquals("Ada Local", needsManual.conflicts.single().local)
        assertEquals("Ada Lovelace", needsManual.conflicts.single().server)

        // 选择 SERVER_WINS 策略时直接写穿服务端最新值并清除冲突。
        val serverWins = resolver.resolve(
            account = "alice",
            mutationId = m2.id,
            cacheKey = "profile:alice",
            repository = repo,
            policy = ConflictPolicy.SERVER_WINS,
            fetchServer = { VersionedSnapshot(serverLatest, version = 2L) },
            loadBase = { base },
            decodeLocal = codec::decode,
            merge = { _, _, s -> s },
            encodePayload = codec::encode,
            submitMerged = { _, _, _ -> error("Unused") },
        )
        assertIs<AutoConflictOutcome.AutoResolved<SyncProfile>>(serverWins)
        assertTrue(queue.conflicts("alice").isEmpty())
    }
}
