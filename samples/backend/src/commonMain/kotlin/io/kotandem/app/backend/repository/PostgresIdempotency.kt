package io.kotandem.app.backend.repository

import io.kotandem.app.backend.query.findIdempotency
import io.kotandem.app.backend.query.lockIdempotency
import io.kotandem.app.backend.query.purgeIdempotency
import io.kotandem.app.backend.query.saveIdempotency
import io.kotandem.app.backend.query.useReadCommitted
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.data.transaction.Database
import io.kotandem.server.transport.IdempotencyRequest
import io.kotandem.server.transport.IdempotencyStore
import io.kotandem.server.transport.IdempotentResponse

/**
 * Project Name: KoTandem
 * Class Name: PostgresIdempotency
 * Description: 将幂等记录与业务写入放在同一 PostgreSQL 事务中，并让并发重复调用等待首个结果。
 *
 * 需要先应用 006_idempotency.sql。成功响应默认保留 24 小时；过期记录不参与匹配。
 */
internal class PostgresIdempotency(
    private val database: Database,
    private val ttlMillis: Long = 24 * 60 * 60 * 1000L,
) : IdempotencyStore {
    init {
        require(ttlMillis > 0) { "Invalid idempotency ttl" }
    }

    override suspend fun execute(
        request: IdempotencyRequest,
        body: String,
        call: suspend () -> String,
    ): IdempotentResponse = database.transaction {
        useReadCommitted()
        purgeIdempotency()
        // 同一键的并发事务在这里排队，后到者提交后可见先到者保存的响应。
        val tenant = request.tenant.orEmpty()
        lockIdempotency("${tenant.length}:$tenant${request.procedure.length}:${request.procedure}" +
            "${request.principal.length}:${request.principal}${request.key}")
        val existing = findIdempotency(request.procedure, request.principal, request.key, tenant)
        if (existing != null && !existing.expired) {
            if (existing.requestBody != body) throw RpcFailure(RpcError.CONFLICT)
            return@transaction IdempotentResponse(existing.responseBody, true)
        }
        val response = call()
        saveIdempotency(request.procedure, request.principal, request.key, body, response, ttlMillis, tenant)
        IdempotentResponse(response, false)
    }
}
