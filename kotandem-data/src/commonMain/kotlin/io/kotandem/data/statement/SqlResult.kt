package io.kotandem.data.statement

/** 参数的值类型，允许原生驱动在无法使用服务端预编译语句时安全地还原字面量。 */
enum class SqlParameterType { TEXT, INT, LONG, BOOLEAN }

/** 封装单个文本协议参数，保留数据库 NULL，避免在诊断中打印实际内容。 */
class SqlParameter private constructor(val encoded: String?, val type: SqlParameterType) {
    companion object {
        /** 绑定文本，不对引号或通配符做 SQL 字符串拼接。 */
        fun text(value: String?): SqlParameter = SqlParameter(value, SqlParameterType.TEXT)

        /** 绑定 64 位有符号整数。 */
        fun long(value: Long?): SqlParameter = SqlParameter(value?.toString(), SqlParameterType.LONG)

        /** 绑定 32 位有符号整数。 */
        fun int(value: Int?): SqlParameter = SqlParameter(value?.toString(), SqlParameterType.INT)

        /** 绑定布尔值。 */
        fun boolean(value: Boolean?): SqlParameter = SqlParameter(value?.toString(), SqlParameterType.BOOLEAN)
    }
}

/** 按真实列名读取一行，区分缺列、空值与转换错误，异常不包含列值。 */
class SqlRow internal constructor(private val indices: Map<String, Int>, private val values: List<String?>) {
    /** 读可空字段，列不存在时抛错。 */
    fun textOrNull(name: String): String? = values[indices[name] ?: error("Missing SQL column: $name")]

    /** 读取非空文本。 */
    fun text(name: String): String = checkNotNull(textOrNull(name)) { "Unexpected SQL NULL: $name" }

    /** 读取可空整数，禁止将非法文本当成 NULL。 */
    fun longOrNull(name: String): Long? = textOrNull(name)?.let { it.toLongOrNull() ?: error("Invalid Long: $name") }

    /** 读取非空长整数。 */
    fun long(name: String): Long = checkNotNull(longOrNull(name)) { "Unexpected SQL NULL: $name" }

    /** 读取可空整数，溢出时抛错。 */
    fun intOrNull(name: String): Int? = textOrNull(name)?.let { it.toIntOrNull() ?: error("Invalid Int: $name") }

    /** 读取非空整数。 */
    fun int(name: String): Int = checkNotNull(intOrNull(name)) { "Unexpected SQL NULL: $name" }

    /** 识别 PostgreSQL 和标准布尔文本。 */
    fun booleanOrNull(name: String): Boolean? = when (textOrNull(name)) {
        "t", "true", "1" -> true
        "f", "false", "0" -> false
        null -> null
        else -> error("Invalid Boolean: $name")
    }

    /** 读取非空布尔值。 */
    fun boolean(name: String): Boolean = checkNotNull(booleanOrNull(name)) { "Unexpected SQL NULL: $name" }
}

/** 已脱离驱动句柄的查询结果。具名读取前验证投影，即使没有行也能发现列名漂移。 */
class SqlResult(private val columns: List<String>, val values: List<List<String?>>) {
    private fun indices(expected: List<String>): Map<String, Int> {
        val index = HashMap<String, Int>(columns.size)
        columns.forEachIndexed { position, name ->
            check(index.put(name, position) == null) { "Duplicate SQL column, use an alias" }
        }
        // 生成查询通常按声明顺序返回。仅列顺序不同时需要集合校验。
        check(expected.isEmpty() || expected == columns ||
            (expected.size == columns.size && expected.toSet() == index.keys)
        ) {
            "Unexpected SQL projection"
        }
        return index
    }

    private fun row(index: Map<String, Int>, values: List<String?>): SqlRow {
        check(values.size == columns.size) { "Unexpected SQL row width" }
        return SqlRow(index, values)
    }

    /** 只允许零或一行，多行违反查询约定。 */
    fun <T : Any> oneOrNull(expected: List<String> = emptyList(), map: SqlRow.() -> T): T? {
        val index = indices(expected)
        return singleRow(index, map)
    }

    /** 表映射已校验列名唯一。仅在投影顺序完全一致时复用其索引，否则按实际列重新校验。 */
    internal fun <T : Any> oneOrNull(expected: List<String>, index: Map<String, Int>, map: SqlRow.() -> T): T? =
        if (columns == expected) singleRow(index, map) else oneOrNull(expected, map)

    private fun <T : Any> singleRow(index: Map<String, Int>, map: SqlRow.() -> T): T? {
        check(values.size <= 1) { "Expected at most one SQL row" }
        return values.firstOrNull()?.let { row(index, it).map() }
    }

    /** 要求恰好一行。 */
    fun <T : Any> one(expected: List<String> = emptyList(), map: SqlRow.() -> T): T =
        checkNotNull(oneOrNull(expected, map)) { "Expected one SQL row" }

    /** 每张表只构建一次独立列索引，同名列共享底层行数据，按各自的别名解码。 */
    internal fun <T> mapped(
        aliases: List<Map<String, String>>,
        decode: (List<SqlRow>) -> T,
    ): List<T> {
        val index = indices(aliases.flatMap { it.values })
        val tables = aliases.map { names -> names.mapValues { index.getValue(it.value) } }
        return values.map { values -> decode(tables.map { row(it, values) }) }
    }

    /** 全部行共享同一套列索引。 */
    fun <T> many(expected: List<String> = emptyList(), map: SqlRow.() -> T): List<T> {
        val index = indices(expected)
        return values.map { row(index, it).map() }
    }
}
