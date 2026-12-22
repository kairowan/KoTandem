package io.kotandem.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/**
 * 在同一事件循环窗口内合并按键读取，并在一个受限协程作用域内批量调用 loader。
 *
 * 每次 [load] 或 [loadMany] 把键加入待发批次，调度协程先 `yield()` 让同轮其他协程入队，
 * 再按键去重后的顺序调用 loader；单个批次不超过 [maxBatchSize]，多出的键在后续批次处理。
 * 同一协程中逐个等待 `load` 的结果不会与后续调用合并；需要读取多个键时用 [loadMany]，
 * 或并发的 `async` 调用加入同一窗口。
 * loader 返回 [Map]，缺失的请求键只让对应调用抛 [DataLoaderException]，返回未请求的键则让整批失败；
 * loader 抛出的异常传播给该批所有等待者，失败结果不缓存。
 *
 * [cache] 为 true 时成功结果保留到当前 DataLoader 释放，为 false 时只合并进行中的相同键请求。
 * 构造函数必须传入调用方的请求协程作用域，不能保存在全局单例中；它只登记一个在该作用域内运行的
 * 调度子协程，批次排空后自行结束。调用方被取消只取消自己的等待，不取消批次、loader 或其他等待者；
 * 作用域结束时未完成的等待会收到取消。loader 内不能再次调用同一个 DataLoader，否则调度协程会在
 * 等待自身结果时阻塞。
 *
 * 调度子协程有自己的 Job，不能加入由其他协程 Job 开启的内置连接池事务，否则会因会话所有者不匹配
 * 而失败；请把 DataLoader 放在请求级 `coroutineScope` 中，并让 loader 用 `database.transaction`
 * 为每个批次开启独立事务。不要在外层事务持有连接时等待需要另借连接的批次（连接池容量为一时可能
 * 等待自己）；需要共享事务提交边界或读取未提交数据时，应在外层事务的同一协程内直接查询。示例：
 *
 * ```kotlin
 * suspend fun authors(database: Database, posts: List<Post>): List<Author> = coroutineScope {
 *     val loader = DataLoader(scope = this) { ids ->
 *         database.transaction { session ->
 *             session.repository(AuthorTable.mapping).findByIds(ids) { it.id }.associateBy { it.id }
 *         }
 *     }
 *     posts.map { post -> async { loader.load(post.authorId) } }.awaitAll()
 * }
 * ```
 */
