package io.kotandem.data.repository

import io.kotandem.core.logging.SqlOperation
import io.kotandem.data.dialect.SqlDialect
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.transaction.SqlSession

/** 查询模式只保留首个操作词和去掉字面量后的结构指纹，不保存 SQL 原文或参数值。 */
data class QueryPattern(val operation: SqlOperation, val fingerprint: String)

/**
 * Project Name: KoTandem
 * Class Name: QuerySuggestion
 * Description: 表示同一个 SELECT 结构模式在当前事务内重复达到阈值，仅作为排查 N+1 的提示。
 */
data class QuerySuggestion(val pattern: QueryPattern, val count: Long)

/** 一个事务诊断范围内按查询模式累计的不可变计数快照。 */
class QuerySnapshot internal constructor(private val counts: Map<QueryPattern, Long>) {
    /** 已记录的 fetch 与 query 调用总数。 */
    val total: Long = counts.values.sum()

    /** 按模式计数；映射是快照副本，不随之后的查询变化。 */
    val patterns: Map<QueryPattern, Long> = counts.toMap()

    /** 返回指定模式的执行次数，未出现时为 0。 */
    fun count(pattern: QueryPattern): Long = counts[pattern] ?: 0

    /**
     * 返回累计次数不低于 [threshold] 的 SELECT 模式，按次数从多到少、指纹升序排列。
     *
     * 阈值必须为正数，默认 5。结果只含模式与次数，不含 SQL 原文或参数；这是启发式提示，
     * 批量键读取按分片发出的同结构语句也可能命中，需要结合调用点判断，且不改变计数。
     */
    fun suggestions(threshold: Long = DEFAULT_N_PLUS_ONE_THRESHOLD): List<QuerySuggestion> {
        require(threshold > 0) { "Invalid suggestion threshold" }
        return patterns.entries
            .filter { it.key.operation == SqlOperation.SELECT && it.value >= threshold }
            .sortedWith(compareByDescending<Map.Entry<QueryPattern, Long>> { it.value }.thenBy { it.key.fingerprint })
            .map { QuerySuggestion(it.key, it.value) }
    }
}

private const val DEFAULT_N_PLUS_ONE_THRESHOLD = 5L

/**
 * 包装一个事务内的 [SqlSession]，按规范化查询模式累计调用次数，用于识别 N+1 查询。
 *
 * 只保存模式计数，不保存 SQL 原文、字面量或参数值，也不接入或修改 SqlTelemetry。
 * 同一个事务内的查询需要通过同一个实例执行，并在事务内调用 [snapshot]；
 * 实例绑定该会话，不能跨事务或跨协程共享。每次调用 fetch 或 query 在交给底层驱动前计数。
 */
class QueryDiagnostics(private val session: SqlSession) : SqlSession {
    override val dialect: SqlDialect get() = session.dialect

    private val counts = mutableMapOf<QueryPattern, Long>()

    /** 返回当前累计结果；之后的查询不会修改已经返回的快照。 */
    fun snapshot(): QuerySnapshot = QuerySnapshot(counts.toMap())

    /** 基于当前计数返回 [QuerySnapshot.suggestions] 的重复 SELECT 阈值提示，不改变累计状态。 */
    fun suggestions(threshold: Long = DEFAULT_N_PLUS_ONE_THRESHOLD): List<QuerySuggestion> =
        snapshot().suggestions(threshold)

    /** 计数后转发命名结果查询。 */
    override suspend fun fetch(sql: String, vararg parameters: SqlParameter): SqlResult {
        record(sql)
        return session.fetch(sql, *parameters)
    }

    /** 计数后转发文本结果查询，参数值只交给底层会话。 */
    override suspend fun query(sql: String, vararg parameters: String?): List<List<String?>> {
        record(sql)
        return session.query(sql, *parameters)
    }

