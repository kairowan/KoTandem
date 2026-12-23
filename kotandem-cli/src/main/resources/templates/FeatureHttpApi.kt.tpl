package @pkg@.contract.api

import @pkg@.contract.dto.@Name@Dto
import io.kotandem.contract.codec.ReadOnly
import io.kotandem.contract.route.Get
import io.kotandem.contract.route.Group
import io.kotandem.contract.route.Path

/**
 * Project Name: KoTandem
 * Class Name: @Name@Api
 * Description: 定义 @name@ 功能的共享 HTTP 调用契约，业务规则和授权由服务端实现。
 */
@Group("/@name@s")
interface @Name@Api {
    /** 按编号读取公开资料；当前生成的服务端实现仅提供可直接编译的演示桩。 */
    @Get("/{id}")
    @ReadOnly
    suspend fun get@Name@(@Path("id") id: String): @Name@Dto
}
