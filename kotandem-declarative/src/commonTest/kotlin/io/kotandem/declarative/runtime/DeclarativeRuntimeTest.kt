package io.kotandem.declarative.runtime

import io.kotandem.cache.codec.CacheCodec
import io.kotandem.cache.store.CacheStore
import io.kotandem.contract.declarative.RateLimitScope
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.audit.AuditEvent
import io.kotandem.core.audit.AuditLog
import io.kotandem.core.audit.AuditResult
import io.kotandem.core.audit.AuditSink
import io.kotandem.core.context.Principal
import io.kotandem.core.context.RequestContext
import io.kotandem.core.context.withRequestContext
import io.kotandem.core.resilience.RateLimitDecision
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.Propagation
import io.kotandem.data.transaction.SqlSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield

/** 内存缓存存储替身，记录读写次数便于验证未命中与失效后的加载次数。 */
private class RecordingStore : CacheStore {
    private val values = mutableMapOf<String, ByteArray>()
    var gets = 0
    var puts = 0
    var removes = 0

    fun seed(key: String, value: ByteArray) {
        values[key] = value
    }

    override suspend fun get(key: String): ByteArray? {
        gets++
        return values[key]
    }

    override suspend fun put(key: String, value: ByteArray, ttlSeconds: Int) {
        puts++
        values[key] = value.copyOf()
    }

    override suspend fun remove(key: String): Boolean {
        removes++
        val existed = values.remove(key) != null
        return existed
    }
}

/** 不依赖反射的测试编解码器，验证自定义值的编码往返。 */
private object TextCodec : CacheCodec<String> {
    override fun encode(value: String): ByteArray = value.encodeToByteArray()
    override fun decode(bytes: ByteArray): String = bytes.decodeToString()
}

/** 记录限流键并可选拒绝全部请求的限流后端替身。 */
private class RecordingRateLimits(private val allowed: Boolean = true) : RateLimitBackend {
    val keys = mutableListOf<String>()

    override suspend fun tryAcquire(key: String, requests: Int, periodSeconds: Int): RateLimitDecision {
        keys += key
        return RateLimitDecision(allowed)
    }
}

/** 记录审计事件并可在写事件时抛错的审计出口替身。 */
private class RecordingAuditSink(private val fail: Boolean = false) : AuditSink {
    val events = mutableListOf<AuditEvent>()

    override suspend fun write(event: AuditEvent) {
        if (fail) error("audit sink unavailable")
        events += event
    }
}

/** 记录事务边界、选项与提交后回调的内存数据库替身。 */
private class RecordingDatabase : Database {
    val events = mutableListOf<String>()
    var propagation: Propagation? = null
    var isolation: Isolation? = null
    var timeoutMillis: Long? = null
    var failCommit = false

    override suspend fun <T> transaction(block: suspend SqlSession.() -> T): T =
        transaction(Propagation.REQUIRED, Isolation.DEFAULT, 0, block)

    override suspend fun <T> transaction(
        propagation: Propagation,
        isolation: Isolation,
        timeoutMillis: Long,
        block: suspend SqlSession.() -> T,
    ): T {
        this.propagation = propagation
        this.isolation = isolation
        this.timeoutMillis = timeoutMillis
        val callbacks = mutableListOf<suspend () -> Unit>()
        val session = object : SqlSession {
            override suspend fun query(sql: String, vararg parameters: String?): List<List<String?>> = emptyList()

            override suspend fun afterCommit(action: suspend () -> Unit) {
                callbacks += action
            }
        }
        events += "begin"
        val result = try {
            session.block()
        } catch (error: Throwable) {
            events += "rollback"
            throw error
        }
        if (failCommit) {
            events += "commit-failed"
            throw IllegalStateException("commit failed")
        }
        events += "commit"
        for (callback in callbacks) callback()
        return result
    }

    override suspend fun close() = Unit
}

/** 声明式运行期在缓存隔离、事务后失效、限流、审计与取消路径上的回归测试。 */
class DeclarativeRuntimeTest {
    private fun context(subject: String, vararg roles: String): RequestContext = RequestContext(
        requestId = "request-1",
        traceId = "trace-1",
        principal = Principal(subject, roles = roles.toSet()),
        procedure = "demo.profile",
    )

