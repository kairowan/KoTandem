package io.kotandem.data.dialect

/** 声明数据库在迁移和仓储生成前可依赖的稳定能力，不能提供等价语义的操作应被拒绝。 */
data class DatabaseCapabilities(
    val supportsReturning: Boolean,
    val supportsSavepoint: Boolean,
    val supportsUpsert: Boolean,
    val supportsNotifications: Boolean,
    val supportsAdvisoryLock: Boolean,
)

/** 集中管理占位符、标识符引用、当前时间和分页的数据库方言。 */
interface SqlDialect {
    /** 稳定的方言名，用于配置和启动诊断。 */
    val name: String

    /** 当前方言的能力声明，供仓储生成和迁移策略选择可用路径。 */
    val capabilities: DatabaseCapabilities

    /** 返回从 1 开始的绑定参数占位符。 */
    fun placeholder(index: Int): String

    /** 引用表名或列名，双写内部引号字符。 */
    fun quoteIdentifier(name: String): String

    /** 返回当前语句的毫秒时间表达式；同一批 SQL 内保持同一时间基准。 */
    fun currentTimestampMillis(): String

    /** 在 upsert 更新表达式中引用本次待插入的列值。 */
    fun insertedValue(column: String): String = "EXCLUDED.$column"

    /**
     * 生成冲突处理子句。目标列和表达式均来自受控的列映射；[guard] 非空时只允许更新满足条件的行，
     * 不能影响本次没有冲突的插入。参数和条件必须已经由调用方绑定或引用当前行。
     */
    fun upsertClause(
        conflictColumns: List<String>,
        assignments: List<Pair<String, String>>,
        guard: String?,
    ): String {
        require(conflictColumns.isNotEmpty() && assignments.isNotEmpty()) { "Invalid upsert clause" }
        return conflictColumns.joinToString(prefix = " ON CONFLICT (", postfix = ") DO UPDATE SET ") +
            assignments.joinToString { (column, value) -> "$column = $value" } +
            guard?.let { " WHERE $it" }.orEmpty()
    }

    /** 返回使用已校验非负整数的分页子句。 */
    fun pagination(limit: Int, offset: Int): String {
        require(limit >= 0 && offset >= 0) { "Invalid pagination" }
        return "LIMIT $limit OFFSET $offset"
    }
}

/** PostgreSQL 方言，保留原有的 `$n` 占位符和 RETURNING/upsert/保存点能力。 */
object PostgresDialect : SqlDialect {
    override val name: String = "postgres"
    override val capabilities: DatabaseCapabilities = DatabaseCapabilities(
        supportsReturning = true,
        supportsSavepoint = true,
        supportsUpsert = true,
        supportsNotifications = true,
        supportsAdvisoryLock = true,
    )

    override fun placeholder(index: Int): String = "\$$index"
    override fun quoteIdentifier(name: String): String = "\"${name.replace("\"", "\"\"")}\""
    override fun currentTimestampMillis(): String =
        "floor(extract(epoch from statement_timestamp()) * 1000)::bigint"
}

/** MySQL 方言使用 `?` 占位符和反引号引用，不具备 RETURNING 与保存点能力。 */
object MySqlDialect : SqlDialect {
    override val name: String = "mysql"
    override val capabilities: DatabaseCapabilities = DatabaseCapabilities(
        supportsReturning = false,
        supportsSavepoint = true,
        supportsUpsert = true,
        supportsNotifications = false,
        supportsAdvisoryLock = false,
    )

    override fun placeholder(index: Int): String = "?"
    override fun quoteIdentifier(name: String): String = "`${name.replace("`", "``")}`"
    override fun currentTimestampMillis(): String = "FLOOR(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)) * 1000)"

    override fun insertedValue(column: String): String = "VALUES($column)"

    override fun upsertClause(
        conflictColumns: List<String>,
        assignments: List<Pair<String, String>>,
        guard: String?,
    ): String {
        require(conflictColumns.isNotEmpty() && assignments.isNotEmpty()) { "Invalid upsert clause" }
        val condition = guard ?: "TRUE"
        return " ON DUPLICATE KEY UPDATE " + assignments.joinToString { (column, value) ->
            "$column = IF($condition, $value, $column)"
        }
    }
}

/** SQLite 方言保留双引号引用与 RETURNING、保存点、upsert，通知由轮询实现。 */
object SqliteDialect : SqlDialect {
    override val name: String = "sqlite"
    override val capabilities: DatabaseCapabilities = DatabaseCapabilities(
        supportsReturning = true,
        supportsSavepoint = true,
        supportsUpsert = true,
        supportsNotifications = false,
        supportsAdvisoryLock = false,
    )

    override fun placeholder(index: Int): String = "?"
    override fun quoteIdentifier(name: String): String = "\"${name.replace("\"", "\"\"")}\""
    override fun currentTimestampMillis(): String =
        "CAST(strftime('%s', 'now') AS INTEGER) * 1000 + CAST(substr(strftime('%f', 'now'), 4) AS INTEGER)"
}