class DataLoader<K : Any, V>(
    private val scope: CoroutineScope,
    private val maxBatchSize: Int = 100,
    private val cache: Boolean = true,
    private val loader: suspend (List<K>) -> Map<K, V>,
) {
    private val lock = Mutex()
    private val pending = LinkedHashMap<K, CompletableDeferred<V>>()
    private val inflight = LinkedHashMap<K, CompletableDeferred<V>>()
    private val cached = LinkedHashMap<K, V>()
    private val scopeEnded = CompletableDeferred<Unit>()
    private var scheduled = false

    init {
        require(maxBatchSize > 0) { "Invalid DataLoader batch size" }
        val job = requireNotNull(scope.coroutineContext[Job]) { "DataLoader requires a scoped Job" }
        job.invokeOnCompletion { cause ->
            scopeEnded.completeExceptionally(cause ?: CancellationException("DataLoader scope completed"))
        }
    }

    /** 读取一个键；同一窗口内的重复键共享一次加载和同一个结果，失败时抛出对应异常。 */
    suspend fun load(key: K): V = await(request(listOf(key)).single())

    /**
     * 读取多个键并按 [keys] 的顺序返回结果，重复键只在加载时出现一次但结果会重复返回。
     * 空列表不触发 loader。任意键失败时抛出该键的异常；其余键仍由 loader 完成，成功值可进入缓存。
     */
    suspend fun loadMany(keys: List<K>): List<V> {
        if (keys.isEmpty()) return emptyList()
        val unique = keys.distinct()
        val found = ArrayList<V>(unique.size)
        for (deferred in request(unique)) found.add(await(deferred))
        if (unique.size == keys.size) return found
        val positions = unique.withIndex().associate { it.value to it.index }
        return keys.map { found[positions.getValue(it)] }
    }

    private suspend fun request(keys: List<K>): List<CompletableDeferred<V>> {
        var start = false
        val deferreds = lock.withLock {
            var needsStart = false
            val requests = ArrayList<CompletableDeferred<V>>(keys.size)
            for (key in keys) {
                if (cache && cached.containsKey(key)) {
                    requests.add(CompletableDeferred<V>().also { it.complete(cached.getValue(key)) })
                    continue
                }
                val existing = inflight[key] ?: pending[key]
                if (existing != null) {
                    requests.add(existing)
                    continue
                }
                val created = CompletableDeferred<V>()
                pending[key] = created
                requests.add(created)
                needsStart = true
            }
            if (needsStart && !scheduled) {
                scheduled = true
                start = true
            }
            requests
        }
        if (start) {
            scope.launch {
                yield()
                flush()
            }
        }
        return deferreds
    }

    private suspend fun await(deferred: CompletableDeferred<V>): V {
        if (deferred.isCompleted) return deferred.await()
        return select {
            deferred.onAwait { it }
            scopeEnded.onAwait { throw CancellationException("DataLoader scope completed") }
        }
    }

    private suspend fun takeBatch(): List<Pair<K, CompletableDeferred<V>>>? = lock.withLock {
        if (pending.isEmpty()) {
            scheduled = false
            null
        } else {
            val selected = ArrayList<Pair<K, CompletableDeferred<V>>>(minOf(pending.size, maxBatchSize))
            val iterator = pending.entries.iterator()
            while (iterator.hasNext() && selected.size < maxBatchSize) {
                val entry = iterator.next()
                val key = entry.key
                val value = entry.value
                iterator.remove()
                inflight[key] = value
                selected.add(key to value)
            }
            selected
        }
    }

    private suspend fun flush() {
        try {
            while (true) {
                val batch = takeBatch() ?: return
                deliver(batch)
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) { shutdown(failure) }
            throw failure
        }
    }

    private suspend fun deliver(batch: List<Pair<K, CompletableDeferred<V>>>) {
        val keys = batch.map { it.first }
        val loaded = try {
            loader(keys)
        } catch (failure: CancellationException) {
            completeFailure(batch, failure)
            throw failure
        } catch (failure: Throwable) {
            completeFailure(batch, failure)
            return
        }
        val requested = keys.toSet()
        if (loaded.keys.any { it !in requested }) {
            completeFailure(batch, DataLoaderException("Loader returned an unrequested key"))
            return
        }
        val completed = ArrayList<Pair<CompletableDeferred<V>, V>>(batch.size)
        val missing = ArrayList<CompletableDeferred<V>>()
        lock.withLock {
            for ((key, deferred) in batch) {
                if (inflight[key] === deferred) inflight.remove(key)
                if (loaded.containsKey(key)) {
                    val value = loaded.getValue(key)
                    if (cache) cached[key] = value
                    completed.add(deferred to value)
                } else {
                    missing.add(deferred)
                }
            }
        }
        for ((deferred, value) in completed) deferred.complete(value)
        for (deferred in missing) {
            deferred.completeExceptionally(DataLoaderException("Loader result is missing a requested key"))
        }
    }

    private suspend fun completeFailure(batch: List<Pair<K, CompletableDeferred<V>>>, failure: Throwable) {
        withContext(NonCancellable) {
            lock.withLock {
                for ((key, deferred) in batch) {
                    if (inflight[key] === deferred) inflight.remove(key)
                }
            }
        }
        for ((_, deferred) in batch) deferred.completeExceptionally(failure)
    }

    private suspend fun shutdown(failure: Throwable) {
        val failed = lock.withLock {
            scheduled = false
            val values = (pending.values + inflight.values).toList()
            pending.clear()
            inflight.clear()
            values
        }
        for (deferred in failed) deferred.completeExceptionally(failure)
    }
}

/** loader 的批量结果缺少请求键或包含未请求键时，向受影响的调用方抛出的异常。 */
class DataLoaderException(message: String) : IllegalStateException(message)