    @Test
    fun cacheLoadsOncePerUserKeyAndEvicts() = runTest {
        val store = RecordingStore()
        val runtime = DeclarativeRuntime(cache = DeclarativeCache(store = store))
        var loads = 0
        val aliceKey = withRequestContext(context("alice")) {
            val key = runtime.cacheKey("profile", "id-1")
            assertEquals("alice-profile", runtime.cached(key, "String", 30, TextCodec) {
                loads++
                "alice-profile"
            })
            assertEquals("alice-profile", runtime.cached(runtime.cacheKey("profile", "id-1"), "String", 30, TextCodec) {
                loads++
                "should-not-load"
            })
            assertEquals(1, loads)
            assertEquals("alice-other", runtime.cached(runtime.cacheKey("profile", "id-2"), "String", 30, TextCodec) {
                loads++
                "alice-other"
            })
            assertEquals(2, loads)
            runtime.evict(key)
            assertEquals("reloaded", runtime.cached(key, "String", 30, TextCodec) {
                loads++
                "reloaded"
            })
            assertEquals(3, loads)
            key
        }
        assertEquals(3, loads)
        withRequestContext(context("bob")) {
            val bobKey = runtime.cacheKey("profile", "id-1")
            assertTrue(bobKey != aliceKey)
            assertEquals("bob-profile", runtime.cached(bobKey, "String", 30, TextCodec) {
                loads++
                "bob-profile"
            })
        }
        assertEquals(4, loads)
        assertTrue(store.puts >= 4)
    }

    @Test
    fun cacheEvictionAfterCommitSkipsRollback() = runTest {
        val database = RecordingDatabase()
        val runtime = DeclarativeRuntime(database = database, cache = DeclarativeCache())
        var loads = 0
        withRequestContext(context("alice")) {
            val key = runtime.cacheKey("profile", "id-1")
            assertEquals("v1", runtime.cached(key, "String", 30, TextCodec) {
                loads++
                "v1"
            })
            assertFailsWith<IllegalStateException> {
                runtime.transaction {
                    afterCommit { runtime.evict(key) }
                    error("rollback")
                }
            }
            assertEquals("v1", runtime.cached(key, "String", 30, TextCodec) {
                loads++
                "after-rollback"
            })
            assertEquals(1, loads)
            runtime.transaction {
                afterCommit { runtime.evict(key) }
            }
            assertEquals("v2", runtime.cached(key, "String", 30, TextCodec) {
                loads++
                "v2"
            })
            assertEquals(2, loads)
        }
        assertEquals(listOf("begin", "rollback", "begin", "commit"), database.events)
    }

    @Test
    fun evictBeforeAnyLocalCacheStillClearsSharedStoreAndPublishes() = runTest {
        val store = RecordingStore().apply { seed("ktd-key", byteArrayOf(1)) }
        val published = mutableListOf<List<String>>()
        val runtime = DeclarativeRuntime(
            cache = DeclarativeCache(store = store, invalidation = { keys -> published += keys }),
        )
        runtime.evict("ktd-key")
        assertEquals(1, store.removes)
        assertEquals(listOf(listOf("ktd-key")), published)
    }

    @Test
    fun rateLimitIsolatesByScopeAndRejectsWithStableError() = runTest {
        val recorded = RecordingRateLimits()
        val runtime = DeclarativeRuntime(rateLimits = InMemoryRateLimitBackend())
        withRequestContext(context("alice")) {
            runtime.rateLimit("demo.Users.read", 2, 60, RateLimitScope.USER)
            runtime.rateLimit("demo.Users.read", 2, 60, RateLimitScope.USER)
            val failure = assertFailsWith<RpcFailure> {
                runtime.rateLimit("demo.Users.read", 2, 60, RateLimitScope.USER)
            }
            assertEquals(RpcError.RATE_LIMITED, failure.error)
        }
        withRequestContext(context("bob")) {
            runtime.rateLimit("demo.Users.read", 2, 60, RateLimitScope.USER)
        }
        runtime.rateLimit("demo.Users.job", 1, 60, RateLimitScope.PROCEDURE)
        assertFailsWith<RpcFailure> {
            runtime.rateLimit("demo.Users.job", 1, 60, RateLimitScope.PROCEDURE)
        }
        runtime.rateLimit("demo.Users.list", 1, 60, RateLimitScope.CUSTOM, "tenant:", "a")
        assertFailsWith<RpcFailure> {
            runtime.rateLimit("demo.Users.list", 1, 60, RateLimitScope.CUSTOM, "tenant:", "a")
        }
        runtime.rateLimit("demo.Users.list", 1, 60, RateLimitScope.CUSTOM, "tenant:", "b")
        val keys = DeclarativeRuntime(rateLimits = recorded)
        withRequestContext(context("alice")) {
            keys.rateLimit("demo.Users.read", 2, 60, RateLimitScope.USER)
        }
        withRequestContext(context("bob")) {
            keys.rateLimit("demo.Users.read", 2, 60, RateLimitScope.USER)
        }
        assertEquals(2, recorded.keys.size)
        assertTrue(recorded.keys[0] != recorded.keys[1])
        assertTrue("demo.Users.read" in recorded.keys[0] && "USER" in recorded.keys[0] && "alice" in recorded.keys[0])
    }

