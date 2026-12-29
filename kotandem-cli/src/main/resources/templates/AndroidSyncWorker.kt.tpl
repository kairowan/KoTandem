package @pkg@.android.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import @pkg@.android.bootstrap.AppContainer
import @pkg@.client.sdk.GreetingClient
import io.kotandem.client.transport.isTransient
import io.kotandem.contract.error.KoTandemException
import io.kotandem.offline.cache.FetchPolicy
import kotlinx.coroutines.CancellationException

/**
 * Project Name: KoTandem
 * Class Name: GreetingSyncWorker
 * Description: 使用保存的凭证刷新 Room，仅对暂时性故障交给 WorkManager 退避重试。
 */
class GreetingSyncWorker(
    appContext: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(appContext, parameters) {
    override suspend fun doWork(): Result = try {
        AppContainer(applicationContext).use { container ->
            val token = container.credentialStore.get("demo") ?: return Result.failure()
            GreetingClient(
                container.baseUrl,
                tokenProvider = { token },
                store = container.localStore,
            ).use { client ->
                client.cachedHello("demo", "Android", FetchPolicy.NETWORK_ONLY)
            }
        }
        Result.success()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: KoTandemException) {
        if (failure.isTransient() && runAttemptCount < 3) Result.retry() else Result.failure()
    } catch (_: Exception) {
        Result.failure()
    }
}
