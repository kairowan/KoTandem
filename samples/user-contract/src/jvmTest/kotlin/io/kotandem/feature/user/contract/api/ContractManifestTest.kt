package io.kotandem.feature.user.contract.api

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: ContractManifestTest
 * Description: 验证协议检查可识别跨接口冲突、字段变化、授权和订阅帧变化。
 */
class ContractManifestTest {
    private val user = listOf(UserApi::class.java.name, "")
    private val baseline = contractManifest(listOf(user))

    @Test
    fun checksPublishedFieldsAndModes() {
        for (key in listOf("v1.user.get", "v1.user.update/input/request/username", "delivery/revision")) {
            assertTrue(key in baseline)
            assertTrue(incompatibilities(baseline, baseline - key).isNotEmpty())
            assertTrue(incompatibilities(baseline, baseline + (key to "changed")).isNotEmpty())
        }
        for (key in listOf("v1.user.get/input/extra", "v1.user.get/output/extra", "ack/extra")) {
            assertTrue(incompatibilities(baseline, baseline + (key to "STRING")).isNotEmpty())
        }
        val input = baseline + ("v1.user.get/input/output" to "CLASS")
        val changed = input + ("v1.user.get/input/output/new" to "STRING optional")
        assertTrue(incompatibilities(input, changed).isNotEmpty())
        assertFailsWith<IllegalStateException> { contractManifest(listOf(user, user)) }
    }

    @Test
    fun allowsNewRoutesAndOptionalResponseFields() {
        val extended = contractManifest(listOf(user, listOf(UserUpdates::class.java.name, "")))
        val earlier = baseline - "v1.user.get/output/avatar"
        assertTrue(incompatibilities(earlier, extended).isEmpty())
    }
}
