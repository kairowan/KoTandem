package @pkg@.client.sdk

import @pkg@.client.proxy.Remote@Name@Api
import @pkg@.contract.dto.@Name@Dto
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.contract.validation.validate

/**
 * Project Name: KoTandem
 * Class Name: @Name@Client
 * Description: 为 KMP 多端应用提供 @name@ 功能的共享网络调用门面。
 */
class @Name@Client(
    baseUrl: String,
    tokenProvider: suspend () -> String?,
) : AutoCloseable {
    private val transport = KoTandemClient(baseUrl) { tokenProvider() }
    private val api = Remote@Name@Api(transport)

    /** 按编号读取 @name@ 资料。 */
    suspend fun get@Name@(id: String): @Name@Dto = api.get@Name@(id).also { validateResponse(id, it) }

    private fun validateResponse(id: String, value: @Name@Dto) {
        if (value.id != id || value.validate().isNotEmpty()) throw RpcFailure(RpcError.UNKNOWN)
    }

    /** 释放底层 HTTP 客户端资源。 */
    override fun close() {
        transport.close()
    }
}
