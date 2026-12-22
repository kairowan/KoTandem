package io.kotandem.data.repository

import io.kotandem.data.dialect.SqlDialect
import io.kotandem.data.statement.SqlParameter

/** 避免嵌套条件块意外向外层查询添加条件。 */
@DslMarker
annotation class QueryDsl

/** 收集带绑定参数的条件。默认按 AND 连接，子组使用独立的参数偏移。 */
@QueryDsl
open class Conditions internal constructor(
    private val fields: Map<Column<*>, String>,
    private val offset: Int = 0,
    private val dialect: SqlDialect,
) {
    private val terms = mutableListOf<String>()
    internal val parameters = mutableListOf<SqlParameter>()

    internal fun field(column: Column<*>): String = requireNotNull(fields[column]) { "Column outside query" }

    internal fun predicate(): String = terms.joinToString(" AND ")

    internal fun bind(parameter: SqlParameter): String {
        parameters.add(parameter)
        return dialect.placeholder(offset + parameters.size)
    }

    private fun <T> condition(column: Column<in T>, operator: String, value: T) {
        val name = field(column)
        terms.add(if (value == null) {
            if (operator == "=") "$name IS NULL" else "$name IS NOT NULL"
        } else {
            "$name $operator ${bind(column.encode(value))}"
        })
    }

    /** 绑定已编码的比较值；供类型安全 DSL 复用列校验与参数序号。 */
    internal fun comparison(column: Column<*>, operator: String, parameter: SqlParameter) {
        terms.add("${field(column)} $operator ${bind(parameter)}")
    }

    /** 等值比较，空值转换为 IS NULL。 */
    fun <T> eq(column: Column<T>, value: T): Unit = condition(column, "=", value)

    /** 不等比较，空值转换为 IS NOT NULL。 */
    fun <T> ne(column: Column<T>, value: T): Unit = condition(column, "<>", value)

    /** 匹配空值，包括左连接中没有关联记录的列。 */
    fun isNull(column: Column<*>) {
        terms.add("${field(column)} IS NULL")
    }

    /** 筛选有值的列。 */
    fun isNotNull(column: Column<*>) {
        terms.add("${field(column)} IS NOT NULL")
    }

    /** 严格大于，适用于主键游标。 */
    fun <T : Comparable<T>> gt(column: Column<in T>, value: T): Unit = condition(column, ">", value)

    /** 大于或等于下界。 */
    fun <T : Comparable<T>> ge(column: Column<in T>, value: T): Unit = condition(column, ">=", value)

    /** 严格小于上界。 */
    fun <T : Comparable<T>> lt(column: Column<in T>, value: T): Unit = condition(column, "<", value)

    /** 小于或等于上界。 */
    fun <T : Comparable<T>> le(column: Column<in T>, value: T): Unit = condition(column, "<=", value)

    /** 按绑定的 LIKE 模式匹配，百分号和下划线保留通配符含义。 */
    fun like(column: Column<in String>, pattern: String): Unit = condition(column, "LIKE", pattern)

    /** 匹配至多 1000 个候选值。空集合不匹配任何行，集合中的空值单独匹配 IS NULL。 */
    fun <T> inList(column: Column<T>, values: Collection<T>) {
        val name = field(column)
        require(values.size <= 1000) { "Too many IN values" }
        val valuesSql = values.mapNotNull { value -> if (value == null) null else column.encode(value) }
        val candidates = valuesSql.joinToString { bind(it) }
        val hasNull = valuesSql.size != values.size
        terms.add(when {
            values.isEmpty() -> "FALSE"
            candidates.isEmpty() -> "$name IS NULL"
            hasNull -> "($name IN ($candidates) OR $name IS NULL)"
            else -> "$name IN ($candidates)"
        })
    }

    /** 子组内所有条件都必须满足，空组会报错。 */
    fun and(block: Conditions.() -> Unit): Unit = group(" AND ", block)

    /** 子组内至少满足一项，空组会报错。 */
    fun or(block: Conditions.() -> Unit): Unit = group(" OR ", block)

    private fun group(operator: String, block: Conditions.() -> Unit) {
        val nested = Conditions(fields, offset + parameters.size, dialect).apply(block)
        require(nested.terms.isNotEmpty()) { "Empty condition group" }
        terms.add(nested.terms.joinToString(operator, "(", ")"))
        parameters.addAll(nested.parameters)
    }
}

/** 在条件之外声明排序字段，查询会为未显式排序的主键补充稳定顺序。 */
class Selection internal constructor(
    fields: Map<Column<*>, String>,
    offset: Int,
    private val aggregates: Map<Aggregate<*>, String>,
    dialect: SqlDialect,
) : Conditions(fields, offset, dialect) {
    private val order = linkedMapOf<Expression<*>, String>()

    /** 按当前查询内的列排序，不允许重复指定同一列。 */
    fun orderBy(column: Column<*>, descending: Boolean = false) {
        require(column !in order) { "Duplicate ordering" }
        order[column] = field(column) + if (descending) " DESC" else " ASC"
    }

    /** 按已选择的聚合表达式排序，名称由框架生成。 */
    fun orderBy(aggregate: Aggregate<*>, descending: Boolean = false) {
        val alias = requireNotNull(aggregates[aggregate]) { "Aggregate outside projection" }
        require(aggregate !in order) { "Duplicate ordering" }
        order[aggregate] = alias + if (descending) " DESC" else " ASC"
    }

    /** 按列或已投影聚合的排序项依次排序，重复排序与越界表达式仍由上面两个方法拒绝。 */
    fun orderBy(vararg orders: SortOrder) {
        for (order in orders) {
            when (val target = order.target) {
                is Column<*> -> orderBy(target, order.descending)
                is Aggregate<*> -> orderBy(target, order.descending)
            }
        }
    }

    internal fun suffix(keys: List<Column<*>>, groups: List<Column<*>>?, active: String?): String {
        val terms = listOfNotNull(active, predicate().ifEmpty { null })
        val where = if (terms.isEmpty()) "" else terms.joinToString(" AND ", prefix = " WHERE ")
        if (groups != null) {
            require(order.keys.all { it is Aggregate<*> || it in groups }) { "Order by grouped columns or aggregates" }
        }
        val groupBy = if (groups.isNullOrEmpty()) "" else groups.joinToString(prefix = " GROUP BY ", transform = ::field)
        val sorting = order.values + (groups ?: keys).filterNot(order::containsKey).map(::field)
        return where + groupBy + if (sorting.isEmpty()) "" else " ORDER BY " + sorting.joinToString()
    }

    /**
     * 键集分页固定按 [key] 的单一方向排序，筛选块若声明了排序会拒绝。
     * [after] 按升序使用 `>`、降序使用 `<` 严格比较并绑定为最后一个参数。
     */
    internal fun cursorSuffix(active: String?, key: Column<*>, descending: Boolean, after: SqlParameter?): String {
        require(order.isEmpty()) { "Cursor pagination fixes ordering" }
        val name = field(key)
        val terms = listOfNotNull(
            active,
            predicate().ifEmpty { null },
            after?.let { "$name ${if (descending) "<" else ">"} ${bind(it)}" },
        )
        val where = if (terms.isEmpty()) "" else terms.joinToString(" AND ", prefix = " WHERE ")
        return where + " ORDER BY $name " + (if (descending) "DESC" else "ASC")
    }
}
