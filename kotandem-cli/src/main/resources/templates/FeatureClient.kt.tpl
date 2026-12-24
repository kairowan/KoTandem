package @pkg@.client.sdk

import @pkg@.client.proxy.Remote@Name@Api
import @pkg@.contract.dto.@Name@Dto
import io.kotandem.client.transport.KoTandemClient

/**
 * Project Name: KoTandem
 * Class Name: @Name@Client
 * Description: 为 KMP 多端应用提供 @name@ 功能的共享网络调用门面。
 */
class @Name@Client(
    baseUrl: String,
    tokenProvider: suspend () -> String?,
) {
    private val transport = KoTandemClient(baseUrl) { tokenProvider() }
    private val api = Remote@Name@Api(transport)

    /** 按编号读取 @name@ 资料。 */
    suspend fun get@Name@(id: String): @Name@Dto = api.get@Name@(id)

    /** 释放底层 HTTP 客户端资源。 */
    fun close() {
        transport.close()
    }
}
