package io.kotandem.feature.user.contract.api

import io.kotandem.contract.codec.RpcMethod
import io.kotandem.contract.codec.Idempotent
import io.kotandem.contract.codec.ReadOnly
import io.kotandem.contract.validation.Length
import io.kotandem.contract.validation.NotBlank
import io.kotandem.feature.user.contract.dto.UserDto
import io.kotandem.feature.user.contract.request.UpdateUserRequest

/**
 * Project Name: KoTandem
 * Class Name: UserApi
 * Description: 约束用户资料的远程代理和服务实现，身份仅由服务端解析。
 */
interface UserApi {
    /** 仅允许读取自身资料，未授权时拒绝。 */
    @RpcMethod("v1.user.get")
    @ReadOnly
    suspend fun getUser(
        @NotBlank
        @Length(min = 1, max = 64)
        id: String,
    ): UserDto

    /** 更新自身用户名，返回服务端确认的公开资料。 */
    @RpcMethod("v1.user.update")
    @Idempotent
    suspend fun updateUser(
        @NotBlank
        @Length(min = 1, max = 64)
        id: String,
        request: UpdateUserRequest,
    ): UserDto
}
