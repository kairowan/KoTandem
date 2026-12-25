package io.kotandem.server.transport

import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.config.source.ServerSettings
import io.kotandem.core.context.Deadline
import io.kotandem.core.context.Principal
import kotlin.coroutines.ContinuationInterceptor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 统一准入限额，执行名额、排队名额和订阅上限均按实例计算。
 * 数值是可配置的安全起点，生产默认值仍需用目标工作负载验证。
 */
data class ServerLimits(
    val maxRequests: Int = 256,
    val maxPendingRequests: Int = 128,
    val maxSubscriptions: Int = 1_000,
    val maxSubscriptionsPerUser: Int = 5,
    val requestTimeout: Duration = 10.seconds,
    val queueTimeout: Duration = 500.milliseconds,
    val requestConcurrency: Map<String, Int> = emptyMap(),
    val maxBatchItems: Int = 32,
    /** 可选的准入后执行上下文，认证和业务共享调度器。默认沿用调用方调度器。 */
    val requestDispatcher: CoroutineDispatcher? = null,
) {
    init {
        require(maxRequests > 0 && maxPendingRequests >= 0)
        require(maxSubscriptions > 0 && maxSubscriptionsPerUser > 0)
        require(requestTimeout.isPositive() && requestTimeout.isFinite())
        require(queueTimeout >= Duration.ZERO && queueTimeout.isFinite())
        require(requestConcurrency.values.all { it > 0 }) { "Invalid route concurrency" }
        require(maxBatchItems > 0) { "Invalid batch limit" }
    }
}

/** 将已校验的服务端配置转为运行时限额，避免配置层和传输层各自解释默认值。 */
fun ServerSettings.toServerLimits(): ServerLimits = ServerLimits(
    maxRequests = maxRequests,
    maxPendingRequests = maxPendingRequests,
    maxSubscriptions = maxSubscriptions,
    maxSubscriptionsPerUser = maxSubscriptionsPerUser,
    requestTimeout = requestTimeoutMillis.milliseconds,
    queueTimeout = queueTimeoutMillis.milliseconds,
)

/** 在请求进入业务前施加全局和逐方法并发限制，并保留调用方的统一期限。 */
internal class RequestAdmission(private val limits: ServerLimits) {
    private val active = Semaphore(limits.maxRequests)
    private val pending = limits.maxPendingRequests.takeIf { it > 0 }?.let(::Semaphore)
    private val routes = limits.requestConcurrency.mapValues { Semaphore(it.value) }

    /**
     * 名额全部用不会挂起的 release 归还，finally 中不再调用可能被取消的挂起函数。
     * 逐方法名额在全局名额之后获取，等待期间被取消时按已获取标志释放已持有额度。
     * 等待中的许可依靠 Semaphore 的取消语义归还，不会因超时或取消留下已授予的名额。
     */
    suspend fun <T> execute(deadline: Deadline, procedure: String, block: suspend () -> T): T {
        if (deadline.expired) throw RpcFailure(RpcError.DEADLINE_EXCEEDED)
        val limit = routes[procedure]
        var activeSlot = false
        var pendingSlot = false
        var routeSlot = false
        try {
            if (active.tryAcquire()) {
                activeSlot = true
            } else {
                val queueSlots = pending
                if (queueSlots == null || !queueSlots.tryAcquire()) throw RpcFailure(RpcError.OVERLOADED)
                pendingSlot = true
                val queue = minOf(limits.queueTimeout, deadline.remaining)
                if (queue <= Duration.ZERO) {
                    throw RpcFailure(if (deadline.expired) RpcError.DEADLINE_EXCEEDED else RpcError.OVERLOADED)
                }
                if (!acquireWithin(active, queue)) {
                    throw RpcFailure(if (deadline.expired) RpcError.DEADLINE_EXCEEDED else RpcError.OVERLOADED)
                }
                activeSlot = true
                queueSlots.release()
                pendingSlot = false
            }
            if (limit == null) return dispatch(deadline, block)
            if (!limit.tryAcquire()) {
                val remaining = minOf(limits.queueTimeout, deadline.remaining)
                if (remaining <= Duration.ZERO) {
                    throw RpcFailure(if (deadline.expired) RpcError.DEADLINE_EXCEEDED else RpcError.OVERLOADED)
                }
                if (!acquireWithin(limit, remaining)) {
                    throw RpcFailure(if (deadline.expired) RpcError.DEADLINE_EXCEEDED else RpcError.OVERLOADED)
                }
            }
            routeSlot = true
            return dispatch(deadline, block)
        } finally {
            if (routeSlot) limit?.release()
            if (activeSlot) active.release()
            if (pendingSlot) pending?.release()
        }
    }

    private suspend fun <T> dispatch(deadline: Deadline, block: suspend () -> T): T {
        val dispatcher = limits.requestDispatcher ?: return block()
        val current = currentCoroutineContext()
        if (current[ContinuationInterceptor] === dispatcher) {
            current.ensureActive()
            if (deadline.expired) throw RpcFailure(RpcError.DEADLINE_EXCEEDED)
            return block()
        }
        return withContext(dispatcher) {
            if (deadline.expired) throw RpcFailure(RpcError.DEADLINE_EXCEEDED)
            block()
        }
    }

    private suspend fun acquireWithin(semaphore: Semaphore, timeout: Duration): Boolean =
        withTimeoutOrNull(timeout.inWholeMilliseconds) {
            semaphore.acquire()
            true
        } ?: false
}

/** 限制同时存在的订阅数，并为每个已验证主体保留独立额度。 */
internal class SubscriptionAdmission(private val limits: ServerLimits) {
    private val active = Semaphore(limits.maxSubscriptions)
    private val lock = Mutex()
    private val perUser = mutableMapOf<String, Int>()

    suspend fun <T> execute(principal: Principal, block: suspend () -> T): T {
        if (!active.tryAcquire()) throw RpcFailure(RpcError.OVERLOADED)
        val allowed = lock.withLock {
            val count = perUser[principal.subject] ?: 0
            if (count >= limits.maxSubscriptionsPerUser) false
            else {
                perUser[principal.subject] = count + 1
                true
            }
        }
        if (!allowed) {
            active.release()
            throw RpcFailure(RpcError.OVERLOADED)
        }
        try {
            return block()
        } finally {
            lock.withLock {
                val count = (perUser[principal.subject] ?: 1) - 1
                if (count <= 0) perUser.remove(principal.subject) else perUser[principal.subject] = count
            }
            active.release()
        }
    }
}
