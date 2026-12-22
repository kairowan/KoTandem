package io.kotandem.data.postgres.connection

import io.kotandem.core.change.ChangeFeed

/**
 * Project Name: KoTandem
 * Class Name: PostgresChangeFeed
 * Description: 把 PostgreSQL LISTEN/NOTIFY 分区监听接入统一的变更唤醒接口。
 */
class PostgresChangeFeed(
    private val connectionInfo: String,
    private val channel: String,
    private val partitionCount: Int = 1,
) : ChangeFeed {
    override suspend fun listen(onListening: () -> Unit, onChange: (Set<Int>?) -> Unit) {
        listenPostgresPartitions(connectionInfo, channel, partitionCount, onListening, onChange)
    }
}
