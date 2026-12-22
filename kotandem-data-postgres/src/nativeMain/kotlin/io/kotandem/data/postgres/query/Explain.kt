package io.kotandem.data.postgres.query

import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.Propagation

private const val DEFAULT_MAX_PLAN_BYTES = 256 * 1024
private const val DEFAULT_MAX_PLAN_NODES = 512
private const val MAX_PLAN_DEPTH = 64
private const val MAX_JSON_DEPTH = 64
private const val MAX_NODE_TYPE_LENGTH = 128

private val BUFFER_KEYS = listOf(
    "Shared Hit Blocks", "Shared Read Blocks", "Shared Dirtied Blocks", "Shared Written Blocks",
    "Local Hit Blocks", "Local Read Blocks", "Local Dirtied Blocks", "Local Written Blocks",
    "Temp Read Blocks", "Temp Written Blocks",
)

/** 一次只读 EXPLAIN 的脱敏结果；只保存计划节点和总耗时，不回传 SQL、绑定参数、关系名或过滤条件。 */
class QueryPlan(
    val nodes: List<QueryPlanNode>,
    val planningMillis: Double?,
    val executionMillis: Double?,
    val analyzed: Boolean,
)

/** 一个执行计划节点的公开字段；未请求 ANALYZE 时实际耗时和实际行数为 null。 */
class QueryPlanNode(
    val depth: Int,
    val nodeType: String,
    val startupCost: Double?,
    val totalCost: Double?,
    val planRows: Double?,
    val actualStartupMillis: Double?,
    val actualTotalMillis: Double?,
    val actualRows: Double?,
    val actualLoops: Double?,
    val buffers: QueryPlanBuffers?,
)

/** EXPLAIN ANALYZE 的缓冲区计数；只在请求 ANALYZE 与 BUFFERS 且服务器返回时非空。 */
class QueryPlanBuffers(
    val sharedHitBlocks: Long,
    val sharedReadBlocks: Long,
    val sharedDirtiedBlocks: Long,
    val sharedWrittenBlocks: Long,
    val localHitBlocks: Long,
    val localReadBlocks: Long,
    val localDirtiedBlocks: Long,
    val localWrittenBlocks: Long,
    val tempReadBlocks: Long,
    val tempWrittenBlocks: Long,
)

/**
 * 在 PostgreSQL 上执行一条只读、参数化的执行计划诊断，并返回只含白名单字段的 [QueryPlan]。
 *
 * [sql] 必须是可信应用代码提供的单条只读查询（以 SELECT、WITH、VALUES 或 TABLE 开头），外部值用
 * [parameters] 绑定，禁止拼接；多语句和 DML/DDL 会在访问数据库前被拒绝。函数总是通过
 * [Propagation.REQUIRES_NEW] 新开事务和连接，调用方正在使用的事务不会被加入、修改或回滚；随后先
 * 执行 `SET TRANSACTION READ ONLY`，所以即使 [analyze] 为 true，也不会执行写语句。注意
 * ANALYZE 会真实执行查询，可信查询中的易失函数仍可能产生除表写入以外的副作用；只对审核过的
 * 查询启用。权限、行级策略和搜索路径沿用传入 [Database] 的现有连接，调用方必须先完成业务授权；
 * 本函数不会提升权限或创建新的连接配置。
 *
 * [buffers] 仅在 [analyze] 为 true 时传给 PostgreSQL。结果按 [maxPlanBytes] 限制原始 JSON 大小，
 * 按 [maxPlanNodes] 限制节点数，超限抛出 `IllegalStateException`；[timeoutMillis] 必须为正数，
 * 默认五秒，并把该事务的执行时间限制交给连接池。取消会向驱动传播；需要支持新事务的 [Database]
 * 实现（`postgres()` 返回的连接池满足）。返回的模型不包含原始 SQL、参数值、表或列名、过滤条件、
 * 计划文本或其他服务器文本，节点类型仅取 PostgreSQL 的 `Node Type` 字段。
 */
