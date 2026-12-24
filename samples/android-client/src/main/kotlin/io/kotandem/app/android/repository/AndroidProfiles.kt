package io.kotandem.app.android.repository

import android.content.Context
import androidx.room.Room
import io.kotandem.app.client.repository.OfflineProfiles
import io.kotandem.app.client.repository.ProfileSync
import io.kotandem.app.client.repository.RememberedAccess
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.offline.queue.MutationState
import io.kotandem.offline.room.store.AndroidCredentialStore
import io.kotandem.offline.room.store.OfflineRoomDatabase
import io.kotandem.offline.room.store.RoomLocalStore
import java.util.UUID

/**
 * Project Name: KoTandem
 * Class Name: AndroidProfiles
 * Description: 使用应用私有 Room 数据库和 Keystore 凭证打开资料仓储，支持刷新令牌、启动恢复检查与账号清理。
 */
class AndroidProfiles(context: Context, private val endpoint: String, private val login: String) : AutoCloseable {
    init {
        require(endpoint.startsWith("https://") || endpoint.matches(Regex("http://127[.]0[.]0[.]1:[0-9]{1,5}")))
    }

    private val app = context.applicationContext
    private val scope = syncScope(endpoint, login)
    private val file = "kotandem-profiles.db"
    val access = RememberedAccess(
        store = AndroidCredentialStore(context, "io.kotandem.sample.android"),
        endpoint = endpoint,
        login = login,
        file = context.getDatabasePath(file).absolutePath,
        allowRefresh = true,
    )
    private val database = Room.databaseBuilder(context.applicationContext, OfflineRoomDatabase::class.java, file).build()
    private val store = RoomLocalStore(database)

    /** 同一账号的前台和后台按顺序借用仓储。调用方退出代码块时释放所有权，不要嵌套借用。 */
    suspend fun <T> withProfiles(block: suspend (OfflineProfiles, ProfileSync) -> T): T {
        return withProfileOwner(scope) {
            access.withOfflineProfiles(store) { profiles -> block(profiles, ProfileSync(profiles)) }
        }
    }

    /** 先写入 Room，再为同一会话调度。调度失败时只调用恢复方法，避免重复入队。 */
    suspend fun enqueueAndSchedule(name: String): UUID = withProfileOwner(scope) {
        val id = access.sessionId() ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
        access.withOfflineProfiles(store, id) { it.enqueue(name) }
        scheduleSync(app, scope, endpoint, login, id)
    }

    /** 为已写入 Room 的队列安排一次联网提交，返回系统任务 ID。重复请求替换同一账号的旧任务。 */
    suspend fun scheduleBackgroundSync(): UUID {
        val sessionId = access.sessionId() ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
        return scheduleSync(app, scope, endpoint, login, sessionId)
    }

    /**
     * 启动或恢复前台时核对 Room 积压队列与 WorkManager 任务状态。
     *
     * 存在待提交（PENDING/RETRY）记录且缺少匹配当前会话的活动系统任务时，自动补调后台同步并返回任务 ID；
     * 已有匹配的活动任务时直接返回其 ID；未登录、无待处理记录或队首已阻塞时返回 null。
     */
    suspend fun recoverBackgroundSync(): UUID? = withProfileOwner(scope) {
        val sessionId = access.sessionId() ?: return@withProfileOwner null
        val first = access.withOfflineProfiles(store, sessionId) { it.outstanding().firstOrNull() }
        if (first?.state != MutationState.PENDING && first?.state != MutationState.RETRY) {
            clearIdleDescriptor(app, scope)
            return@withProfileOwner null
        }
        scheduleSync(app, scope, endpoint, login, sessionId, reuseActive = true)
    }

    /** 停止该账号的后台任务，保留队列。切换账号前先取消，再注销或移除本地凭证。 */
    suspend fun cancelBackgroundSync(): Unit = cancelSync(app, scope)

    /** 清理当前登录账号的本地资料和凭证。未登录时无法确定资料归属，返回 false。 */
    suspend fun clearLocalAccountData(): Boolean {
        cancelSync(app, scope)
        val session = access.sessionId() ?: return false
        return withProfileOwner(scope) {
            access.withOfflineProfiles(store, session) { it.clearLocalData() }
            access.forgetSession(session)
            true
        }
    }

    internal suspend fun submitPending(expectedSession: String): Boolean {
        val currentSession = access.sessionId() ?: throw RpcFailure(RpcError.UNAUTHENTICATED)
        if (expectedSession != sessionMarker(currentSession)) return false
        access.withOfflineProfiles(store, currentSession) { profiles ->
            if (profiles.outstanding().isNotEmpty()) profiles.flush()
        }
        return true
    }

    override fun close() = database.close()
}
