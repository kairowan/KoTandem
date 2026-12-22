package io.kotandem.feature.user.service.usecase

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
import io.kotandem.declarative.runtime.DeclarativeCache
import io.kotandem.declarative.runtime.DeclarativeRuntime
import io.kotandem.declarative.runtime.InMemoryRateLimitBackend
import io.kotandem.declarative.runtime.JsonCacheCodec
import io.kotandem.declarative.runtime.RateLimitBackend
import io.kotandem.feature.user.contract.dto.UserDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** 记录提交后回调与事务边界的内存数据库替身。 */
private class EventDatabase(private val events: MutableList<String>) : Database {
    override suspend fun <T> transaction(block: suspend SqlSession.() -> T): T =
        transaction(Propagation.REQUIRED, Isolation.DEFAULT, 0, block)

    override suspend fun <T> transaction(
        propagation: Propagation,
        isolation: Isolation,
        timeoutMillis: Long,
        block: suspend SqlSession.() -> T,
    ): T {
        val callbacks = mutableListOf<suspend () -> Unit>()
        val session = object : SqlSession {
            override suspend fun query(sql: String, vararg parameters: String?): List<List<String?>> = emptyList()

            override suspend fun afterCommit(action: suspend () -> Unit) {
                callbacks += action
            }
        }
        events += "tx.begin"
        val result = try {
            session.block()
        } catch (error: Throwable) {
            events += "tx.rollback"
            throw error
        }
        events += "tx.commit"
        for (callback in callbacks) callback()
        return result
    }

    override suspend fun close() = Unit
}

/** 记录限流键并委托内存固定窗口的限流后端替身。 */
private class EventRateLimits(private val events: MutableList<String>) : RateLimitBackend {
    private val delegate = InMemoryRateLimitBackend()
    val keys = mutableListOf<String>()

    override suspend fun tryAcquire(key: String, requests: Int, periodSeconds: Int): RateLimitDecision {
        keys += key
        events += "rate"
        return delegate.tryAcquire(key, requests, periodSeconds)
    }
}

/** 记录审计事件与调用顺序的审计出口替身。 */
private class EventAuditSink(private val events: MutableList<String>) : AuditSink {
    val records = mutableListOf<AuditEvent>()

    override suspend fun write(event: AuditEvent) {
        records += event
        events += "audit.${event.result.name.lowercase()}"
    }
}

/** 记录业务调用并可控制失败分支的演示服务实现。 */
private class DemoProfiles(private val events: MutableList<String>) : ProfileQueries {
    var profileCalls = 0
    var renameCalls = 0
    var failProfileIds: Set<String> = emptySet()
    var failRename = false

    override suspend fun profile(id: String): UserDto {
        profileCalls++
        events += "service.profile"
        if (id in failProfileIds) error("profile unavailable")
        return UserDto(id, "profile-$profileCalls")
    }

    override suspend fun rename(id: String, name: String): UserDto {
        renameCalls++
        events += "service.rename"
        if (failRename) error("rename failed")
        return UserDto(id, name)
    }
}

/** 组合生成包装类、运行期与记录替身的测试夹具。 */
private class ProfileFixture {
    val events = mutableListOf<String>()
    val sink = EventAuditSink(events)
    val rate = EventRateLimits(events)
    val database = EventDatabase(events)
    val service = DemoProfiles(events)
    val runtime = DeclarativeRuntime(database, DeclarativeCache(), rate, AuditLog(sink))
    val wrapper = DeclarativeProfileQueries(runtime, service, JsonCacheCodec(UserDto.serializer()))
}

private fun profileContext(subject: String, admin: Boolean = false): RequestContext = RequestContext(
    requestId = "request-1",
    traceId = "trace-1",
    principal = Principal(subject, roles = if (admin) setOf("admin") else emptySet()),
    procedure = "demo.profile",
)

