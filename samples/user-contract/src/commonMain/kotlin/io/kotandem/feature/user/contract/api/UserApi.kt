package io.kotandem.feature.user.contract.api

import io.kotandem.contract.codec.RpcMethod
import io.kotandem.contract.codec.Idempotent
import io.kotandem.contract.codec.ReadOnly
import io.kotandem.contract.validation.Length
import io.kotandem.contract.validation.NotBlank
import io.kotandem.feature.user.contract.dto.ProfileSnapshot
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

    /** 提供离线编辑所需的版本与资料。 */
    @RpcMethod("v1.user.snapshot")
    @ReadOnly
    suspend fun snapshotUser(
        @NotBlank
        @Length(min = 1, max = 64)
        id: String,
    ): ProfileSnapshot

    /** 更新自身用户名，返回服务端确认的公开资料。 */
    @RpcMethod("v1.user.update")
    @Idempotent
    suspend fun updateUser(
        @NotBlank
        @Length(min = 1, max = 64)
        id: String,
        request: UpdateUserRequest,
    ): UserDto

    /** 在服务端持有写锁时校验版本，失败时可用 snapshotUser 重新取得权威快照。 */
    @RpcMethod("v1.user.update.versioned")
    @Idempotent
    suspend fun updateVersioned(
        @NotBlank
        @Length(min = 1, max = 64)
        id: String,
        request: UpdateUserRequest,
        expectedVersion: Long,
    ): UserDto
}
