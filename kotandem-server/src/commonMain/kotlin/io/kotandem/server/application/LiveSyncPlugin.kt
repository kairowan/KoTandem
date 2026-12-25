package io.kotandem.server.application

import io.kotandem.contract.codec.Procedure
import io.kotandem.core.config.InvalidSetting
import io.kotandem.core.context.Principal
import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.rpc.call.Bindings
import io.kotandem.server.transport.ChangeSignal
import io.kotandem.sync.subscription.Change
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 具备单调递增游标与有界历史窗口的实时变更主题。
 * 适合在数据库事务 `afterCommit` 之后调用 [publish]，保证订阅端只收到已提交状态；
 * 当慢消费者或断线重连游标落后于历史窗口时，自动回退为最新快照而不丢失最终一致性。
 */
class LiveTopic<T : Any>(
    val name: String,
    private val historyLimit: Int = 256,
    private val signal: ChangeSignal? = null,
) {
    init {
        require(name.isNotBlank() && name.none { it.isWhitespace() || it.isISOControl() }) {
            "Invalid live topic name"
        }
        require(historyLimit in 1..10_000) { "Invalid live topic history limit" }
    }

    private val mutex = Mutex()
    private val history = ArrayDeque<Pair<Long, T>>()
    private var latestRevision: Long = 0L
    private var closed: Boolean = false
    private var wakeup: CompletableDeferred<Unit> = CompletableDeferred()

    /** 发布一条新提交状态，单调推进游标并唤醒所有等待中的订阅消费者。 */
    suspend fun publish(value: T): Long {
        val revision = mutex.withLock {
            check(!closed) { "LiveTopic '$name' is closed" }
            val next = ++latestRevision
            history.addLast(next to value)
            while (history.size > historyLimit) history.removeFirst()
            val pending = wakeup
            wakeup = CompletableDeferred()
            pending.complete(Unit)
            next
        }
        signal?.notifyChange()
        return revision
    }

    /** 返回最新快照；尚未发布任何变更时返回 null。 */
    suspend fun latest(): Change<T>? = mutex.withLock {
        val entry = history.lastOrNull() ?: return@withLock null
        Change(entry.first, entry.second, snapshot = true)
    }

    /**
     * 非阻塞读取 [after] 之后的下一条变更，直接对接 `Bindings.bindStream`：
     * - `after == null` 返回最新快照；
     * - 已追平最新游标时返回 null；
     * - `after` 落后于保留窗口时自动降级返回最新快照；
     * - 否则按顺序返回 `after + 1` 增量变更。
     */
    suspend fun nextChange(after: Long?): Change<T>? = mutex.withLock {
        val latest = history.lastOrNull() ?: return@withLock null
        if (after == null) return@withLock Change(latest.first, latest.second, snapshot = true)
        require(after >= 0L) { "Invalid cursor revision" }
        if (after >= latest.first) return@withLock null
        val oldest = history.first().first
        if (after < oldest - 1L) {
            return@withLock Change(latest.first, latest.second, snapshot = true)
        }
        val target = after + 1L
        val index = (target - oldest).toInt()
        val entry = history[index]
        Change(entry.first, entry.second, snapshot = false)
    }

    /** 挂起直到出现 [after] 之后的下一条变更；主题关闭时返回 null。 */
    suspend fun awaitNextChange(after: Long?): Change<T>? {
        while (true) {
            val waiter = mutex.withLock {
                val latest = history.lastOrNull()
                if (latest != null) {
                    if (after == null) return@withLock null to Change(latest.first, latest.second, snapshot = true)
                    require(after >= 0L) { "Invalid cursor revision" }
                    if (after < latest.first) {
                        val oldest = history.first().first
                        val change = if (after < oldest - 1L) {
                            Change(latest.first, latest.second, snapshot = true)
                        } else {
                            val entry = history[(after + 1L - oldest).toInt()]
                            Change(entry.first, entry.second, snapshot = false)
                        }
                        return@withLock null to change
                    }
                }
                if (closed) return@withLock null to null
                wakeup to null
            }
            if (waiter.second != null) return waiter.second
            val deferred = waiter.first ?: return null
            deferred.await()
        }
    }

    /** 以冷流形式从 [after] 开始持续发射快照与增量 [Change]，可直接喂给客户端 `OfflineRepository.observeLive`。 */
    fun asChangeFlow(after: Long? = null): Flow<Change<T>> = flow {
        var cursor = after
        while (true) {
            val change = awaitNextChange(cursor) ?: break
            emit(change)
            cursor = change.revision
        }
    }

    /** 关闭主题并唤醒所有挂起中的订阅流。 */
    suspend fun close() {
        mutex.withLock {
            if (closed) return
            closed = true
            wakeup.complete(Unit)
        }
    }
}

