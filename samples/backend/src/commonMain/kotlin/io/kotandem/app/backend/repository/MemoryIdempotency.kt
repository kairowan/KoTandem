package io.kotandem.app.backend.repository

import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.server.transport.IdempotencyRequest
import io.kotandem.server.transport.IdempotencyStore
import io.kotandem.server.transport.IdempotentResponse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Project Name: KoTandem
 * Class Name: MemoryIdempotency
 * Description: 为无数据库的演示模式在进程内保存成功响应，按身份、过程和键隔离并限制有效期。
 *
 * 所有写入共用一把互斥锁，只保证单个进程。需要跨实例或多实例部署时使用 PostgreSQL 实现。
 */
internal class MemoryIdempotency(
    private val ttlMillis: Long = 24 * 60 * 60 * 1000L,
    private val clock: TimeSource = TimeSource.Monotonic,
) : IdempotencyStore {
    /**
     * Project Name: KoTandem
     * Class Name: Record
     * Description: 保存原始请求、成功响应和过期标记，避免不同请求共用同一个键。
     */
    private class Record(val request: String, val response: String, val expiresAt: TimeMark)

    private val mutex = Mutex()
    private val records = mutableMapOf<String, Record>()

    init {
        require(ttlMillis > 0) { "Invalid idempotency ttl" }
    }

    override suspend fun execute(
        request: IdempotencyRequest,
        body: String,
        call: suspend () -> String,
    ): IdempotentResponse = mutex.withLock {
        records.entries.removeAll { it.value.expiresAt.hasPassedNow() }
        val tenant = request.tenant.orEmpty()
        val scope = "${tenant.length}:$tenant${request.procedure.length}:${request.procedure}" +
            "${request.principal.length}:${request.principal}${request.key}"
        val existing = records[scope]
        if (existing != null) {
            if (existing.request != body) throw RpcFailure(RpcError.CONFLICT)
            return@withLock IdempotentResponse(existing.response, true)
        }
        val response = call()
        records[scope] = Record(body, response, clock.markNow() + ttlMillis.milliseconds)
        IdempotentResponse(response, false)
    }
}
