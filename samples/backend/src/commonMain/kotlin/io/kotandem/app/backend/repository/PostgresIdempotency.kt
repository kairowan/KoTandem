package io.kotandem.app.backend.repository

import io.kotandem.app.backend.query.findIdempotency
import io.kotandem.app.backend.query.lockReplay
import io.kotandem.app.backend.query.purgeAndLockIdempotency
import io.kotandem.app.backend.query.renameAndSave
import io.kotandem.app.backend.query.saveIdempotency
import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.SqlSession
import io.kotandem.feature.user.contract.dto.UserDto
import io.kotandem.server.transport.IdempotencyRequest
import io.kotandem.server.transport.IdempotencyStore
import io.kotandem.server.transport.IdempotentResponse
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** 将幂等记录与业务写入放在同一 PostgreSQL 事务中，并让并发重复调用等待首个结果。 */
internal class PostgresIdempotency(
    private val database: Database,
    private val writes: ProfileWriteAdmission?,
    private val combinedLookup: Boolean,
    private val combineRename: Boolean = false,
    private val ttlMillis: Long = 24 * 60 * 60 * 1000L,
) : IdempotencyStore {
    init {
        require(ttlMillis > 0) { "Invalid idempotency ttl" }
    }

    override suspend fun execute(
        request: IdempotencyRequest,
        body: String,
        call: suspend () -> String,
    ): IdempotentResponse {
        if (writes != null && (request.procedure == "v1.user.update" || request.procedure == "v1.user.update.versioned")) {
            return writes.execute(request.principal) { transact(request, body, call) }
        }
        return transact(request, body, call)
    }

    private suspend fun transact(
        request: IdempotencyRequest,
        body: String,
        call: suspend () -> String,
    ): IdempotentResponse {
        if (combineRename && combinedLookup && request.procedure == "v1.user.update") {
            // 在借用连接前安装上下文，保持事务内 Job 和保存点的所有权校验。
            val rename = ProfileRename(request, body, ttlMillis)
            return withContext(rename) { executeLocked(request, body, call, rename) }
        }
        return executeLocked(request, body, call, null)
    }

    private suspend fun executeLocked(
        request: IdempotencyRequest,
        body: String,
        call: suspend () -> String,
        rename: ProfileRename?,
    ): IdempotentResponse = database.transaction(isolation = Isolation.READ_COMMITTED) {
        val tenant = request.tenant.orEmpty()
        val scope = "${tenant.length}:$tenant${request.procedure.length}:${request.procedure}" +
            "${request.principal.length}:${request.principal}${request.key}"
        fun replay(original: String, response: String): IdempotentResponse {
            if (original != body) throw RpcFailure(RpcError.CONFLICT)
            return IdempotentResponse(response, true)
        }
        if (combinedLookup) {
            val row = lockReplay(scope, request.procedure, request.principal, request.key, tenant)
            if (row != null && !row.expired) return@transaction replay(row.requestBody, row.responseBody)
        } else {
            purgeAndLockIdempotency(scope)
            // 等待者必须在加锁后用独立语句取得先到者提交的快照。
            val row = findIdempotency(request.procedure, request.principal, request.key, tenant)
            if (row != null && !row.expired) return@transaction replay(row.requestBody, row.responseBody)
        }
        val response = if (rename == null) call() else rename.dispatch(this, call)
        // 头像、触发器改写或响应编码有差异时，以实际 RPC 响应为准，在提交前补写。
        if (rename?.savedResponse != response) {
            saveIdempotency(request.procedure, request.principal, request.key, body, response, ttlMillis, tenant)
        }
        IdempotentResponse(response, false)
    }
}

/** 仅在已锁定幂等键的当前会话中，允许本人普通改名时合并一次结果写入。 */
internal class ProfileRename(
    private val request: IdempotencyRequest,
    private val body: String,
    private val ttlMillis: Long,
) : AbstractCoroutineContextElement(Key) {
    /**
     * Project Name: KoTandem
     * Class Name: Key
     * Description: 定位当前请求的改名事务。
     */
    companion object Key : CoroutineContext.Key<ProfileRename>

    private var session: SqlSession? = null
    var savedResponse: String? = null
        private set

    suspend fun dispatch(current: SqlSession, call: suspend () -> String): String {
        session = current
        return try {
            call()
        } finally {
            session = null
        }
    }

    fun matches(current: SqlSession, id: String): Boolean = current === session && id == request.principal

    suspend fun rename(username: String): UserDto? {
        val current = checkNotNull(session)
        session = null
        val expected = responseJson.encodeToString(UserDto.serializer(), UserDto(request.principal, username))
        val row = current.renameAndSave(
            username, request.principal, request.procedure, request.key, body, expected, ttlMillis, request.tenant.orEmpty(),
        ) ?: return null
        if (row.saved) savedResponse = expected
        return UserDto(row.id, row.username, row.avatar)
    }
}