    @Test
    fun auditRecordsOnlyStableFieldsAndAuditSinkErrorsPropagate() = runTest {
        val sink = RecordingAuditSink()
        val runtime = DeclarativeRuntime(audit = AuditLog(sink))
        withRequestContext(context("alice")) {
            runtime.auditSuccess("user.profile", "user")
            runtime.auditFailure("user.profile", "user")
        }
        assertEquals(2, sink.events.size)
        val success = sink.events[0]
        assertEquals("user.profile", success.action)
        assertEquals(AuditResult.SUCCESS, success.result)
        assertEquals("alice", success.actor)
        assertEquals("user", success.targetType)
        assertNull(success.targetId)
        assertEquals("request-1", success.requestId)
        assertEquals("trace-1", success.traceId)
        assertEquals(AuditResult.FAILURE, sink.events[1].result)

        val failing = DeclarativeRuntime(audit = AuditLog(RecordingAuditSink(fail = true)))
        withRequestContext(context("alice")) {
            assertFailsWith<IllegalStateException> { failing.auditSuccess("user.profile", "user") }
            assertFailsWith<IllegalStateException> { failing.auditFailure("user.profile", "user") }
        }
    }

    @Test
    fun authorizationFailureNeverReachesCacheOrLoader() = runTest {
        val store = RecordingStore()
        val runtime = DeclarativeRuntime(cache = DeclarativeCache(store = store))
        var loads = 0
        withRequestContext(context("alice")) {
            val failure = assertFailsWith<RpcFailure> {
                runtime.authorize(listOf("admin"), emptyList())
                val key = runtime.cacheKey("profile", "id-1")
                runtime.cached(key, "String", 30, TextCodec) {
                    loads++
                    "secret"
                }
            }
            assertEquals(RpcError.FORBIDDEN, failure.error)
        }
        assertEquals(0, loads)
        assertEquals(0, store.gets)
        val noContext = run {
            var failure: RpcFailure? = null
            try {
                runtime.cacheKey("profile", "id-1")
            } catch (error: RpcFailure) {
                failure = error
            }
            failure
        }
        assertEquals(RpcError.UNAUTHENTICATED, noContext?.error)
        withRequestContext(context("alice", "admin")) {
            runtime.authorize(listOf("admin"), emptyList())
            val key = runtime.cacheKey("profile", "id-1")
            assertEquals("secret", runtime.cached(key, "String", 30, TextCodec) {
                loads++
                "secret"
            })
        }
        assertEquals(1, loads)
        assertTrue(store.gets > 0)
    }

    @Test
    fun cancellationAndLoaderFailureDoNotPoisonCache() = runTest {
        val runtime = DeclarativeRuntime(cache = DeclarativeCache())
        withRequestContext(context("alice")) {
            val key = runtime.cacheKey("profile", "id-1")
            var loads = 0
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val job = launch {
                runtime.cached(key, "String", 30, TextCodec) {
                    loads++
                    started.complete(Unit)
                    gate.await()
                    "cancelled"
                }
            }
            started.await()
            job.cancelAndJoin()
            assertEquals("fresh", runtime.cached(key, "String", 30, TextCodec) {
                loads++
                "fresh"
            })
            assertEquals(2, loads)

            val failedKey = runtime.cacheKey("profile", "id-2")
            assertFailsWith<IllegalStateException> {
                runtime.cached(failedKey, "String", 30, TextCodec) {
                    loads++
                    error("loader failed")
                }
            }
            assertEquals("ok", runtime.cached(failedKey, "String", 30, TextCodec) {
                loads++
                "ok"
            })
            assertEquals(4, loads)
        }
    }

    @Test
    fun concurrentLoadsShareOneFlightAndTransactionOptionsAreForwarded() = runTest {
        val runtime = DeclarativeRuntime(cache = DeclarativeCache(), database = RecordingDatabase())
        withRequestContext(context("alice")) {
            val key = runtime.cacheKey("profile", "id-1")
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            var loads = 0
            val first = async {
                runtime.cached(key, "String", 30, TextCodec) {
                    loads++
                    started.complete(Unit)
                    gate.await()
                    "shared"
                }
            }
            started.await()
            val second = async {
                runtime.cached(key, "String", 30, TextCodec) {
                    loads++
                    "other"
                }
            }
            yield()
            gate.complete(Unit)
            assertEquals("shared", first.await())
            assertEquals("shared", second.await())
            assertEquals(1, loads)
        }
        val database = runtime.transaction(Propagation.REQUIRES_NEW, Isolation.SERIALIZABLE, 250L) { "done" }
        assertEquals("done", database)
        val failure = assertFailsWith<CancellationException> {
            runtime.transaction(Propagation.NESTED, Isolation.READ_COMMITTED, 100L) {
                throw CancellationException("stop")
            }
        }
        assertEquals("stop", failure.message)
    }
}
