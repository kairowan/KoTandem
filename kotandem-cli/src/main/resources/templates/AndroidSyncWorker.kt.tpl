package @pkg@.android.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import @pkg@.android.bootstrap.AppContainer
import io.kotandem.offline.cache.FetchPolicy

/**
 * Project Name: KoTandem
 * Class Name: GreetingSyncWorker
 * Description: 在联网后通过 KMP 共享客户端与 Room 本地存储执行后台同步，网络瞬时异常交给 WorkManager 退避重试。
 */
class GreetingSyncWorker(
    appContext: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(appContext, parameters) {
    override suspend fun doWork(): Result = try {
        AppContainer(applicationContext).use { container ->
            container.greetingClient.cachedHello(
                account = DEFAULT_ACCOUNT,
                name = "Android",
                policy = FetchPolicy.NETWORK_ONLY,
            )
        }
        Result.success()
    } catch (_: Exception) {
        if (runAttemptCount < 3) Result.retry() else Result.failure()
    }

    companion object {
        private const val DEFAULT_ACCOUNT: String = "default"
    }
}