    /** 计数后转发无行集写入。 */
    override suspend fun execute(sql: String, vararg parameters: SqlParameter): Int {
        record(sql)
        return session.execute(sql, *parameters)
    }

    override suspend fun afterCommit(action: suspend () -> Unit): Unit = session.afterCommit(action)

    private fun record(sql: String) {
        val pattern = QueryPattern(operationOf(sql), fingerprint(sql))
        counts[pattern] = (counts[pattern] ?: 0) + 1
    }
}

private const val FNV_OFFSET = 14695981039346656037uL
private const val FNV_PRIME = 1099511628211uL

private fun operationOf(sql: String): SqlOperation {
    val start = sql.indexOfFirst { !it.isWhitespace() }
    if (start < 0) return SqlOperation.OTHER
    var end = start
    while (end < sql.length && sql[end].isLetter()) end++
    return when (sql.substring(start, end).uppercase()) {
        "SELECT" -> SqlOperation.SELECT
        "INSERT" -> SqlOperation.INSERT
        "UPDATE" -> SqlOperation.UPDATE
        "DELETE" -> SqlOperation.DELETE
        "WITH" -> SqlOperation.WITH
        else -> SqlOperation.OTHER
    }
}

/** 把字面量和绑定占位符替换为问号并合并连续列表，避免值变化改变模式。 */
private fun canonical(sql: String): String {
    val text = StringBuilder(sql.length)
    var index = 0
    while (index < sql.length) {
        val char = sql[index]
        when {
            char.isWhitespace() -> {
                if (text.isNotEmpty() && text.last() != ' ') text.append(' ')
                index++
            }
            char == '\'' -> {
                index++
                while (index < sql.length) {
                    if (sql[index] == '\'') {
                        if (index + 1 < sql.length && sql[index + 1] == '\'') {
                            index += 2
                        } else {
                            index++
                            break
                        }
                    } else {
                        index++
                    }
                }
                text.appendBinding()
            }
            char == '"' -> {
                text.append(char)
                index++
                while (index < sql.length) {
                    val quoted = sql[index]
                    text.append(quoted)
                    index++
                    if (quoted == '"') {
                        if (index < sql.length && sql[index] == '"') {
                            text.append('"')
                            index++
                        } else {
                            break
                        }
                    }
                }
            }
            char == '$' && index + 1 < sql.length && sql[index + 1].isDigit() -> {
                index++
                while (index < sql.length && sql[index].isDigit()) index++
                text.appendBinding()
            }
            char.isLetter() || char == '_' -> {
                val start = index
                while (index < sql.length && (sql[index].isLetterOrDigit() || sql[index] == '_')) index++
                text.append(sql.substring(start, index).uppercase())
            }
            char == '?' -> {
                text.appendBinding()
                index++
            }
            char.isDigit() -> {
                index++
                while (index < sql.length && (sql[index].isDigit() || sql[index] == '.')) index++
                text.appendBinding()
            }
            else -> {
                text.append(char)
                index++
            }
        }
    }
    return text.toString().trim()
}

/** 空白已折叠成单个空格，只检查上一个占位符，避免长 IN 列表触发正则递归。 */
private fun StringBuilder.appendBinding() {
    var previous = lastIndex
    if (getOrNull(previous) == ' ') previous--
    if (getOrNull(previous) == ',') {
        previous--
        if (getOrNull(previous) == ' ') previous--
        if (getOrNull(previous) == '?') {
            setLength(previous + 1)
            return
        }
    }
    append('?')
}

private fun fingerprint(sql: String): String {
    var hash = FNV_OFFSET
    for (char in canonical(sql)) {
        hash = (hash xor char.code.toULong()) * FNV_PRIME
    }
    val digits = "0123456789abcdef"
    val result = CharArray(16)
    var value = hash
    for (position in result.indices.reversed()) {
        result[position] = digits[(value and 15uL).toInt()]
        value = value shr 4
    }
    return result.concatToString()
}
