package io.kotandem.data.repository

import io.kotandem.data.dialect.PostgresDialect
import io.kotandem.data.dialect.SqlDialect
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.transaction.SqlSession

/**
 * Project Name: KoTandem
 * Class Name: RecordingSession
 * Description: 记录仓储测试发出的 SQL 与绑定参数，并按回调返回命名查询结果。
 */
internal class RecordingSession(override val dialect: SqlDialect = PostgresDialect) : SqlSession {
    val calls = mutableListOf<Pair<String, List<String?>>>()
    var onFetch: (String, List<String?>) -> SqlResult = { _, _ -> SqlResult(emptyList(), emptyList()) }
    var onQuery: (String, List<String?>) -> List<List<String?>> = { _, _ -> error("Expected fetch") }
    var onExecute: (String, List<String?>) -> Int = { _, _ -> 1 }

    override suspend fun fetch(sql: String, vararg parameters: SqlParameter): SqlResult {
        val values = parameters.map { it.encoded }
        calls.add(sql to values)
        return onFetch(sql, values)
    }

    override suspend fun query(sql: String, vararg parameters: String?): List<List<String?>> {
        val values = parameters.toList()
        calls.add(sql to values)
        return onQuery(sql, values)
    }

    override suspend fun execute(sql: String, vararg parameters: SqlParameter): Int {
        val values = parameters.map { it.encoded }
        calls.add(sql to values)
        return onExecute(sql, values)
    }
}
