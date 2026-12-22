package io.kotandem.feature.user.contract.api

import io.kotandem.contract.codec.RpcMethod
import io.kotandem.contract.validation.Length
import io.kotandem.contract.validation.NotBlank
import io.kotandem.feature.user.contract.dto.UserDto
import kotlinx.coroutines.flow.Flow

/**
 * Project Name: KoTandem
 * Class Name: UserUpdates
 * Description: 订阅自身公开资料，首次返回快照，之后按提交顺序交付变更。
 */
interface UserUpdates {
    /** 冷流，每次收集独立连接。消费后确认，断线按游标续传，超出留存窗口重取快照，取消即断开。 */
    @RpcMethod("v1.user.observe")
    fun observeUser(
        @NotBlank
        @Length(min = 1, max = 64)
        id: String,
    ): Flow<UserDto>
}
