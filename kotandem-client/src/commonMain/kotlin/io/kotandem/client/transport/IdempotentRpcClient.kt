package io.kotandem.client.transport

import io.kotandem.contract.codec.Procedure
import io.kotandem.rpc.call.RpcClient

/** 与服务端相同：一至 128 个可见 ASCII 字符，不接受空白或控制字符。 */
internal fun isValidIdempotencyKey(value: String): Boolean = value.length in 1..128 && value.all { it in '!'..'~' }

/**
 * Project Name: KoTandem
 * Class Name: IdempotentRpcClient
 * Description: 为指定过程固定幂等键，其他过程保持普通调用，使生成的代理可以对写方法安全重试。
 *
 * 每个逻辑写入创建一个实例，并在所有重试中复用相同键和请求。键的作用域由服务端按
 * 已认证主体、过程和键隔离，24 小时后可再次使用。
 */
class IdempotentRpcClient(
    private val client: KoTandemClient,
    method: Procedure<*, *>,
    private val idempotencyKey: String,
) : RpcClient {
    private val methodName = method.name

    init {
        require(isValidIdempotencyKey(idempotencyKey)) { "Invalid idempotency key" }
    }

    override suspend fun <I, O> call(method: Procedure<I, O>, request: I): O =
        if (method.name == methodName) client.call(method, request, idempotencyKey)
        else client.call(method, request)
}
