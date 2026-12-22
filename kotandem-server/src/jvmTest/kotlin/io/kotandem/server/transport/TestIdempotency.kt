package io.kotandem.server.transport

import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 创建按身份、过程和键保存成功响应的进程内幂等存储，用于协议回归测试。 */
internal fun testIdempotencyStore(): IdempotencyStore {
    val lock = Mutex()
    val records = mutableMapOf<String, Pair<String, String>>()
    return object : IdempotencyStore {
        override suspend fun execute(
            request: IdempotencyRequest,
            body: String,
            call: suspend () -> String,
        ): IdempotentResponse = lock.withLock {
            val scope = "${request.procedure.length}:${request.procedure}" +
                "${request.principal.length}:${request.principal}" +
                "${request.tenant.orEmpty().length}:${request.tenant.orEmpty()}${request.key}"
            val saved = records[scope]
            if (saved != null) {
                if (saved.first != body) throw RpcFailure(RpcError.CONFLICT)
                IdempotentResponse(saved.second, true)
            } else {
                val response = call()
                records[scope] = body to response
                IdempotentResponse(response, false)
            }
        }
    }
}
