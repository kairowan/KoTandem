package io.kotandem.data.postgres.connection

import kotlinx.coroutines.flow.Flow

/**
 * Project Name: KoTandem
 * Class Name: PostgresCopy
 * Description: 使用专用 PostgreSQL 连接以 CSV 执行有界 COPY 批量导入导出，与普通连接池隔离。
 *
 * 每次操作独占一条连接；成功后检查复用，运行期任何错误或取消都会取消并淘汰该连接，关闭连接时回滚未提交事务。
 * 行数按数据行计，字节数按 CSV 负载（含记录换行，不含协议开销）计。列名和表名按 PostgreSQL 标识符转义，
 * 不支持用 COPY 查询参数替换任意 SQL；本端口只在 PostgreSQL 适配器内提供。
 */
class PostgresCopy internal constructor(
    private val pool: PostgresStreamPool,
    private val maxRows: Long,
    private val maxBytes: Long,
) {
    /**
     * 以 CSV 向 [table] 的 [columns] 写入 [rows]。表名可带一个 schema 前缀，表名和列名都作为标识符引用。
     *
     * 每行必须与 [columns] 等宽且值不含 NUL。超过配置的行数或字节上限时抛出 IllegalStateException 并回滚整个 COPY；
     * 有界输入流被取消时同样取消服务器 COPY 并淘汰连接。全部写入确认提交后才返回实际行数。
     */
    suspend fun copyIn(table: String, columns: List<String>, rows: Flow<List<String?>>): Long {
        val quotedColumns = quoteColumns(columns, allowEmpty = false)
        val quotedTable = quoteTable(table)
        val sql = "COPY $quotedTable (${quotedColumns.joinToString(", ")}) FROM STDIN WITH (FORMAT csv)"
        return pool.use { connection ->
            connection.copyInCsv(sql, columns.size, rows, maxRows, maxBytes)
        }
    }

    /**
     * 以 CSV 从 [table] 读出 [columns]；空列表读取全部列并保持表定义顺序。行按客户端到达顺序逐条交给 [onRow]，
     * 空字符串与 NULL 会被区分，列数在首行之后必须保持一致。
     *
     * 超过配置的行数或字节上限、回调抛错或取消时取消服务器 COPY 并淘汰连接；之前已交付的行不会撤回。
     * 服务端确认 COPY 结束后才返回行数。
     */
    suspend fun copyOut(
        table: String,
        columns: List<String> = emptyList(),
        onRow: suspend (List<String?>) -> Unit,
    ): Long {
        val quotedTable = quoteTable(table)
        val selected = if (columns.isEmpty()) "" else {
            " (${quoteColumns(columns, allowEmpty = true).joinToString(", ")})"
        }
        val sql = "COPY $quotedTable$selected TO STDOUT WITH (FORMAT csv)"
        return pool.use { connection ->
            connection.copyOutCsv(sql, onRow, maxRows, maxBytes)
        }
    }

    /** 停止创建新的 COPY 操作并关闭空闲的专用连接；已借出的连接在本次操作结束时关闭。 */
    suspend fun close() {
        pool.close()
    }
}

/**
 * 创建惰性 PostgreSQL COPY 专用端口，连接参数与 [postgres] 相同；返回对象由调用方关闭。
 *
 * [maxRows] 和 [maxBytes] 是每次导入或导出的硬上限，超过即失败并回滚导入事务。COPY 始终经专用连接执行，
 * 不占用或影响普通数据库连接池；连接登记、解析和事务语义需使用已经建立的普通数据库连接完成。
 */
fun postgresCopy(
    connectionInfo: String,
    maxRows: Long = 1_000_000,
    maxBytes: Long = 64L * 1024 * 1024,
    acquireTimeoutMillis: Long = 5_000,
): PostgresCopy {
    require(connectionInfo.isNotBlank() && '\u0000' !in connectionInfo) { "Invalid database configuration" }
    require(maxRows > 0) { "Invalid copy row limit" }
    require(maxBytes > 0) { "Invalid copy byte limit" }
    require(acquireTimeoutMillis > 0) { "Invalid copy acquire timeout" }
    val pool = PostgresStreamPool(1, acquireTimeoutMillis) { openAsyncConnectionCancellable(connectionInfo) }
    return PostgresCopy(pool, maxRows, maxBytes)
}

private fun quoteTable(table: String): String {
    val parts = table.split('.')
    require(parts.size in 1..2) { "Invalid PostgreSQL copy table" }
    return parts.joinToString(".") { quoteIdentifier(it) }
}

private fun quoteColumns(columns: List<String>, allowEmpty: Boolean): List<String> {
    if (!allowEmpty) require(columns.isNotEmpty()) { "PostgreSQL copy columns required" }
    val quoted = columns.map { quoteIdentifier(it) }
    require(quoted.distinct().size == quoted.size) { "Duplicate PostgreSQL copy column" }
    return quoted
}

private fun quoteIdentifier(name: String): String {
    require(name.isNotEmpty() && '\u0000' !in name) { "Invalid PostgreSQL identifier" }
    require(name.encodeToByteArray().size <= 63) { "PostgreSQL identifier too long" }
    return "\"" + name.replace("\"", "\"\"") + "\""
}

/** 将一行文本值编码为 PostgreSQL CSV 记录；未加引号的空字段表示 NULL，空字符串使用双引号区分。 */
internal fun encodeCsvRow(values: List<String?>): String {
    val record = StringBuilder()
    values.forEachIndexed { index, value ->
        if (index > 0) record.append(',')
        if (value != null) {
            require('\u0000' !in value) { "NUL in copy value" }
            val quoted = value.isEmpty() || value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
            if (quoted) {
                record.append('"')
                for (character in value) {
                    if (character == '"') record.append('"')
                    record.append(character)
                }
                record.append('"')
            } else {
                record.append(value)
            }
        }
    }
    record.append('\n')
    return record.toString()
}

/** 解析 PostgreSQL COPY 输出的一条 CSV 记录；剥去记录末尾换行，并严格校验引号成对和字段边界。 */
internal fun decodeCsvRow(record: String): List<String?> {
    val content = when {
        record.endsWith("\r\n") -> record.dropLast(2)
        record.endsWith("\n") -> record.dropLast(1)
        else -> record
    }
    val fields = mutableListOf<String?>()
    var index = 0
    while (true) {
        val value: String?
        if (index < content.length && content[index] == '"') {
            index++
            val field = StringBuilder()
            var closed = false
            while (index < content.length) {
                val character = content[index++]
                if (character == '"') {
                    if (index < content.length && content[index] == '"') {
                        field.append('"')
                        index++
                    } else {
                        closed = true
                        break
                    }
                } else {
                    field.append(character)
                }
            }
            check(closed) { "Invalid PostgreSQL CSV quoting" }
            check(index == content.length || content[index] == ',') { "Invalid PostgreSQL CSV quoting" }
            value = field.toString()
        } else {
            val start = index
            while (index < content.length && content[index] != ',') {
                check(content[index] != '"') { "Invalid PostgreSQL CSV quoting" }
                index++
            }
            val raw = content.substring(start, index)
            value = if (raw.isEmpty()) null else raw
        }
        fields.add(value)
        if (index == content.length) break
        check(content[index] == ',') { "Invalid PostgreSQL CSV quoting" }
        index++
        if (index == content.length) {
            fields.add(null)
            break
        }
    }
    return fields
}
