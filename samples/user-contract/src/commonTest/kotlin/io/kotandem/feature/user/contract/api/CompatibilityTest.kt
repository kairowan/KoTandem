package io.kotandem.feature.user.contract.api

import io.kotandem.contract.codec.requestJson
import io.kotandem.contract.codec.responseJson
import io.kotandem.feature.user.contract.dto.UserDto
import kotlinx.serialization.SerializationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Project Name: KoTandem
 * Class Name: CompatibilityTest
 * Description: 回放历史响应和未来字段，保证写请求依然严格校验。
 */
class CompatibilityTest {
    @Test
    fun missingAndAdditionalResponseFieldsAreCompatible() {
        val user = UserDto("1", "Ada")
        for (json in listOf(
            """{"id":"1","username":"Ada"}""",
            """{"id":"1","username":"Ada","future":true}""",
        )) {
            assertEquals(user, responseJson.decodeFromString(getUserMethod.output, json))
        }
    }

    @Test
    fun nestedPrivilegeFieldsAreRejected() {
        assertFailsWith<SerializationException> {
            requestJson.decodeFromString(updateUserMethod.input,
                """{"id":"1","request":{"username":"Ada","role":"admin"}}""")
        }
    }
}
