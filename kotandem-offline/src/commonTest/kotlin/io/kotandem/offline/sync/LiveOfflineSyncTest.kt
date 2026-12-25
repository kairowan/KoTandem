package io.kotandem.offline.sync

import io.kotandem.offline.cache.OfflineRepository
import io.kotandem.offline.store.InMemoryLocalStore
import io.kotandem.sync.subscription.Change
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable

/**
 * Project Name: KoTandem
 * Class Name: LiveOfflineSyncTest
 * Description: 验证 offlineJsonCodec、OfflineSync.bindStream 与 OfflineRepository.observeLive 的首屏缓存加实时增量同步闭环。
 */
class LiveOfflineSyncTest {
    /**
     * Project Name: KoTandem
     * Class Name: OrderSnapshot
     * Description: 模拟订单同步状态 DTO。
     */
    @Serializable
    private data class OrderSnapshot(val id: String, val status: String)

    @Test
    fun emitsCachedValueImmediatelyThenAppliesLiveStreamAndSkipsStaleRevisions() = runTest {
        val store = InMemoryLocalStore()
        val repo = OfflineRepository(store, offlineJsonCodec<OrderSnapshot>())
        val cursors = OfflineCursorStore(store)

        // 先写入本地缓存与旧游标 2。
        repo.writeThrough("acct-1", "order:42", OrderSnapshot("42", "created"), version = 2L)
        cursors.save("acct-1", "orders.watch", 2L)

        // 实时流先后送来重复的旧版本 2（应忽略）、增量 3（paid）与增量 4（shipped）。
        val stream = flowOf(
            Change(2L, OrderSnapshot("42", "stale"), snapshot = false),
            Change(3L, OrderSnapshot("42", "paid"), snapshot = false),
            Change(4L, OrderSnapshot("42", "shipped"), snapshot = false),
        )
        val emitted = repo.observeLive(
            account = "acct-1",
            key = "order:42",
            subscription = "orders.watch",
            cursors = cursors,
            stream = stream,
        ).toList()

        assertEquals(
            listOf(
                OrderSnapshot("42", "created"),
                OrderSnapshot("42", "paid"),
                OrderSnapshot("42", "shipped"),
            ),
            emitted,
        )
        assertEquals(4L, cursors.load("acct-1", "orders.watch"))
    }
}
