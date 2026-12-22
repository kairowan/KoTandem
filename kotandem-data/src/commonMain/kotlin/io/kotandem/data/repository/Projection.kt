package io.kotandem.data.repository

import io.kotandem.data.statement.SqlRow
import io.kotandem.data.transaction.SqlSession
import kotlin.reflect.KClass

/** 只允许已登记的列或框架提供的聚合表达式进入 SELECT。 */
sealed interface Expression<T>

/** 聚合操作限定在固定集合内，不接收 SQL 片段。 */
internal enum class Operation { COUNT, DISTINCT_COUNT, SUM, AVG, MIN, MAX }

/** 将聚合的结果类型绑定到操作和来源列，同一个对象可用于读取和排序。 */
class Aggregate<T> internal constructor(
    private val operation: Operation,
    private val column: Column<*>?,
) : Expression<T> {
    internal fun sql(fields: Map<Column<*>, String>): String {
        val value = column?.let { requireNotNull(fields[it]) { "Aggregate column outside query" } } ?: "*"
        return if (operation == Operation.DISTINCT_COUNT) "COUNT(DISTINCT $value)" else "${operation.name}($value)"
    }

    /** 作为排序项时按降序排列，聚合必须已由 select 投影。 */
    fun desc(): SortOrder = SortOrder(this, descending = true)

    /** 作为排序项时按升序排列，聚合必须已由 select 投影。 */
    fun asc(): SortOrder = SortOrder(this, descending = false)
}

/** 统计行数或指定列的非空值个数。 */
fun countOf(column: Column<*>? = null): Aggregate<Long> = Aggregate(Operation.COUNT, column)

/** 统计指定列中不同的非空值。 */
fun countDistinct(column: Column<*>): Aggregate<Long> = Aggregate(Operation.DISTINCT_COUNT, column)

/** 汇总 Int 或 Long 列，空集返回 null，超出 Long 范围时读取失败。 */
fun sumOf(column: Column<out Number?>): Aggregate<Long?> = Aggregate(Operation.SUM, column)

/** 按 Double 返回整数列的平均值，空集返回 null。 */
fun averageOf(column: Column<out Number?>): Aggregate<Double?> = Aggregate(Operation.AVG, column)

/** 读取整数列最小值，无非空值时返回 null。 */
fun <T : Number> minimumOf(column: Column<out T?>): Aggregate<T?> = Aggregate(Operation.MIN, column)

/** 读取整数列最大值，无非空值时返回 null。 */
fun <T : Number> maximumOf(column: Column<out T?>): Aggregate<T?> = Aggregate(Operation.MAX, column)

/** 按表达式对象读取已选列，左连接的缺失值可显式用 getOrNull 读取。 */
class ProjectedRow internal constructor(
    private val row: SqlRow,
    private val aliases: Map<Expression<*>, String>,
) {
    /** 按声明的类型及空值约束读取。 */
    inline operator fun <reified T> get(expression: Expression<T>): T = read(expression, T::class, null is T) as T

    /** 即使声明的列非空，也允许外连接产生的 SQL NULL。 */
    inline fun <reified T> getOrNull(expression: Expression<T>): T? = read(expression, T::class, true) as T?

    @PublishedApi
    internal fun read(expression: Expression<*>, type: KClass<*>, nullable: Boolean): Any? {
        val name = requireNotNull(aliases[expression]) { "Expression outside projection" }
        val value = when (type) {
            String::class -> row.textOrNull(name)
            Long::class -> row.longOrNull(name)
            Int::class -> row.intOrNull(name)
            Boolean::class -> row.booleanOrNull(name)
            Double::class -> row.textOrNull(name)?.let { it.toDoubleOrNull()?.takeIf(Double::isFinite) ?: error("Invalid Double: $name") }
            else -> error("Unsupported projection type")
        }
        check(nullable || value != null) { "Unexpected SQL NULL: $name" }
        return value
    }
}

internal fun <T> project(
    session: SqlSession,
    source: QuerySource,
    expressions: List<Expression<*>>,
    map: ProjectedRow.() -> T,
): ResultQuery<T> {
    require(expressions.isNotEmpty() && expressions.distinct().size == expressions.size) { "Expected distinct expressions" }
    val aliases = expressions.mapIndexed { index, expression -> expression to "p$index" }.toMap()
    val aggregates = mutableMapOf<Aggregate<*>, String>()
    val projection = aliases.entries.joinToString { (expression, alias) ->
        val sql = when (expression) {
            is Column<*> -> requireNotNull(source.fields[expression]) { "Column outside query" }
            is Aggregate<*> -> {
                aggregates[expression] = alias
                expression.sql(source.fields)
            }
        }
        "$sql AS $alias"
    }
    val groups = if (aggregates.isEmpty()) null else expressions.filterIsInstance<Column<*>>()
    return ResultQuery(session, source, projection, groups, aggregates) { result ->
        result.many(aliases.values.toList()) { ProjectedRow(this, aliases).map() }
    }
}