suspend fun Database.explain(
    sql: String,
    vararg parameters: SqlParameter,
    analyze: Boolean = false,
    buffers: Boolean = true,
    timeoutMillis: Long = 5_000,
    maxPlanBytes: Int = DEFAULT_MAX_PLAN_BYTES,
    maxPlanNodes: Int = DEFAULT_MAX_PLAN_NODES,
): QueryPlan {
    validateExplainSql(sql)
    require(parameters.all { it.encoded?.contains('\u0000') != true }) { "Invalid EXPLAIN parameter" }
    require(timeoutMillis > 0) { "Invalid EXPLAIN timeout" }
    require(maxPlanBytes > 0 && maxPlanNodes > 0) { "Invalid EXPLAIN limits" }
    val options = buildString {
        append("EXPLAIN (FORMAT JSON")
        if (analyze) append(", ANALYZE")
        if (analyze && buffers) append(", BUFFERS")
        append(") ")
        append(sql)
    }
    val json = transaction(propagation = Propagation.REQUIRES_NEW, timeoutMillis = timeoutMillis) {
        query("SET TRANSACTION READ ONLY")
        fetch(options, *parameters).one { text("QUERY PLAN") }
    }
    return parseExplainPlan(json, analyzed = analyze, maxPlanBytes = maxPlanBytes, maxPlanNodes = maxPlanNodes)
}

/** 解析 `EXPLAIN (FORMAT JSON)` 的单个 JSON 文本并只复制白名单字段；错误消息不含服务器输出。 */
internal fun parseExplainPlan(
    json: String,
    analyzed: Boolean,
    maxPlanBytes: Int = DEFAULT_MAX_PLAN_BYTES,
    maxPlanNodes: Int = DEFAULT_MAX_PLAN_NODES,
): QueryPlan {
    require(maxPlanBytes > 0 && maxPlanNodes > 0) { "Invalid EXPLAIN limits" }
    if (json.encodeToByteArray().size > maxPlanBytes) {
        throw IllegalStateException("EXPLAIN result exceeds size limit")
    }
    val decoded = JsonReader(json).read()
    val entries = decoded as? List<*> ?: invalidExplainJson()
    if (entries.size != 1) invalidExplainJson()
    val top = entries[0] as? Map<*, *> ?: invalidExplainJson()
    val plan = top["Plan"] as? Map<*, *> ?: invalidExplainJson()
    val nodes = mutableListOf<QueryPlanNode>()

    fun visit(node: Map<*, *>, depth: Int) {
        if (depth > MAX_PLAN_DEPTH) throw IllegalStateException("EXPLAIN plan exceeds depth limit")
        if (nodes.size >= maxPlanNodes) throw IllegalStateException("EXPLAIN result exceeds node limit")
        val rawType = node["Node Type"] as? String ?: invalidExplainJson()
        val nodeType = rawType.trim()
        if (nodeType.isEmpty() || nodeType.length > MAX_NODE_TYPE_LENGTH || nodeType.any { it.code < 0x20 || it.code == 0x7F }) {
            invalidExplainJson()
        }
        nodes.add(
            QueryPlanNode(
                depth = depth,
                nodeType = nodeType,
                startupCost = node.planNumber("Startup Cost"),
                totalCost = node.planNumber("Total Cost"),
                planRows = node.planNumber("Plan Rows"),
                actualStartupMillis = node.planNumber("Actual Startup Time"),
                actualTotalMillis = node.planNumber("Actual Total Time"),
                actualRows = node.planNumber("Actual Rows"),
                actualLoops = node.planNumber("Actual Loops"),
                buffers = buffersOf(node),
            )
        )
        val children = node["Plans"] ?: return
        val list = children as? List<*> ?: invalidExplainJson()
        for (child in list) {
            visit(child as? Map<*, *> ?: invalidExplainJson(), depth + 1)
        }
    }

    visit(plan, 0)
    return QueryPlan(
        nodes = nodes.toList(),
        planningMillis = top.planNumber("Planning Time"),
        executionMillis = top.planNumber("Execution Time"),
        analyzed = analyzed,
    )
}

private fun Map<*, *>.planNumber(key: String): Double? {
    if (!containsKey(key)) return null
    val number = this[key] as? Double ?: invalidExplainJson()
    if (!number.isFinite()) invalidExplainJson()
    return number
}

private fun Map<*, *>.planLong(key: String): Long? = planNumber(key)?.toLong()

