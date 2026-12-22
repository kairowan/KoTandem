package io.kotandem.cache.redis.store

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: RespTest
 * Description: 验证 RESP 数组帧编码、二进制参数和 pipeline 命令拼接无需真实 Redis。
 */
class RespTest {
    @Test
    fun encodesStringArgumentsAsRespArray() {
        assertEquals(
            "*2\r\n$3\r\nGET\r\n$1\r\nk\r\n",
            encodeRespCommand("GET", "k").decodeToString(),
        )
    }

    @Test
    fun encodesBinaryArgumentsWithoutTextConversion() {
        val payload = byteArrayOf(0, 13, 10, -1)
        val expected = byteArrayOf(
            '*'.code.toByte(), '5'.code.toByte(), 13, 10,
            '$'.code.toByte(), '3'.code.toByte(), 13, 10, 'S'.code.toByte(), 'E'.code.toByte(), 'T'.code.toByte(), 13, 10,
            '$'.code.toByte(), '1'.code.toByte(), 13, 10, 'k'.code.toByte(), 13, 10,
            '$'.code.toByte(), '4'.code.toByte(), 13, 10,
        ) + payload + byteArrayOf(
            13, 10,
            '$'.code.toByte(), '2'.code.toByte(), 13, 10, 'E'.code.toByte(), 'X'.code.toByte(), 13, 10,
            '$'.code.toByte(), '1'.code.toByte(), 13, 10, '5'.code.toByte(), 13, 10,
        )
        assertContentEquals(expected, encodeRespCommand("SET", "k", payload, "EX", "5"))
    }

    @Test
    fun encodesPipelineCommandsInOrder() {
        val commands = listOf(listOf<Any>("GET", "a"), listOf<Any>("DEL", "b"), listOf<Any>("PING"))
        val expected = encodeRespCommand("GET", "a") +
            encodeRespCommand("DEL", "b") +
            encodeRespCommand("PING")
        assertContentEquals(expected, encodeRespCommands(commands))
        assertTrue(encodeRespCommands(emptyList()).isEmpty())
    }

    @Test
    fun rejectsUnsupportedArgumentTypes() {
        assertFailsWith<IllegalArgumentException> { encodeRespCommand("SET", "k", 42) }
    }
}
