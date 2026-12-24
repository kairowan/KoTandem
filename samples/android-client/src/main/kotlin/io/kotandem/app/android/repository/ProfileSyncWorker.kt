package io.kotandem.app.android.repository

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import io.kotandem.client.transport.isTransient
import io.kotandem.contract.error.KoTandemException
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.offline.room.store.AndroidCredentialStore
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

private const val SCOPE = "profile_scope"
private const val FOREGROUND_WAIT_MILLIS = 5_000L
private val owners = MutableStateFlow(emptySet<String>())
private val scheduling = Mutex()

private fun digest(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).toHexString()

internal fun syncScope(endpoint: String, login: String): String = "profile-" + digest("${endpoint.length}:$endpoint:$login")
internal fun sessionMarker(sessionId: String): String = digest(sessionId)

private fun descriptors(context: Context) = AndroidCredentialStore(context, "io.kotandem.sample.profile-work")

// 同进程内按账号互斥，最后一个调用退出后不再持有账号标识。持锁等待网络不会阻塞其他账号。
private suspend fun acquireOwner(scope: String) {
    while (true) {
        val free = owners.first { scope !in it }
        if (owners.compareAndSet(free, free + scope)) return
    }
}

internal suspend fun <T> withProfileOwner(scope: String, block: suspend () -> T): T {
    acquireOwner(scope)
    try {
        return block()
    } finally {
        owners.update { it - scope }
    }
}

internal suspend fun scheduleSync(
    context: Context,
    scope: String,
    endpoint: String,
    login: String,
    sessionId: String,
    reuseActive: Boolean = false,
    enqueue: suspend (OneTimeWorkRequest) -> Unit = { request ->
        WorkManager.getInstance(context).enqueueUniqueWork(scope, ExistingWorkPolicy.REPLACE, request).await()
    },
): UUID = scheduling.withLock {
    if (reuseActive) activeSyncIdLocked(context, scope, sessionId)?.let { return@withLock it }
    // AndroidProfiles 仅允许 HTTPS 远端和本机回环。后者通过 adb reverse 访问本地服务，无需公网。
    val network = if (endpoint.startsWith("http://127.0.0.1:")) NetworkType.NOT_REQUIRED else NetworkType.CONNECTED
    val request = OneTimeWorkRequestBuilder<ProfileSyncWorker>()
        .setInputData(workDataOf(SCOPE to scope))
        .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
        .build()
    // 系统任务只接收作用域。凭证存储中每个账号最多保留一份加密描述，旧任务不得使用替换后的描述。
    val descriptor = JSONObject()
        .put("work", request.id.toString())
        .put("endpoint", endpoint)
        .put("login", login)
        .put("session", sessionMarker(sessionId))
        .toString()
    val store = descriptors(context)
    val previous = store.get(scope)
    // 取消不能打断描述写入与系统入队之间的交接，进程终止仍由下次启动核对补调。
    withContext(NonCancellable) {
        try {
            store.put(scope, descriptor)
            enqueue(request)
        } catch (error: Throwable) {
            try {
                if (store.get(scope) == descriptor) {
                    if (previous != null) store.put(scope, previous) else store.remove(scope)
                }
            } catch (cleanup: Exception) {
                error.addSuppressed(cleanup)
            }
            throw error
        }
    }
    request.id
}

internal suspend fun activeSyncId(context: Context, scope: String, sessionId: String): UUID? =
    scheduling.withLock { activeSyncIdLocked(context, scope, sessionId) }

private suspend fun activeSyncIdLocked(context: Context, scope: String, sessionId: String): UUID? {
    val record = descriptors(context).get(scope) ?: return null
    val info = runCatching { JSONObject(record) }.getOrNull() ?: return null
    if (info.optString("session") != sessionMarker(sessionId)) return null
    val workId = info.optString("work")
    return WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(scope).first()
        .firstOrNull { it.id.toString() == workId && !it.state.isFinished }?.id
}

internal suspend fun clearIdleDescriptor(context: Context, scope: String) {
    scheduling.withLock {
        val infos = WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(scope).first()
        val hasActive = infos.any { !it.state.isFinished }
        if (!hasActive) {
            descriptors(context).remove(scope)
        }
    }
}

internal suspend fun cancelSync(context: Context, scope: String) {
    scheduling.withLock {
        WorkManager.getInstance(context).cancelUniqueWork(scope).await()
        descriptors(context).remove(scope)
    }
}

/**
 * Project Name: KoTandem
 * Class Name: ProfileSyncWorker
 * Description: 联网后恢复签发任务时的登录会话，顺序提交 Room 队列，暂时故障交给系统退避，前台持锁时礼让而不耗尽重试。
 */
class ProfileSyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val scope = inputData.getString(SCOPE) ?: return failed("invalid_task")
        var acquired = false
        return try {
            // 前台正在使用仓储时保留系统任务。超时与成功取得所有权同时发生也必须释放。
            withTimeoutOrNull(FOREGROUND_WAIT_MILLIS) {
                acquireOwner(scope)
                acquired = true
            } ?: return Result.retry()
            val result = attempt(scope)
            scheduling.withLock {
                val store = descriptors(applicationContext)
                val record = store.get(scope) ?: return@withLock failed("stale_task")
                val info = JSONObject(record)
                if (info.optString("work") != id.toString()) return@withLock failed("stale_task")
                // 系统的 runAttemptCount 包含前台占用等待，只给真实传输失败计数。
                val failures = info.optInt("failures")
                if (result == null && failures < 5) {
                    store.put(scope, info.put("failures", failures + 1).toString())
                    return@withLock Result.retry()
                }
                store.remove(scope)
                result ?: failed("retry_exhausted")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // 本地数据和系统凭证读取失败时保留队列，禁止把异常原文传给系统日志。
            failed("local_error")
        } finally {
            if (acquired) owners.update { it - scope }
        }
    }

    // null 仅表示本轮超时或服务暂时不可达，由 WorkManager 负责下一次尝试。
    private suspend fun attempt(scope: String): Result? = try {
        withTimeoutOrNull(90_000L) { submit(scope) }
    } catch (failure: KoTandemException) {
        when {
            failure.isTransient() -> null
            failure is RpcFailure && failure.error == RpcError.UNAUTHENTICATED -> failed("auth_required")
            else -> failed("blocked")
        }
    }

    private fun failed(reason: String): Result = Result.failure(workDataOf("reason" to reason))

    private suspend fun submit(scope: String): Result {
        val record = scheduling.withLock { descriptors(applicationContext).get(scope) } ?: return failed("stale_task")
        val info = JSONObject(record)
        val endpoint = info.getString("endpoint")
        val login = info.getString("login")
        if (info.getString("work") != id.toString() || syncScope(endpoint, login) != scope) return failed("stale_task")
        val submitted = AndroidProfiles(applicationContext, endpoint, login).use {
            it.submitPending(info.getString("session"))
        }
        return if (submitted) Result.success() else failed("stale_task")
    }
}
