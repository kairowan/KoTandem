package io.kotandem.offline.sync

import io.kotandem.contract.error.BusinessFailure
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.offline.cache.FetchPolicy
import io.kotandem.offline.cache.OfflineRepository
import io.kotandem.offline.cache.StringOfflineCodec
import io.kotandem.offline.queue.MutationResult
import io.kotandem.offline.queue.OfflineWriteQueue
import io.kotandem.offline.store.InMemoryLocalStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: OfflineMutationRunnerTest
 * Description: 验证 OfflineMutationRunner 的乐观写入即时提交、弱网入队重放、业务拒绝自动回滚与错误分类。
 */
class OfflineMutationRunnerTest {
    @Test
    fun appliesQueuesReplaysAndRollsBackOptimisticMutations() = runTest {
        val store = InMemoryLocalStore()
        val repo = OfflineRepository(store, StringOfflineCodec)
        val queue = OfflineWriteQueue(store)
        val runner = OfflineMutationRunner(queue)

        // 1. 正常提交：乐观值立刻可见，服务端权威值写穿缓存且队列为空。
        val applied = runner.executeOptimistic(
            account = "acct-1",
            key = "order:1",
            repository = repo,
            optimisticValue = "optimistic-v1",
            operation = "order.save",
            payload = "v1",
            idempotencyKey = "idem-1",
        ) { "server-v1" }
        assertEquals(OptimisticSubmitOutcome.Applied("server-v1"), applied)
        assertEquals("server-v1", repo.read("acct-1", "order:1", FetchPolicy.CACHE_ONLY) { null })
        assertTrue(queue.all("acct-1").isEmpty())

        // 2. 临时不可用：保留乐观展示并将写意图持久化入队，联网重放后自动清空队列。
        val queued = runner.executeOptimistic(
            account = "acct-1",
            key = "order:1",
            repository = repo,
            optimisticValue = "optimistic-v2",
            operation = "order.save",
            payload = "v2",
            idempotencyKey = "idem-2",
        ) {
            throw RpcFailure(RpcError.UNAVAILABLE)
        }
        assertIs<OptimisticSubmitOutcome.Queued>(queued)
        assertEquals("optimistic-v2", repo.read("acct-1", "order:1", FetchPolicy.CACHE_ONLY) { null })
        assertEquals(1, queue.pending("acct-1").size)

        val replayed = mutableListOf<String>()
        val report = runner.replayWith("acct-1") { mutation ->
            replayed.add("${mutation.idempotencyKey}:${mutation.payload}")
        }
        assertEquals(OfflineMutationReport(applied = 1), report)
        assertEquals(listOf("idem-2:v2"), replayed)
        assertTrue(queue.all("acct-1").isEmpty())

        // 3. 业务拒绝：自动回滚乐观缓存至前值且不入队。
        val rejected = runner.executeOptimistic(
            account = "acct-1",
            key = "order:1",
            repository = repo,
            optimisticValue = "bad-v3",
            operation = "order.save",
            payload = "v3",
            idempotencyKey = "idem-3",
        ) {
            throw BusinessFailure("insufficient_balance", status = 409)
        }
        assertIs<OptimisticSubmitOutcome.Rejected>(rejected)
        assertEquals("optimistic-v2", repo.read("acct-1", "order:1", FetchPolicy.CACHE_ONLY) { null })
        assertTrue(queue.all("acct-1").isEmpty())
    }

    @Test
    fun classifiesFrameworkAndBusinessFailuresConsistently() {
        assertEquals(MutationResult.Conflict, classifyMutationFailure(RpcFailure(RpcError.CONFLICT)))
        assertEquals(MutationResult.Retryable, classifyMutationFailure(RpcFailure(RpcError.UNAVAILABLE)))
        assertEquals(MutationResult.Retryable, classifyMutationFailure(RpcFailure(RpcError.RATE_LIMITED)))
        assertEquals(MutationResult.Rejected, classifyMutationFailure(RpcFailure(RpcError.INVALID_REQUEST)))
        assertEquals(MutationResult.Rejected, classifyMutationFailure(BusinessFailure("order_closed")))
    }
}
