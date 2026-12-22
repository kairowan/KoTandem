package @pkg@.contract.api

import io.kotandem.contract.codec.RpcMethod

/**
 * Project Name: KoTandem
 * Class Name: GreetingApi
 * Description: 定义客户端和原生服务端共享的问候接口。
 */
interface GreetingApi {
    /** 为已登录用户生成问候语。 */
    @RpcMethod("v1.greeting.hello")
    suspend fun hello(name: String): String
}
