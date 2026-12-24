package @pkg@.android.bootstrap

import android.content.Context
import androidx.room.Room
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import @pkg@.android.sync.GreetingSyncWorker
import @pkg@.client.sdk.GreetingClient
import io.kotandem.offline.room.store.AndroidCredentialStore
import io.kotandem.offline.room.store.OfflineRoomDatabase
import io.kotandem.offline.room.store.RoomLocalStore
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Project Name: KoTandem
 * Class Name: AppContainer
 * Description: 为 Android 宿主装配 Room 本地存储、Keystore 凭证存储、KMP 离线客户端与 WorkManager 后台同步。
 */
class AppContainer(
    context: Context,
    val baseUrl: String = DEFAULT_BASE_URL,
    tokenProvider: suspend () -> String? = { null },
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val database: OfflineRoomDatabase = Room.databaseBuilder(
        appContext,
        OfflineRoomDatabase::class.java,
        DATABASE_NAME,
    ).build()

    val localStore: RoomLocalStore = RoomLocalStore(database)
    val credentialStore: AndroidCredentialStore = AndroidCredentialStore(appContext, "@pkg@.credentials")
    val greetingClient: GreetingClient = GreetingClient(
        baseUrl = baseUrl,
        tokenProvider = tokenProvider,
        store = localStore,
    )

    /** 安排一次联网后台刷新任务；同一工作名自动去重替换。 */
    fun scheduleBackgroundSync(): UUID {
        val request = OneTimeWorkRequestBuilder<GreetingSyncWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(appContext).enqueueUniqueWork(
            SYNC_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        )
        return request.id
    }

    override fun close() {
        greetingClient.close()
        database.close()
    }

    companion object {
        // Android 模拟器通过 10.0.2.2 访问宿主机本地后端；真机调试可改为 adb reverse 的 127.0.0.1。
        const val DEFAULT_BASE_URL: String = "http://10.0.2.2:8080"
        const val DATABASE_NAME: String = "@name@-offline.db"
        const val SYNC_WORK_NAME: String = "@name@-background-sync"
    }
}
