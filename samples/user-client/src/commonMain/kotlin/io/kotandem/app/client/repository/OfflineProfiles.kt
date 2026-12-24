package io.kotandem.app.client.repository

import io.kotandem.client.transport.ClientFailure
import io.kotandem.client.transport.isTransient
import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.KoTandemException
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.context.RequestIds
import io.kotandem.feature.user.contract.api.observeUserMethod
import io.kotandem.feature.user.contract.api.updateUserMethod
import io.kotandem.feature.user.contract.dto.UserDto
import io.kotandem.feature.user.contract.dto.ProfileSnapshot
import io.kotandem.feature.user.contract.request.UpdateUser
import io.kotandem.feature.user.contract.request.UpdateUserRequest
import io.kotandem.offline.cache.OfflineCodec
import io.kotandem.offline.cache.OfflineRepository
import io.kotandem.offline.queue.MutationResult
import io.kotandem.offline.queue.MutationState
import io.kotandem.offline.queue.OfflineMutation
import io.kotandem.offline.queue.OfflineWriteQueue
import io.kotandem.offline.store.LocalStore
import io.kotandem.offline.store.TransactionalLocalStore
import io.kotandem.offline.sync.OfflineCursorStore
import io.kotandem.offline.sync.OfflineSync
import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlin.time.Clock

private const val PROFILE = "profile"
private const val DAY_MILLIS = 86_400_000L

/**
 * Project Name: KoTandem
 * Class Name: OfflineProfiles
 * Description: 串行执行单个用户的资料查询、离线改名和版本订阅，凭证由调用端管理。
 *
 * 同一个文件只由一个客户端顺序使用。待提交的改名不会覆盖已确认的资料。
 */
