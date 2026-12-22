package io.kotandem.core.audit

import io.kotandem.core.context.Principal
import io.kotandem.core.context.RequestContext
import io.kotandem.core.context.withRequestContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest

/**
 * Project Name: KoTandem
 * Class Name: AuditTest
 * Description: 验证审计事件只补充服务端上下文，并拒绝不安全或空的动作字段。
 */
class AuditTest {
    @Test
    fun auditRecordUsesVerifiedContextAndNeverNeedsSecrets() = runTest {
        val events = mutableListOf<AuditEvent>()
        val audit = AuditLog { events.add(it) }
        val context = RequestContext("request-1", "trace-1", Principal("user-7"), "v1.admin.revoke")
        withRequestContext(context) {
            audit.record("session.revoke", AuditResult.SUCCESS, "session", "session-2")
        }
        assertEquals(
            AuditEvent(
                action = "session.revoke",
                result = AuditResult.SUCCESS,
                actor = "user-7",
                targetType = "session",
                targetId = "session-2",
                requestId = "request-1",
                traceId = "trace-1",
            ),
            events.single(),
        )
        audit.record("config.read", AuditResult.DENIED)
        assertEquals(null, events.last().actor)
        assertEquals(null, events.last().requestId)
    }

    @Test
    fun invalidAuditFieldNamesFailBeforeTheyReachASink() {
        assertFailsWith<IllegalArgumentException> {
            AuditEvent("bad action\n", AuditResult.SUCCESS)
        }
        assertFailsWith<IllegalArgumentException> {
            AuditEvent("valid.action", AuditResult.SUCCESS, targetId = "value\nmore")
        }
    }
}
