package io.kotandem.core.context

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.seconds

/**
 * Project Name: KoTandem
 * Class Name: TenantContextTest
 * Description: 验证租户上下文传播、嵌套恢复、标识校验及与 RequestContext 的同步。
 */
class TenantContextTest {
    @Test
    fun tenantPropagatesToChildrenAndNestedScopesRestore() = runTest {
        assertNull(tenantContextOrNull())
        assertNull(currentTenantOrNull())
        assertFailsWith<IllegalStateException> { currentTenant() }
        val acme = TenantId.parse("acme-1.eu")
        withTenant(acme) {
            assertEquals(acme, currentTenant())
            assertEquals(acme, currentTenantOrNull())
            assertEquals(acme, tenantContextOrNull()?.tenantId)
            assertEquals(acme, async { currentTenant() }.await())
            withTenant("beta") {
                assertEquals("beta", currentTenant().value)
                assertEquals("beta", async { currentTenant().value }.await())
                withTenant(TenantId.parse("gamma")) {
                    assertEquals("gamma", currentTenant().value)
                }
                assertEquals("beta", currentTenant().value)
            }
            assertEquals(acme, currentTenant())
        }
        assertNull(tenantContextOrNull())
        assertNull(currentTenantOrNull())
        assertFailsWith<IllegalStateException> { currentTenant() }
    }

    @Test
    fun tenantIdsAcceptOnlyBoundedVisibleAscii() {
        assertTrue(TenantId.isValid("acme-1.eu"))
        assertTrue(TenantId.isValid("A".repeat(64)))
        val invalid = listOf(
            "",
            " ",
            "acme corp",
            "acme\n",
            "acme\u0000x",
            ".acme",
            "-acme",
            "acme/1",
            "acme:1",
            "租户",
            "A".repeat(65),
            "acme\t",
        )
        for (value in invalid) {
            assertFalse(TenantId.isValid(value), value)
            val failure = assertFailsWith<IllegalArgumentException> { TenantId.parse(value) }
            assertEquals("Invalid tenant ID", failure.message)
        }
        assertEquals("acme", TenantId.parse("acme").value)
        assertFailsWith<IllegalArgumentException> {
            RequestContext("request", "trace", null, "v1.test", null, "bad\nid")
        }
        assertEquals(
            "acme",
            RequestContext("request", "trace", null, "v1.test", null, "acme").tenantId,
        )
    }

    @Test
    fun requestContextAndTenantContextStayAligned() = runTest {
        val request = RequestContext("request-1", "trace-1", Principal("subject"), "v1.test.read")
        assertNull(request.tenantId)
        withRequestContext(request) {
            assertSame(request, currentRequestContext())
            assertNull(currentTenantOrNull())
            withTenant("acme") {
                val scoped = currentRequestContext()
                assertEquals("acme", scoped.tenantId)
                assertEquals("request-1", scoped.requestId)
                assertEquals("subject", scoped.principal?.subject)
                assertEquals("acme", currentTenant().value)
                assertEquals("acme", tenantContextOrNull()?.tenantId?.value)
                withRequestContext(scoped.withTenantId("beta")) {
                    assertEquals("beta", currentTenant().value)
                    assertEquals("beta", currentRequestContext().tenantId)
                }
                assertEquals("acme", currentRequestContext().tenantId)
                assertEquals("acme", currentTenant().value)
            }
            assertNull(currentRequestContext().tenantId)
            assertNull(currentTenantOrNull())
            assertSame(request, currentRequestContext())
        }
        assertNull(requestContextOrNull())
        assertNull(tenantContextOrNull())
    }

    @Test
    fun requestContextAdoptsActiveTenantAndExplicitTenantWins() = runTest {
        withTenant("acme") {
            val request = RequestContext("request-1", "trace-1", procedure = "v1.test.read")
            withRequestContext(request) {
                assertEquals("acme", currentRequestContext().tenantId)
                assertEquals("acme", currentTenant().value)
                assertEquals("request-1", currentRequestContext().requestId)
            }
            assertNull(requestContextOrNull())
            assertEquals("acme", currentTenant().value)
            withRequestContext(request.withTenantId("globex")) {
                assertEquals("globex", currentTenant().value)
                assertEquals("globex", currentRequestContext().tenantId)
                assertEquals("globex", tenantContextOrNull()?.tenantId?.value)
            }
            assertEquals("acme", currentTenant().value)
        }
        assertNull(currentTenantOrNull())
    }

    @Test
    fun requestCopiesPreserveTenantAndConflictingRawElementsFailExplicitly() = runTest {
        val request = RequestContext("request", "trace", null, "v1.test", null, "acme")
        val actor = Principal("subject")
        assertEquals("acme", request.withPrincipal(actor).tenantId)
        assertEquals("acme", request.withTimeout(1.seconds).tenantId)
        assertSame(actor, request.withPrincipal(actor).principal)
        assertNull(request.withTenantId(null).tenantId)
        assertEquals("globex", request.withTenantId("globex").tenantId)

        val other = TenantContext(TenantId.parse("globex"))
        withContext(other + request) {
            assertFailsWith<IllegalStateException> { tenantContextOrNull() }
        }
    }
}
