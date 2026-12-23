package io.kotandem.app.android.repository

import android.content.Context
import androidx.room.Room
import io.kotandem.app.client.repository.OfflineProfiles
import io.kotandem.app.client.repository.ProfileSync
import io.kotandem.app.client.repository.RememberedAccess
import io.kotandem.app.client.repository.offlineProfiles
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.offline.room.store.AndroidCredentialStore
import io.kotandem.offline.room.store.OfflineRoomDatabase
import io.kotandem.offline.room.store.RoomLocalStore

/**
 * Project Name: KoTandem
 * Class Name: AndroidProfiles
 * Description: 使用应用私有 Room 数据库和 Keystore 凭证打开资料仓储，调用方负责取消同步并关闭连接。
 */
class AndroidProfiles(context: Context, private val endpoint: String, login: String) : AutoCloseable {
    init {
        require(endpoint.startsWith("https://") || endpoint.matches(Regex("http://127[.]0[.]0[.]1:[0-9]{1,5}")))
    }

    private val file = "kotandem-profiles.db"
    val access = RememberedAccess(
        AndroidCredentialStore(context, "io.kotandem.sample.android"), endpoint, login,
        context.getDatabasePath(file).absolutePath,
    )
    private val database = Room.databaseBuilder(context.applicationContext, OfflineRoomDatabase::class.java, file).build()
    private val store = RoomLocalStore(database)

    suspend fun <T> withProfiles(block: suspend (OfflineProfiles, ProfileSync) -> T): T =
        access.run { subject, token ->
            KoTandemClient(endpoint) { token }.use { connection ->
                val profiles = connection.offlineProfiles(store, endpoint, true, subject)
                block(profiles, ProfileSync(profiles))
            }
        }

    override fun close() = database.close()
}
