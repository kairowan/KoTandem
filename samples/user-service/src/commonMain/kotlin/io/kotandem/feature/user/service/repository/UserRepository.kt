package io.kotandem.feature.user.service.repository

import io.kotandem.feature.user.contract.dto.UserDto
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 为服务提供资料查询与原子改名操作，记录不存在时返回 null。 */
interface UserRepository {
    /** 读取指定用户的当前公开快照。 */
    suspend fun find(id: String): UserDto?

    /** 无游标或历史不足时返回快照，已追平时返回 null。 */
    suspend fun next(id: String, after: Long?): Change<UserDto>?

    /** 在同一临界区内改名并取得更新结果。 */
    suspend fun rename(id: String, username: String, expectedVersion: Long? = null): UserDto?
}

/** 必须在持有写锁期间比较预期版本。旧客户端省略版本时沿用原行为。 */
fun checkProfileVersion(expected: Long?, current: Long) {
    if (expected != null && expected != current) throw RpcFailure(RpcError.CONFLICT)
}

/** 在应用生命周期内保存用户快照，以互斥锁隔离并发读写。 */
class InMemoryUsers(initial: List<UserDto>) : UserRepository {
    private val users = initial.associate { it.id to ArrayDeque(listOf(Change(0L, it))) }
    private val mutex = Mutex()

    init {
        require(users.size == initial.size) { "Duplicate user ID" }
    }

    override suspend fun find(id: String): UserDto? = mutex.withLock { users[id]?.last()?.value }

    override suspend fun next(id: String, after: Long?): Change<UserDto>? = mutex.withLock {
        val history = users[id] ?: return@withLock null
        val latest = history.last()
        if (after == latest.revision) return@withLock null
        if (after != null && after < latest.revision) {
            history.firstOrNull { it.revision == after + 1 }?.let { return@withLock it }
        }
        latest.copy(snapshot = true)
    }

    override suspend fun rename(id: String, username: String, expectedVersion: Long?): UserDto? = mutex.withLock {
        val history = users[id] ?: return@withLock null
        val current = history.last()
        checkProfileVersion(expectedVersion, current.revision)
        val updated = current.value.copy(username = username)
        history.addLast(Change(current.revision + 1, updated))
        if (history.size > 128) history.removeFirst()
        updated
    }
}
