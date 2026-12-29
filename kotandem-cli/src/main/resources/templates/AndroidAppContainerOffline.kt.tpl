package @pkg@.android.bootstrap

import android.content.Context
import androidx.room.Room
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.await
import @pkg@.android.sync.GreetingSyncWorker
import @pkg@.android.store.AndroidCredentialStore
import @pkg@.android.store.OfflineRoomDatabase
import @pkg@.android.store.RoomLocalStore
import java.util.concurrent.TimeUnit

/**
 * Project Name: KoTandem
 * Class Name: AppContainer
 * Description: 为 Android 宿主装配 Room 本地存储、Keystore 凭证存储、KMP 离线客户端与 WorkManager 后台同步。
 */
class AppContainer(
    context: Context,
    val baseUrl: String = DEFAULT_BASE_URL,
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val database: OfflineRoomDatabase = Room.databaseBuilder(
        appContext,
        OfflineRoomDatabase::class.java,
        DATABASE_NAME,
    ).build()

    val localStore: RoomLocalStore = RoomLocalStore(database)
    val credentialStore: AndroidCredentialStore = AndroidCredentialStore(appContext, "@pkg@.credentials")

    /** 仅在用户选择后台同步时保存演示凭证，WorkManager 的输入中不含令牌。 */
    suspend fun scheduleBackgroundSync(token: String) {
        credentialStore.put("demo", token)
        // adb reverse 只使用设备回环，无外网时也能访问开发机。
        val network = if (baseUrl.startsWith("http://127.0.0.1:")) NetworkType.NOT_REQUIRED else NetworkType.CONNECTED
        val request = OneTimeWorkRequestBuilder<GreetingSyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(appContext).enqueueUniqueWork(
            SYNC_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        ).await()
    }

    override fun close() {
        database.close()
    }

    companion object {
        // 调试时由 adb reverse 将设备回环端口转发到本机后端。
        const val DEFAULT_BASE_URL: String = "http://127.0.0.1:@port@"
        const val DATABASE_NAME: String = "@name@-offline.db"
        const val SYNC_WORK_NAME: String = "@name@-background-sync"
    }
}