/** 验证生成包装类的实际调用顺序、缓存隔离、提交后失效、限流与审计行为。 */
class DeclarativeProfileQueriesTest {
    @Test
    fun cachesProfilePerUserAndAuditsOnlySuccessfulLoads() = runTest {
        val fixture = ProfileFixture()
        withRequestContext(profileContext("user-1")) {
            val first = fixture.wrapper.profile("user-1")
            assertEquals("profile-1", first.username)
            assertEquals(listOf("rate", "service.profile", "audit.success"), fixture.events.toList())
            fixture.events.clear()
            val second = fixture.wrapper.profile("user-1")
            assertEquals(first, second)
            assertEquals(listOf("rate"), fixture.events.toList())
            assertEquals(1, fixture.service.profileCalls)
            val event = fixture.sink.records.single()
            assertEquals("user.profile", event.action)
            assertEquals("user", event.targetType)
            assertNull(event.targetId)
            assertEquals("user-1", event.actor)
        }
        val firstKey = fixture.rate.keys.first()
        withRequestContext(profileContext("user-2")) {
            fixture.wrapper.profile("user-2")
        }
        assertEquals(2, fixture.service.profileCalls)
        assertTrue(fixture.rate.keys.last() != firstKey)
        assertTrue("user-1" in firstKey)
    }

    @Test
    fun authorizationFailureSkipsDatabaseServiceAndCacheEviction() = runTest {
        val fixture = ProfileFixture()
        withRequestContext(profileContext("user-1")) {
            fixture.wrapper.profile("user-1")
            fixture.events.clear()
            val failure = assertFailsWith<RpcFailure> { fixture.wrapper.rename("user-1", "new") }
            assertEquals(RpcError.FORBIDDEN, failure.error)
            assertTrue(fixture.events.isEmpty())
            assertEquals(0, fixture.service.renameCalls)
            val cached = fixture.wrapper.profile("user-1")
            assertEquals("profile-1", cached.username)
            assertEquals(1, fixture.service.profileCalls)
            assertEquals(listOf("rate"), fixture.events.toList())
        }
    }

    @Test
    fun commitEvictsAndRollbackPreservesCachedProfile() = runTest {
        val fixture = ProfileFixture()
        withRequestContext(profileContext("user-1", admin = true)) {
            fixture.wrapper.profile("user-1")
            fixture.events.clear()
            fixture.wrapper.rename("user-1", "new")
            assertEquals(listOf("tx.begin", "service.rename", "tx.commit"), fixture.events.toList())
            assertEquals(1, fixture.service.renameCalls)
            fixture.events.clear()
            val reloaded = fixture.wrapper.profile("user-1")
            assertEquals("profile-2", reloaded.username)
            assertEquals(2, fixture.service.profileCalls)
            assertEquals(listOf("rate", "service.profile", "audit.success"), fixture.events.toList())
            fixture.events.clear()
            fixture.service.failRename = true
            assertFailsWith<IllegalStateException> { fixture.wrapper.rename("user-1", "broken") }
            assertEquals(listOf("tx.begin", "service.rename", "tx.rollback"), fixture.events.toList())
            fixture.events.clear()
            fixture.wrapper.profile("user-1")
            assertEquals(2, fixture.service.profileCalls)
            assertEquals(listOf("rate"), fixture.events.toList())
        }
    }

    @Test
    fun rateLimitRejectsBeforeCacheHitAndUsesStableError() = runTest {
        val fixture = ProfileFixture()
        withRequestContext(profileContext("rate-user")) {
            val first = fixture.wrapper.profile("rate-user")
            repeat(4) { assertEquals(first, fixture.wrapper.profile("rate-user")) }
            assertEquals(1, fixture.service.profileCalls)
            val failure = assertFailsWith<RpcFailure> { fixture.wrapper.profile("rate-user") }
            assertEquals(RpcError.RATE_LIMITED, failure.error)
            assertEquals(1, fixture.service.profileCalls)
        }
    }

    @Test
    fun failureIsAuditedWithoutCachingTheRetry() = runTest {
        val fixture = ProfileFixture()
        withRequestContext(profileContext("bad-user")) {
            fixture.service.failProfileIds = setOf("bad")
            assertFailsWith<IllegalStateException> { fixture.wrapper.profile("bad") }
            val failed = fixture.sink.records.last()
            assertEquals(AuditResult.FAILURE, failed.result)
            assertEquals("user.profile", failed.action)
            assertEquals("user", failed.targetType)
            assertEquals("bad-user", failed.actor)
            assertNull(failed.targetId)
            fixture.service.failProfileIds = emptySet()
            val ok = fixture.wrapper.profile("bad")
            assertEquals("profile-2", ok.username)
            assertEquals(AuditResult.SUCCESS, fixture.sink.records.last().result)
            assertEquals(2, fixture.service.profileCalls)
        }
    }
}