private fun buffersOf(node: Map<*, *>): QueryPlanBuffers? {
    if (BUFFER_KEYS.none { node.containsKey(it) }) return null
    return QueryPlanBuffers(
        sharedHitBlocks = node.planLong("Shared Hit Blocks") ?: 0,
        sharedReadBlocks = node.planLong("Shared Read Blocks") ?: 0,
        sharedDirtiedBlocks = node.planLong("Shared Dirtied Blocks") ?: 0,
        sharedWrittenBlocks = node.planLong("Shared Written Blocks") ?: 0,
        localHitBlocks = node.planLong("Local Hit Blocks") ?: 0,
        localReadBlocks = node.planLong("Local Read Blocks") ?: 0,
        localDirtiedBlocks = node.planLong("Local Dirtied Blocks") ?: 0,
        localWrittenBlocks = node.planLong("Local Written Blocks") ?: 0,
        tempReadBlocks = node.planLong("Temp Read Blocks") ?: 0,
        tempWrittenBlocks = node.planLong("Temp Written Blocks") ?: 0,
    )
}

private fun invalidExplainJson(): Nothing = throw IllegalStateException("Invalid EXPLAIN JSON")

/** 极简 JSON 读取器只服务 EXPLAIN JSON：不保留源文本，错误统一为固定消息，限制嵌套深度。 */
private class JsonReader(private val source: String) {
    private var index = 0

    fun read(): Any? {
        val value = value(0)
        skipWhitespace()
        if (index != source.length) invalidExplainJson()
        return value
    }

    private fun value(depth: Int): Any? {
        if (depth > MAX_JSON_DEPTH) invalidExplainJson()
        skipWhitespace()
        if (index >= source.length) invalidExplainJson()
        return when (val char = source[index]) {
            '"' -> string()
            '{' -> objectValue(depth)
            '[' -> arrayValue(depth)
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            else -> if (char == '-' || char.isDigit()) number() else invalidExplainJson()
        }
    }

    private fun objectValue(depth: Int): Map<String, Any?> {
        index++
        skipWhitespace()
        val result = LinkedHashMap<String, Any?>()
        if (peek() == '}') {
            index++
            return result
        }
        while (true) {
            skipWhitespace()
            if (peek() != '"') invalidExplainJson()
            val key = string()
            skipWhitespace()
            if (peek() != ':') invalidExplainJson()
            index++
            result[key] = value(depth + 1)
            skipWhitespace()
            when (peek()) {
                ',' -> index++
                '}' -> {
                    index++
                    return result
                }
                else -> invalidExplainJson()
            }
        }
    }

    private fun arrayValue(depth: Int): List<Any?> {
        index++
        skipWhitespace()
        val result = ArrayList<Any?>()
        if (peek() == ']') {
            index++
            return result
        }
        while (true) {
            result.add(value(depth + 1))
            skipWhitespace()
            when (peek()) {
                ',' -> index++
                ']' -> {
                    index++
                    return result
                }
                else -> invalidExplainJson()
            }
        }
    }

    private fun string(): String {
        index++
        val result = StringBuilder()
        while (true) {
            if (index >= source.length) invalidExplainJson()
            when (val char = source[index++]) {
                '"' -> return result.toString()
                '\\' -> {
                    if (index >= source.length) invalidExplainJson()
                    when (val escaped = source[index++]) {
                        '"' -> result.append('"')
                        '\\' -> result.append('\\')
                        '/' -> result.append('/')
                        'b' -> result.append('\b')
                        'f' -> result.append('\u000C')
                        'n' -> result.append('\n')
                        'r' -> result.append('\r')
                        't' -> result.append('\t')
                        'u' -> {
                            if (index + 4 > source.length) invalidExplainJson()
                            val code = source.substring(index, index + 4).toIntOrNull(16) ?: invalidExplainJson()
                            result.append(code.toChar())
                            index += 4
                        }
                        else -> invalidExplainJson()
                    }
                }
                else -> {
                    if (char.code < 0x20) invalidExplainJson()
                    result.append(char)
                }
            }
        }
    }

    private fun number(): Double {
        val start = index
        if (source[index] == '-') index++
        val integerStart = index
        while (index < source.length && source[index].isDigit()) index++
        if (index == integerStart) invalidExplainJson()
        if (index < source.length && source[index] == '.') {
            index++
            val fractionStart = index
            while (index < source.length && source[index].isDigit()) index++
            if (index == fractionStart) invalidExplainJson()
        }
        if (index < source.length && (source[index] == 'e' || source[index] == 'E')) {
            index++
            if (index < source.length && (source[index] == '+' || source[index] == '-')) index++
            val exponentStart = index
            while (index < source.length && source[index].isDigit()) index++
            if (index == exponentStart) invalidExplainJson()
        }
        return source.substring(start, index).toDoubleOrNull() ?: invalidExplainJson()
    }

