package @pkg@.server.service

import @pkg@.contract.api.GreetingApi
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure

internal fun greetingPrefix(): String = "Hello"

/**
 * Project Name: KoTandem
 * Class Name: GreetingService
 * Description: 校验名字并使用装配时注入的前缀生成问候语。
 */
internal class GreetingService(private val prefix: String) : GreetingApi {
    override suspend fun hello(name: String): String {
        if (name.isBlank() || name.length > 80 || name.any(Char::isISOControl)) throw RpcFailure(RpcError.INVALID_REQUEST)
        return "$prefix, $name!"
    }
}
