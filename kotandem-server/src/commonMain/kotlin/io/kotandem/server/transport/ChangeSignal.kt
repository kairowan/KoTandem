package io.kotandem.server.transport

import io.kotandem.core.change.ChangeFeed
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate

/**
 * Project Name: KoTandem
 * Class Name: ChangeSignal
 * Description: 按固定分区唤醒当前实例的订阅，版本与授权仍由各订阅独立检查。
 */
class ChangeSignal(
    partitions: Int = 1,
    internal val partition: (String) -> Int = { 0 },
) {
    init {
        require(partitions in 1..256)
    }

    private val pending = List(partitions) { MutableStateFlow(CompletableDeferred<Unit>()) }

    internal fun beforeQuery(index: Int = 0): Deferred<Unit> = pending[index].value

    /** 释放指定分区上一代的所有等待者，连续信号可以合并。 */
    fun notifyChange(index: Int) {
        pending[index].getAndUpdate { CompletableDeferred() }.complete(Unit)
    }

    /** 监听首次就绪、重连或收到旧版通知时补读全部分区。 */
    fun notifyChange() {
        pending.indices.forEach { notifyChange(it) }
    }

    /** 将统一变更来源的分区唤醒映射到当前信号。 */
    fun notifyChanges(partitions: Set<Int>?) {
        if (partitions == null) notifyChange() else partitions.forEach { notifyChange(it) }
    }

    /** 运行统一变更来源直到其取消，首次监听和重连都会补读全部订阅。 */
    suspend fun listen(feed: ChangeFeed) {
        feed.listen(
            onListening = { notifyChange() },
            onChange = { partitions -> notifyChanges(partitions) },
        )
    }
}
