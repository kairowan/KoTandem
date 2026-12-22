package io.kotandem.feature.user.service.usecase

import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.feature.user.contract.dto.UserDto
import io.kotandem.feature.user.contract.request.UpdateUserRequest
import io.kotandem.feature.user.service.repository.InMemoryUsers
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Project Name: KoTandem
 * Class Name: UserServiceTest
 * Description: 验证跨用户访问和非法改名都不能修改已有资料。
 */
class UserServiceTest {
    private val users = InMemoryUsers(listOf(UserDto("1", "Ada"), UserDto("2", "Bob")))
    private val service = UserService("1", users)

    @Test
    fun rejectsAccessToAnotherUser() = runTest {
        assertEquals(RpcError.FORBIDDEN, assertFailsWith<RpcFailure> { service.getUser("2") }.error)
        val failure = assertFailsWith<RpcFailure> { service.updateUser("2", UpdateUserRequest("Other")) }
        assertEquals(RpcError.FORBIDDEN, failure.error)
        assertEquals("Bob", users.find("2")?.username)
    }

    @Test
    fun subscriptionChecksOwnershipAndResetsExpiredCursors() = runTest {
        assertEquals(RpcError.FORBIDDEN, assertFailsWith<RpcFailure> { service.nextUser("2", 0) }.error)
        val first = checkNotNull(service.nextUser("1", null))
        assertEquals(true, first.snapshot)
        assertEquals(null, service.nextUser("1", first.revision))
        repeat(129) { service.updateUser("1", UpdateUserRequest("name$it")) }
        val reset = checkNotNull(service.nextUser("1", 0))
        assertEquals(true, reset.snapshot)
        assertEquals("name128", reset.value.username)
        val replay = checkNotNull(service.nextUser("1", 1))
        assertEquals(false, replay.snapshot)
        assertEquals("name1", replay.value.username)
        assertEquals(reset, service.nextUser("1", Long.MAX_VALUE))
    }

    @Test
    fun invalidInputLeavesPreviousValueIntact() = runTest {
        for (name in listOf("", " ", "A\nB", "A".repeat(41))) {
            val failure = assertFailsWith<RpcFailure> { service.updateUser("1", UpdateUserRequest(name)) }
            assertEquals(RpcError.INVALID_REQUEST, failure.error)
        }
        assertEquals("Ada", service.getUser("1").username)
    }
}