class OfflineProfiles internal constructor(
    private val store: LocalStore,
    endpoint: String,
    accounts: Boolean,
    private val subject: String,
    private val fetch: suspend () -> ProfileSnapshot,
    private val rename: suspend (UpdateUserRequest, String, Long) -> UserDto,
    private val subscribe: (Long?) -> Flow<Change<UserDto>>,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val account = "${endpoint.length}:$endpoint:$accounts:$subject"
    private val subscription = observeUserMethod.name
    private val cursors = OfflineCursorStore(store)
    private val queue = OfflineWriteQueue(store, clock)
    private val cache = OfflineRepository(store, object : OfflineCodec<UserDto> {
        override fun encode(value: UserDto): String = responseJson.encodeToString(value)
        override fun decode(encoded: String): UserDto = checked(responseJson.decodeFromString<UserDto>(encoded))
    }, clock, defaultTtlMillis = DAY_MILLIS)
    private val sync = OfflineSync(cache, cursors)

    /** 直接读取已确认且未过期的资料，不访问网络。 */
    suspend fun cached(): UserDto? = cache.cached(account, PROFILE)?.value

    /** 仅本地网络故障允许回退，认证、权限和协议错误始终上报。 */
    suspend fun get(): UserDto {
        val snapshot = try {
            latest()
        } catch (failure: ClientFailure) {
            if (!failure.isTransient()) throw failure
            return cached() ?: throw failure
        }
        val user = snapshot.user
        val previous = cache.cached(account, PROFILE)
        if (previous?.value != user || previous.version != snapshot.revision) cursors.clear(account, subscription)
        cache.writeThrough(account, PROFILE, user, snapshot.revision)
        return user
    }

    /** 冲突后显式读取当前版本，禁止用断网缓存代替服务器确认。 */
    suspend fun latest(): ProfileSnapshot = try {
        fetch().also { checked(it.user) }
    } catch (failure: RpcFailure) {
        forgetIfDenied(failure)
        throw failure
    }

    suspend fun reapply(id: String, version: Long): Boolean = queue.rebase(account, id, version, RequestIds.next())

    /** 先按生成契约校验，只持久化新名称和独立的幂等键。 */
    suspend fun enqueue(name: String) {
        val request = UpdateUser(subject, UpdateUserRequest(name))
        val violations = updateUserMethod.policy.validator?.validate(request).orEmpty()
        if (violations.isNotEmpty()) throw RpcFailure(RpcError.INVALID_REQUEST, violations)
        val last = outstanding().lastOrNull()
        val version = if (last == null) cache.cached(account, PROFILE)?.version
        else last.expectedVersion?.takeIf { it < Long.MAX_VALUE }?.plus(1)
        queue.enqueue(account, updateUserMethod.name, name, RequestIds.next(), version)
    }

    /** 返回当前账户仍需处理的记录，调用方不得记录载荷和幂等键。 */
    suspend fun outstanding(): List<OfflineMutation> = queue.all(account)

    /** 只允许显式移除已拒绝或冲突的记录，避免丢弃结果未知的在途写入。 */
    suspend fun discardBlocked(id: String): Boolean = queue.discardBlockedHead(account, id)

    /** 顺序重放，失败保留原键并停止。确认后重新查询，避免把旧的幂等回放响应当成最新资料。 */
    suspend fun flush(): UserDto {
        var failure: KoTandemException? = null
        queue.flushInOrder(account) { item ->
            check(item.operation == updateUserMethod.name)
            val age = clock() - checkNotNull(item.firstAttemptAt)
            if (item.attempts > 1 && age !in 0L until DAY_MILLIS) return@flushInOrder MutationResult.Conflict
            val version = item.expectedVersion ?: return@flushInOrder MutationResult.Conflict
            try {
                checked(rename(UpdateUserRequest(item.payload), item.idempotencyKey, version))
                cache.invalidate(account, PROFILE)
                cursors.clear(account, subscription)
                MutationResult.Applied
            } catch (error: KoTandemException) {
                failure = error
                if (error is RpcFailure) forgetIfDenied(error)
                when ((error as? RpcFailure)?.error) {
                    RpcError.CONFLICT -> MutationResult.Conflict
                    RpcError.INVALID_REQUEST, RpcError.FORBIDDEN, RpcError.NOT_FOUND -> MutationResult.Rejected
                    else -> MutationResult.Retryable
                }
            }
        }
        failure?.let { throw it }
        when (outstanding().firstOrNull()?.state) {
            MutationState.CONFLICT -> throw RpcFailure(RpcError.CONFLICT)
            MutationState.REJECTED -> throw RpcFailure(RpcError.INVALID_REQUEST)
            else -> return get()
        }
    }

    /** 每次收集从磁盘恢复，只有完整的缓存和游标才可续传。每条变更先落地再交付。 */
    fun watch(): Flow<UserDto> = flow {
        val cached = cache.cached(account, PROFILE)
        val cursor = cursors.load(account, subscription)?.takeIf { it == cached?.version }
        subscribe(cursor).catch { error ->
            if (error is RpcFailure) forgetIfDenied(error)
            throw error
        }.collect { change ->
            checked(change.value)
            sync.applyChanges(account, PROFILE, subscription, listOf(change))
            emit(change.value)
        }
    }

    /** 清除当前账号在本设备上的资料缓存、同步游标和离线写队列，不影响其他账号。 */
    suspend fun clearLocalData() {
        suspend fun clear() {
            cache.invalidateAll(account)
            cursors.clearAll(account)
            queue.clear(account)
        }
        if (store is TransactionalLocalStore) store.transaction { clear() } else clear()
    }

    private fun checked(user: UserDto): UserDto {
        if (user.id != subject) throw RpcFailure(RpcError.UNKNOWN)
        return user
    }

    private suspend fun forgetIfDenied(failure: RpcFailure) {
        if (failure.error in setOf(RpcError.UNAUTHENTICATED, RpcError.FORBIDDEN, RpcError.NOT_FOUND)) {
            try {
                cache.invalidate(account, PROFILE)
                cursors.clear(account, subscription)
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                failure.addSuppressed(error)
            }
        }
    }
}
