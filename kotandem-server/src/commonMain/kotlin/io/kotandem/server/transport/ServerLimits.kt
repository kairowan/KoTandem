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

    /** 已取得的名额在同一层 finally 归还，正常请求无需进入排队或创建队列定时器。 */
    suspend fun <T> execute(deadline: Deadline, procedure: String, block: suspend () -> T): T {
        if (deadline.expired) throw RpcFailure(RpcError.DEADLINE_EXCEEDED)
        if (!active.tryAcquire()) awaitGlobal(deadline)
        try {
            val route = routes[procedure] ?: return dispatch(deadline, block)
            if (!route.tryAcquire()) awaitSlot(route, deadline)
            try {
                return dispatch(deadline, block)
            } finally {
                route.release()
            }
        } finally {
            active.release()
        }
    }

    private suspend fun awaitGlobal(deadline: Deadline) {
        val queue = pending
        if (queue == null || !queue.tryAcquire()) throw RpcFailure(RpcError.OVERLOADED)
        try {
            awaitSlot(active, deadline)
        } finally {
            queue.release()
        }
    }

    private suspend fun awaitSlot(semaphore: Semaphore, deadline: Deadline) {
        val timeout = minOf(limits.queueTimeout, deadline.remaining)
        var acquired = false
        try {
            withTimeoutOrNull(timeout.inWholeMilliseconds) {
                semaphore.acquire()
                acquired = true
            } ?: throw RpcFailure(if (deadline.expired) RpcError.DEADLINE_EXCEEDED else RpcError.OVERLOADED)
        } catch (error: Throwable) {
            // 超时可能发生在许可已授予、等待结果尚未交还调用方的间隙。
            if (acquired) semaphore.release()
            throw error
        }
    }

    private suspend fun <T> dispatch(deadline: Deadline, block: suspend () -> T): T {
        val dispatcher = limits.requestDispatcher
        val current = currentCoroutineContext()
        if (dispatcher == null || current[ContinuationInterceptor] === dispatcher) {
            current.ensureActive()
            if (deadline.expired) throw RpcFailure(RpcError.DEADLINE_EXCEEDED)
            return block()
        }
        return withContext(dispatcher) {
            if (deadline.expired) throw RpcFailure(RpcError.DEADLINE_EXCEEDED)
            block()
        }
    }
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
