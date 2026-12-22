package io.kotandem.data.dialect

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: SqlDialectTest
 * Description: 核对三种方言的占位符、标识符引用、分页、时间表达式和能力差异。
 */
class SqlDialectTest {
    @Test
    fun dialectsUseTheirNativePlaceholdersAndQuotes() {
        assertEquals("\$1", PostgresDialect.placeholder(1))
        assertEquals("?", MySqlDialect.placeholder(1))
        assertEquals("?", SqliteDialect.placeholder(1))
        assertEquals("\"a\"\"b\"", PostgresDialect.quoteIdentifier("a\"b"))
        assertEquals("`a``b`", MySqlDialect.quoteIdentifier("a`b"))
        assertEquals("\"a\"\"b\"", SqliteDialect.quoteIdentifier("a\"b"))
        assertEquals("LIMIT 10 OFFSET 20", PostgresDialect.pagination(10, 20))
        assertFailsWith<IllegalArgumentException> { SqliteDialect.pagination(-1, 0) }
        assertTrue(PostgresDialect.currentTimestampMillis().isNotBlank())
        assertTrue(MySqlDialect.currentTimestampMillis().isNotBlank())
        assertTrue(SqliteDialect.currentTimestampMillis().isNotBlank())
    }

    @Test
    fun capabilitiesDescribeRealDifferencesBetweenAdapters() {
        assertTrue(PostgresDialect.capabilities.supportsReturning)
        assertTrue(PostgresDialect.capabilities.supportsAdvisoryLock)
        assertTrue(PostgresDialect.capabilities.supportsNotifications)
        assertFalse(MySqlDialect.capabilities.supportsReturning)
        assertFalse(MySqlDialect.capabilities.supportsNotifications)
        assertTrue(SqliteDialect.capabilities.supportsReturning)
        assertFalse(SqliteDialect.capabilities.supportsNotifications)
        assertFalse(SqliteDialect.capabilities.supportsAdvisoryLock)
    }
}
