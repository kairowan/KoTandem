package io.kotandem.app.backend.bootstrap

import io.kotandem.app.backend.persistence.GeneratedUserRecords
import io.kotandem.app.backend.repository.PostgresIdempotency
import io.kotandem.app.backend.repository.PostgresUsers
import io.kotandem.contract.codec.responseJson
import io.kotandem.data.pool.ConnectionPool
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.transaction.Isolation
import io.kotandem.data.transaction.SqlConnection
import io.kotandem.feature.user.contract.dto.UserDto
import io.kotandem.server.transport.IdempotencyRequest
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Project Name: KoTandem
 * Class Name: ProfileTransactionTest
 * Description: 检查普通改名经过幂等仓储和生成绑定后，仍逐条匹配独立审核的复用清单。
 */
class ProfileTransactionTest {
    @Test
    fun generatedRenameMatchesReviewedTransaction() = runTest {
        val commands = mutableListOf<String>()
        val encoded = """{"id":"u","username":"Ada"}"""
        val responses = mutableListOf<String?>()
        val db = ConnectionPool(1, StandardTestDispatcher(testScheduler)) {
            object : SqlConnection {
                override fun begin() = error("Expected explicit isolation")
                override fun begin(isolation: Isolation) = assertEquals(Isolation.READ_COMMITTED, isolation)
                override fun query(sql: String, parameters: List<String?>) = error("Expected fetch")
                override fun fetch(sql: String, parameters: List<String?>): SqlResult {
                    commands.add(sql)
                    return when (commands.size) {
                        1 -> SqlResult(listOf("request_body", "response_body", "expired"), emptyList())
                        2 -> if (parameters.size == 2) {
                            SqlResult(listOf("id", "username", "avatar"), listOf(listOf("u", parameters[0], null)))
                        } else {
                            val expected = listOf("Ada", "u", "v1.user.update", "key", "body", encoded, "86400000", "org")
                            assertEquals(expected, parameters)
                            SqlResult(listOf("id", "username", "avatar", "saved"), listOf(listOf("u", "Ada", null, "t")))
                        }
                        else -> {
                            responses.add(parameters[4])
                            SqlResult(emptyList(), emptyList())
                        }
                    }
                }
                override fun commit() = Unit
                override fun rollback() = Unit
                override fun close() = Unit
            }
        }
        try {
            val users = PostgresUsers(db, GeneratedUserRecords(db))
            val store = PostgresIdempotency(db, writes = null, combinedLookup = true, combineRename = true)
            val request = IdempotencyRequest("v1.user.update", "u", "key", "org")
            val response = store.execute(request, "body") {
                responseJson.encodeToString(UserDto.serializer(), checkNotNull(users.rename("u", "Ada", null)))
            }
            assertEquals(encoded, response.body)
            assertEquals(combinedProfileTransaction, commands)
            commands.clear()
            store.execute(request, "body") {
                checkNotNull(users.rename("u", "Ada", null))
                "changed"
            }
            assertEquals("changed", responses.single())
            assertEquals(3, commands.size)
            commands.clear()
            val ordinary = PostgresIdempotency(db, writes = null, combinedLookup = true)
            ordinary.execute(request, "body") { checkNotNull(users.rename("u", "Ada", null)).username }
            assertEquals(profileTransaction, commands)
        } finally {
            db.close()
        }
    }
}
