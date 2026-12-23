package io.kotandem.app.backend.repository

import io.kotandem.app.backend.query.lockProfileMysql
import io.kotandem.app.backend.query.purgeReplay
import io.kotandem.app.backend.query.readReplay
import io.kotandem.app.backend.query.saveReplay
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.data.dialect.MySqlDialect
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.Isolation
import io.kotandem.server.transport.IdempotencyRequest
import io.kotandem.server.transport.IdempotencyStore
import io.kotandem.server.transport.IdempotentResponse

/**
 * Project Name: KoTandem
 * Class Name: ProfileIdempotency
 * Description: 在资料写事务内按租户、过程、用户与请求键保存响应，重试时复用已提交结果。
 */
internal class ProfileIdempotency(private val database: Database) : IdempotencyStore {
    override suspend fun execute(
        request: IdempotencyRequest,
        body: String,
        call: suspend () -> String,
    ): IdempotentResponse = database.transaction(
        isolation = if (database.dialect == MySqlDialect) Isolation.READ_COMMITTED else Isolation.DEFAULT,
    ) {
        // 示例的幂等写入只更新本人资料。SQLite 已持有 IMMEDIATE 写锁。
        if (dialect == MySqlDialect) lockProfileMysql(request.principal)
        val scope = listOf(request.tenant.orEmpty(), request.procedure, request.principal, request.key)
            .joinToString("") { "${it.length}:$it" }
        val now = databaseMillis()
        purgeReplay(now)
        val existing = readReplay(scope, now)
        if (existing != null) {
            if (existing.requestBody != body) throw RpcFailure(RpcError.CONFLICT)
            return@transaction IdempotentResponse(existing.responseBody, true)
        }
        val response = call()
        saveReplay(scope, body, response, now + 86_400_000L)
        IdempotentResponse(response, false)
    }
}