/** 管理应用内所有具名 [LiveTopic] 的无锁注册中心，随应用关闭统一释放全部活跃订阅。 */
class LiveSyncHub(
    private val defaultHistoryLimit: Int = 256,
    private val signal: ChangeSignal? = null,
) {
    private val topics = MutableStateFlow<Map<String, LiveTopic<*>>>(emptyMap())

    /** 按名称取得或原子创建类型化 [LiveTopic]；可在非挂起的路由注册块内安全调用。 */
    fun <T : Any> topic(name: String, historyLimit: Int = defaultHistoryLimit): LiveTopic<T> {
        require(name.isNotBlank() && name.none { it.isWhitespace() || it.isISOControl() }) {
            "Invalid live topic name"
        }
        topics.value[name]?.let {
            @Suppress("UNCHECKED_CAST")
            return it as LiveTopic<T>
        }
        val created = LiveTopic<T>(name, historyLimit, signal)
        while (true) {
            val current = topics.value
            current[name]?.let {
                @Suppress("UNCHECKED_CAST")
                return it as LiveTopic<T>
            }
            if (topics.compareAndSet(current, current + (name to created))) return created
        }
    }

    /** 返回当前已注册的全部主题名快照。 */
    fun topicNames(): Set<String> = topics.value.keys

    /** 按主题名动态发布一条业务值，供声明式 `@PublishChange` 与 `DeclarativePlugin` 无反射桥接使用。 */
    suspend fun publishDynamic(name: String, value: Any): Long {
        @Suppress("UNCHECKED_CAST")
        val target = topic<Any>(name)
        return target.publish(value)
    }

    /** 关闭并唤醒当前注册中心管理的全部实时主题。 */
    suspend fun closeAll() {
        val all = topics.value.values.toList()
        for (topic in all) topic.close()
    }
}

/** [LiveSyncPlugin] 的可定制配置项。 */
class LiveSyncPluginConfig {
    /** 每个新建 [LiveTopic] 默认保留的增量历史条数，超出窗口自动回退快照。 */
    var defaultHistoryLimit: Int = 256

    /** 可选关联服务端 [ChangeSignal]，发布变更时即时唤醒订阅传输层。 */
    var changeSignal: ChangeSignal? = null
}

/** [LiveSyncHub] 在 DI 容器中的稳定键。 */
val LiveSyncHubKey: ModuleKey<LiveSyncHub> = ModuleKey("kotandem.livesync.hub")

/** 内置实时同步插件：注册 [LiveSyncHubKey]，并在应用关闭时优雅唤醒并终止全部活跃主题。 */
val LiveSyncPlugin: ApplicationPlugin<LiveSyncPluginConfig> = createApplicationPlugin(
    id = "kotandem.livesync",
    createConfig = ::LiveSyncPluginConfig,
) {
    validate { _, cfg ->
        if (cfg.defaultHistoryLimit !in 1..10_000) throw InvalidSetting("LIVESYNC_HISTORY_LIMIT")
    }
    val historyLimit = config.defaultHistoryLimit
    val signal = config.changeSignal
    modules {
        provide(LiveSyncHubKey, close = { hub -> hub.closeAll() }) {
            LiveSyncHub(defaultHistoryLimit = historyLimit, signal = signal)
        }
    }
}

/** 一行将流式契约过程 [method] 绑定到实时主题 [topic]，支持按主体与请求参数做授权校验。 */
fun <I, O : Any> Bindings.bindLiveTopic(
    method: Procedure<I, O>,
    topic: LiveTopic<O>,
    authorize: suspend (Principal, I) -> Unit = { _, _ -> },
) {
    bindStream(method) { principal, input, after ->
        authorize(principal, input)
        topic.nextChange(after)
    }
}
