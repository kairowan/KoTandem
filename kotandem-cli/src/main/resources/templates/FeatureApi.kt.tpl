package @pkg@.contract.api

import @pkg@.contract.dto.@Name@Dto
import io.kotandem.contract.codec.ReadOnly
import io.kotandem.contract.codec.RpcMethod
import io.kotandem.contract.validation.Length
import io.kotandem.contract.validation.NoControlCharacters
import io.kotandem.contract.validation.NotBlank

/**
 * Project Name: KoTandem
 * Class Name: @Name@Api
 * Description: 定义 @name@ 功能的共享调用契约，业务规则和授权由服务端实现。
 */
interface @Name@Api {
    /** 按编号读取公开资料，拒绝空白、过长或带控制字符的编号。 */
    @RpcMethod("v1.@name@.get")
    @ReadOnly
    suspend fun get@Name@(
        @NotBlank
        @Length(max = 64)
        @NoControlCharacters
        id: String,
    ): @Name@Dto
}
