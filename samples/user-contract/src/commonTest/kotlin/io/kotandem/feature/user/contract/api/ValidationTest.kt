package io.kotandem.feature.user.contract.api

import io.kotandem.contract.validation.FieldViolation
import io.kotandem.feature.user.contract.request.Credentials
import io.kotandem.feature.user.contract.request.GetUser
import io.kotandem.feature.user.contract.request.Login
import io.kotandem.feature.user.contract.request.Refresh
import io.kotandem.feature.user.contract.request.RefreshGrant
import io.kotandem.feature.user.contract.request.UpdateUser
import io.kotandem.feature.user.contract.request.UpdateUserRequest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Project Name: KoTandem
 * Class Name: ValidationTest
 * Description: 验证生成的请求校验器覆盖直接参数、嵌套 DTO 及稳定的字段路径。
 */
class ValidationTest {
    @Test
    fun generatedValidatorChecksNestedUsername() {
        val validator = checkNotNull(updateUserMethod.policy.validator)
        assertEquals(emptyList(), validator.validate(UpdateUser("user", UpdateUserRequest("Ada"))))
        assertEquals(
            listOf(
                FieldViolation("request.username", "not_blank"),
                FieldViolation("request.username", "length"),
            ),
            validator.validate(UpdateUser("user", UpdateUserRequest(""))),
        )
        assertEquals(
            listOf(FieldViolation("request.username", "length")),
            validator.validate(UpdateUser("user", UpdateUserRequest("A".repeat(41)))),
        )
        assertEquals(
            listOf(FieldViolation("request.username", "no_control_characters")),
            validator.validate(UpdateUser("user", UpdateUserRequest("A\nB"))),
        )
        assertEquals(
            listOf(FieldViolation("request.username", "trimmed")),
            validator.validate(UpdateUser("user", UpdateUserRequest(" Ada "))),
        )
    }

    @Test
    fun generatedValidatorChecksDirectParameter() {
        val validator = checkNotNull(getUserMethod.policy.validator)
        assertEquals(emptyList(), validator.validate(GetUser("user")))
        assertEquals(
            listOf(FieldViolation("id", "not_blank"), FieldViolation("id", "length")),
            validator.validate(GetUser("")),
        )
    }

    @Test
    fun generatedValidatorChecksLoginPatternAndRefreshToken() {
        val login = checkNotNull(loginMethod.policy.validator)
        assertEquals(emptyList(), login.validate(Login(Credentials("alice", "secret"))))
        assertEquals(
            listOf(
                FieldViolation("credentials.login", "not_blank"),
                FieldViolation("credentials.login", "matches"),
            ),
            login.validate(Login(Credentials("", "secret"))),
        )
        val refresh = checkNotNull(refreshMethod.policy.validator)
        assertEquals(emptyList(), refresh.validate(Refresh(RefreshGrant("0".repeat(64)))))
        assertEquals(
            listOf(
                FieldViolation("grant.refreshToken", "length"),
                FieldViolation("grant.refreshToken", "matches"),
            ),
            refresh.validate(Refresh(RefreshGrant("x"))),
        )
    }
}
