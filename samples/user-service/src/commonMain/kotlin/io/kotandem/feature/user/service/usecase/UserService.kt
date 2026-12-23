package io.kotandem.feature.user.service.usecase

import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.feature.user.contract.api.UserApi
import io.kotandem.feature.user.contract.dto.ProfileSnapshot
import io.kotandem.feature.user.contract.dto.UserDto
import io.kotandem.feature.user.contract.request.UpdateUserRequest
import io.kotandem.feature.user.service.repository.UserRepository
import io.kotandem.sync.subscription.Change

/**
 * Project Name: KoTandem
 * Class Name: UserService
 * Description: 在每次请求中校验资源归属及写入内容，不把身份缓存到共享仓储。
 */
class UserService(private val subject: String, private val users: UserRepository) : UserApi {
    private fun authorize(id: String) {
        if (id.isBlank() || id.length > 64) throw RpcFailure(RpcError.INVALID_REQUEST)
        if (subject != id) throw RpcFailure(RpcError.FORBIDDEN)
    }

    /** 对每次补发和实时投递重复资源授权，初次订阅不存在的资源时返回未找到。 */
    suspend fun nextUser(id: String, after: Long?): Change<UserDto>? {
        authorize(id)
        val change = users.next(id, after)
        if (change == null && after == null) throw RpcFailure(RpcError.NOT_FOUND)
        return change
    }

    override suspend fun getUser(id: String): UserDto {
        authorize(id)
        return users.find(id) ?: throw RpcFailure(RpcError.NOT_FOUND)
    }

    override suspend fun snapshotUser(id: String): ProfileSnapshot {
        val snapshot = nextUser(id, null) ?: throw RpcFailure(RpcError.NOT_FOUND)
        return ProfileSnapshot(snapshot.value, snapshot.revision)
    }

    override suspend fun updateUser(id: String, request: UpdateUserRequest): UserDto =
        rename(id, request, null)

    override suspend fun updateVersioned(id: String, request: UpdateUserRequest, expectedVersion: Long): UserDto =
        rename(id, request, expectedVersion)

    private suspend fun rename(id: String, request: UpdateUserRequest, expectedVersion: Long?): UserDto {
        authorize(id)
        val username = request.username
        if (username.length !in 1..40 || username != username.trim() || username.any { it.isISOControl() }) {
            throw RpcFailure(RpcError.INVALID_REQUEST)
        }
        if ((expectedVersion ?: 0) < 0) throw RpcFailure(RpcError.INVALID_REQUEST)
        return users.rename(id, username, expectedVersion) ?: throw RpcFailure(RpcError.NOT_FOUND)
    }
}
