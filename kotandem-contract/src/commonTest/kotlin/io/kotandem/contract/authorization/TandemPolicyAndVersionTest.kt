package io.kotandem.contract.authorization

import io.kotandem.contract.error.BusinessException
import io.kotandem.contract.version.FeatureFlagSnapshot
import io.kotandem.contract.version.SemanticVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: TandemPolicyAndVersionTest
 * Description: 验证端云同构策略组合与强制执行，以及语义化版本比较与功能开关快照读取。
 */
class TandemPolicyAndVersionTest {
    /**
     * Project Name: KoTandem
     * Class Name: OrderView
     * Description: 模拟供同构业务策略评估的订单视图。
     */
    private data class OrderView(val status: String, val ownerId: String, val actorId: String)

    @Test
    fun evaluatesComposesAndEnforcesSharedPolicies() {
        val isOwner = tandemPolicy<OrderView>("not_order_owner", status = 403) { it.ownerId == it.actorId }
        val isPending = tandemPolicy<OrderView>("order_already_shipped", status = 409) { it.status == "pending" }
        val canCancel = isOwner and isPending

        val ok = canCancel.evaluate(OrderView("pending", "u1", "u1"))
        assertTrue(ok.allowed)
        assertNull(ok.denialCode)
        canCancel.enforce(OrderView("pending", "u1", "u1"))

        val shipped = canCancel.evaluate(OrderView("shipped", "u1", "u1"))
        assertFalse(shipped.allowed)
        assertEquals("order_already_shipped", shipped.denialCode)
        val failure = assertFailsWith<BusinessException> { canCancel.enforce(OrderView("shipped", "u1", "u1")) }
        assertEquals("order_already_shipped", failure.businessError.code)
        assertEquals(409, failure.businessError.status)

        val adminBypass = canCancel or tandemPolicy("not_admin") { it.actorId == "admin" }
        assertTrue(adminBypass.evaluate(OrderView("shipped", "u1", "admin")).allowed)
    }

    @Test
    fun parsesAndComparesSemanticVersionsAndFlags() {
        assertTrue(SemanticVersion.parse("1.2.3") < SemanticVersion.parse("1.10.0"))
        assertTrue(SemanticVersion.parse("2.0.0") > SemanticVersion.parse("1.99.99"))
        assertNull(SemanticVersion.parseOrNull("1.2"))
        assertNull(SemanticVersion.parseOrNull("1.2.beta"))

        val flags = FeatureFlagSnapshot(
            revision = 3L,
            flags = mapOf("checkout_v2" to true),
            variants = mapOf("banner" to "spring"),
        )
        assertTrue(flags.isEnabled("checkout_v2"))
        assertFalse(flags.isEnabled("missing"))
        assertEquals("spring", flags.variant("banner"))
    }
}