    private fun literal(text: String, value: Any?): Any? {
        if (!source.startsWith(text, index)) invalidExplainJson()
        index += text.length
        return value
    }

    private fun skipWhitespace() {
        while (index < source.length && source[index] in " \t\r\n") index++
    }

    private fun peek(): Char = source.getOrNull(index) ?: invalidExplainJson()
}

private fun validateExplainSql(sql: String) {
    require(sql.isNotBlank() && '\u0000' !in sql) { "Invalid EXPLAIN query" }
    var index = skipSqlTrivia(sql, 0)
    while (index < sql.length && sql[index] == '(') index = skipSqlTrivia(sql, index + 1)
    val start = index
    while (index < sql.length && (sql[index].isLetter() || sql[index] == '_')) index++
    val keyword = sql.substring(start, index).uppercase()
    require(keyword == "SELECT" || keyword == "WITH" || keyword == "VALUES" || keyword == "TABLE") {
        "EXPLAIN only accepts a single read-only query"
    }
    var terminated = false
    while (index < sql.length) {
        index = skipSqlTrivia(sql, index)
        if (index >= sql.length) break
        val char = sql[index]
        when {
            char == ';' -> {
                require(!terminated) { "EXPLAIN only accepts a single statement" }
                terminated = true
                index++
            }
            terminated -> throw IllegalArgumentException("EXPLAIN only accepts a single statement")
            char == '\'' -> index = skipSqlSingleQuote(sql, index)
            char == '"' -> index = skipSqlDoubleQuote(sql, index)
            char == '$' -> index = skipSqlDollar(sql, index)
            else -> index++
        }
    }
}

private fun skipSqlTrivia(sql: String, from: Int): Int {
    var index = from
    while (index < sql.length) {
        val char = sql[index]
        when {
            char.isWhitespace() -> index++
            sql.startsWith("--", index) -> {
                index += 2
                while (index < sql.length && sql[index] != '\n') index++
            }
            sql.startsWith("/*", index) -> {
                var depth = 1
                index += 2
                while (index < sql.length && depth > 0) {
                    when {
                        sql.startsWith("/*", index) -> {
                            depth++
                            index += 2
                        }
                        sql.startsWith("*/", index) -> {
                            depth--
                            index += 2
                        }
                        else -> index++
                    }
                }
                require(depth == 0) { "Invalid EXPLAIN query" }
            }
            else -> return index
        }
    }
    return index
}

private fun skipSqlSingleQuote(sql: String, from: Int): Int {
    val escape = from > 0 && (sql[from - 1] == 'e' || sql[from - 1] == 'E') &&
        (from < 2 || !isSqlIdentifierPart(sql[from - 2]))
    var index = from + 1
    while (index < sql.length) {
        val char = sql[index]
        when {
            escape && char == '\\' -> index += 2
            char == '\'' -> {
                if (sql.getOrNull(index + 1) == '\'') index += 2 else return index + 1
            }
            else -> index++
        }
    }
    throw IllegalArgumentException("Invalid EXPLAIN query")
}

private fun skipSqlDoubleQuote(sql: String, from: Int): Int {
    var index = from + 1
    while (index < sql.length) {
        if (sql[index] == '"') {
            if (sql.getOrNull(index + 1) == '"') index += 2 else return index + 1
        } else index++
    }
    throw IllegalArgumentException("Invalid EXPLAIN query")
}

private fun skipSqlDollar(sql: String, from: Int): Int {
    val first = sql.getOrNull(from + 1) ?: throw IllegalArgumentException("Invalid EXPLAIN query")
    if (first.isDigit()) return from + 1
    var end = from + 1
    if (first != '$') {
        require(isSqlTagPart(first)) { "Invalid EXPLAIN query" }
        end++
        while (end < sql.length && isSqlTagPart(sql[end])) end++
        require(sql.getOrNull(end) == '$') { "Invalid EXPLAIN query" }
    }
    val tag = sql.substring(from, end + 1)
    val closing = sql.indexOf(tag, end + 1)
    require(closing >= 0) { "Invalid EXPLAIN query" }
    return closing + tag.length
}

private fun isSqlTagPart(char: Char): Boolean = char.isLetterOrDigit() || char == '_'

private fun isSqlIdentifierPart(char: Char): Boolean = char.isLetterOrDigit() || char == '_' || char == '$'
