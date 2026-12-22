package io.kotandem.data.repository

import io.kotandem.data.transaction.SqlSession

/**
 * 累积类型安全的筛选、排序与分页声明，并交给既有 ResultQuery 在当前会话执行。
 *
 * 由 [query] 创建，每次 [list] 或 [page] 都创建新的 Selection，沿用原查询的显式投影、
 * 参数绑定、分页校验与逻辑删除条件。构建器可变，不能跨请求或协程共享；查询绑定创建时的会话，
 * 必须在同一个事务作用域内执行。示例：
 *
 * ```kotlin
 * val rows = repository.query {
 *     where {
 *         UserEntityTable.status eq UserStatus.ACTIVE
 *         UserEntityTable.age gte 18
 *     }
 *     orderBy(UserEntityTable.createdAt.desc())
 *     limit(20)
 * }.list()
 * ```
 */
@QueryDsl
class TypedQuery<T> internal constructor(private val base: ResultQuery<T>) {
    private val filters = mutableListOf<Where.() -> Unit>()
    private val orders = mutableListOf<SortOrder>()
    private var limitValue = 50
    private var offsetValue = 0L

    /** 追加筛选块，多次调用按 AND 组合；块内中缀比较与 and/or 子组复用既有 Conditions。 */
    fun where(block: Where.() -> Unit) {
        filters.add(block)
    }

    /** 追加排序项，通常由列或聚合的 `desc()` 与 `asc()` 创建；重复排序在执行时由 Selection 拒绝。 */
    fun orderBy(vararg orders: SortOrder) {
        this.orders.addAll(orders)
    }

    /** 按列及方向追加排序项，与 Selection 的同名方法语义一致。 */
    fun orderBy(column: Column<*>, descending: Boolean = false) {
        orders.add(SortOrder(column, descending))
    }

    /** 按已投影的聚合及方向追加排序项，聚合必须来自本次查询的 select。 */
    fun orderBy(aggregate: Aggregate<*>, descending: Boolean = false) {
        orders.add(SortOrder(aggregate, descending))
    }

    /** 设置返回条数，允许 1 至 1000，默认 50；执行时由底层查询复验。 */
    fun limit(limit: Int) {
        limitValue = limit
    }

    /** 设置跳过的行数，默认 0；执行时由底层查询复验。 */
    fun offset(offset: Long) {
        offsetValue = offset
    }

    /** 按当前声明读取记录，参数与分页校验沿用 [ResultQuery.list]。 */
    suspend fun list(): List<T> = base.list(limitValue, offsetValue, selection())

    /** 使用当前 limit 作为页大小读取一页，参数与分页校验沿用 [ResultQuery.page]。 */
    suspend fun page(): Page<T> = base.page(limitValue, offsetValue, selection())

    private fun selection(): Selection.() -> Unit {
        val blocks = filters.toList()
        val sorting = orders.toList()
        return {
            for (block in blocks) block(Where(this))
            for (order in sorting) orderBy(order)
        }
    }
}

/**
 * 在 where 块中收集类型安全的条件，并委托既有 Conditions 完成列校验、参数绑定与分组规则。
 *
 * 中缀运算返回 Unit，可直接作为语句书写。可空列用 eq/ne 的空值、inList 中的空值或 isNull
 * 表达空值条件；大于、小于等比较只接受非空上界，SQL 中的 NULL 仍不满足比较。
 */
@QueryDsl
class Where internal constructor(private val conditions: Conditions) {
    /** 等值比较，空值转换为 IS NULL。 */
    infix fun <T> Column<T>.eq(value: T) {
        conditions.eq(this, value)
    }

    /** 不等比较，空值转换为 IS NOT NULL。 */
    infix fun <T> Column<T>.ne(value: T) {
        conditions.ne(this, value)
    }

    /** 严格大于，可空列接受非空上界。 */
    @Suppress("UNCHECKED_CAST")
    infix fun <T : Comparable<T>> Column<out T?>.gt(value: T) {
        conditions.comparison(this, ">", (this as Column<T>).encode(value))
    }

    /** 大于或等于下界，可空列接受非空下界。 */
    @Suppress("UNCHECKED_CAST")
    infix fun <T : Comparable<T>> Column<out T?>.ge(value: T) {
        conditions.comparison(this, ">=", (this as Column<T>).encode(value))
    }

    /** 大于或等于下界，与 [ge] 等价，提供常见 SQL 写法。 */
    infix fun <T : Comparable<T>> Column<out T?>.gte(value: T) {
        this.ge(value)
    }

    /** 严格小于，可空列接受非空上界。 */
    @Suppress("UNCHECKED_CAST")
    infix fun <T : Comparable<T>> Column<out T?>.lt(value: T) {
        conditions.comparison(this, "<", (this as Column<T>).encode(value))
    }

    /** 小于或等于上界，可空列接受非空上界。 */
    @Suppress("UNCHECKED_CAST")
    infix fun <T : Comparable<T>> Column<out T?>.le(value: T) {
        conditions.comparison(this, "<=", (this as Column<T>).encode(value))
    }

    /** 小于或等于上界，与 [le] 等价，提供常见 SQL 写法。 */
    infix fun <T : Comparable<T>> Column<out T?>.lte(value: T) {
        this.le(value)
    }

    /** 按绑定的 LIKE 模式匹配，允许文本或可空文本列；百分号和下划线保留通配符含义。 */
    @Suppress("UNCHECKED_CAST")
    infix fun Column<out String?>.like(pattern: String) {
        conditions.comparison(this, "LIKE", (this as Column<String>).encode(pattern))
    }

    /** 匹配空值，包括左连接中没有关联记录的列。 */
    fun Column<*>.isNull() {
        conditions.isNull(this)
    }

    /** 筛选有值的列。 */
    fun Column<*>.isNotNull() {
        conditions.isNotNull(this)
    }

    /** 匹配至多 1000 个候选值；空集合不匹配任何行，集合中的空值单独匹配 IS NULL。 */
    infix fun <T> Column<T>.inList(values: Collection<T>) {
        conditions.inList(this, values)
    }

    /** 子组内所有条件都必须满足，空组会报错。 */
    fun and(block: Where.() -> Unit) {
        conditions.and {
            val where = Where(this)
            block(where)
        }
    }

    /** 子组内至少满足一项，空组会报错。 */
    fun or(block: Where.() -> Unit) {
        conditions.or {
            val where = Where(this)
            block(where)
        }
    }
}

/** 用类型安全声明配置 [ResultQuery]，返回绑定当前会话、可执行的 [TypedQuery]。 */
fun <T> ResultQuery<T>.query(configure: TypedQuery<T>.() -> Unit = {}): TypedQuery<T> =
    TypedQuery(this).apply(configure)

/** 直接从表映射创建绑定当前会话的类型安全查询，复用该表的显式投影、主键与逻辑删除规则。 */
fun <T : Any, K : Any> SqlSession.query(
    table: SqlTable<T, K>,
    configure: TypedQuery<T>.() -> Unit = {},
): TypedQuery<T> = repository(table).query(configure)
