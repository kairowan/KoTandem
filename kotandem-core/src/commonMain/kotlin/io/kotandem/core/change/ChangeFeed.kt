package io.kotandem.core.change

import kotlinx.coroutines.delay

/** 把数据库通知与周期轮询统一为可补读的唤醒来源；[onChange] 为 null 时表示补读全部订阅。 */
interface ChangeFeed {
    /** 开始监听直到取消；[onListening] 在首次连接或重连成功时调用。 */
    suspend fun listen(onListening: () -> Unit, onChange: (Set<Int>?) -> Unit)
}

/** 在通知能力不可用的数据库中按固定间隔唤醒全部订阅的轮询来源。 */
class PollingChangeFeed(private val intervalMillis: Long = 5_000) : ChangeFeed {
    init {
        require(intervalMillis > 0) { "Invalid polling interval" }
    }

    override suspend fun listen(onListening: () -> Unit, onChange: (Set<Int>?) -> Unit) {
        onListening()
        while (true) {
            delay(intervalMillis)
            onChange(null)
        }
    }
}
