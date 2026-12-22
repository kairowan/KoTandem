package io.kotandem.data.repository

import io.kotandem.data.dialect.SqlDialect
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.statement.SqlRow
import io.kotandem.data.transaction.SqlSession

/** 返回一页记录和下一页偏移，末页的 nextOffset 为空。 */
class Page<T> internal constructor(val items: List<T>, val nextOffset: Long?)

/** 保存连接来源与绑定参数。每次追加一张表都保留原查询，列对象唯一标识所属表。 */
internal class QuerySource private constructor(
    val tables: List<SqlTable<*, *>>,
    val from: String,
    val fields: Map<Column<*>, String>,
    val bindings: List<SqlParameter>,
    private val dialect: SqlDialect,
) {
    constructor(table: SqlTable<*, *>, dialect: SqlDialect) :
        this(listOf(table), table.sql(dialect), table.fieldSql(dialect), emptyList(), dialect)

    val keys = tables.map { it.id }
    val active = tables.first().managed.active(fields)

    // 序号别名不会受同名列或数据库标识符长度限制影响。
    val aliases = tables.mapIndexed { index, table ->
        table.names.mapIndexed { i, name ->
            name to if (tables.size == 1) name else "${alias(index)}$i"
        }.toMap()
    }
    val projection = if (tables.size == 1) tables.first().projection(dialect) else tables.flatMapIndexed { i, table ->
        table.fields.map { "${fields.getValue(it)} AS ${aliases[i].getValue(it.name)}" }
    }.joinToString()

    private fun alias(index: Int): String = when (index) {
        0 -> "l"
        1 -> "r"
        else -> "t${index}_"
    }

    fun join(
        table: SqlTable<*, *>,
        local: Column<*>,
        foreign: Column<*>,
        outer: Boolean,
        on: Conditions.() -> Unit,
    ): QuerySource {
        require(local in fields && foreign in table.fields) { "Join columns belong to the wrong table" }
        require(table.fields.none { it in fields }) { "Join requires distinct column instances" }
        val first = tables.size == 1
        val existing = if (first) fields.mapValues { "l.${it.value}" } else fields
        val alias = alias(tables.size)
        val columns = existing + table.fields.associateWith { "$alias.${it.sql(dialect)}" }
        val match = Conditions(columns, bindings.size, dialect).apply(on)
        val kind = if (outer) "LEFT" else "INNER"
        val sql = (if (first) "$from l" else from) +
            " $kind JOIN ${table.sql(dialect)} $alias ON ${columns.getValue(local)} = ${columns.getValue(foreign)}" +
            listOfNotNull(table.managed.active(columns), match.predicate().ifEmpty { null }).joinToString("") { " AND $it" }
        return QuerySource(tables + table, sql, columns, bindings + match.parameters, dialect)
    }
}

/** 实体、投影和分组共用有界读取与分页，每次调用都创建独立条件。 */
open class ResultQuery<T> internal constructor(
    private val session: SqlSession,
    private val source: QuerySource,
    private val projection: String,
    private val groups: List<Column<*>>?,
    private val aggregates: Map<Aggregate<*>, String>,
    private val decode: (SqlResult) -> List<T>,
) {
    private val dialect: SqlDialect get() = session.dialect

    /** 获取 1 至 1000 条记录，偏移量从零开始。 */
    suspend fun list(limit: Int = 50, offset: Long = 0, filter: Selection.() -> Unit = {}): List<T> {
        require(limit in 1..1000 && offset >= 0)
        return read(limit, offset, filter)
    }

    /** 单次查询多读一行判断是否还有下一页，关联按结果行分页，分组按组分页。 */
    suspend fun page(size: Int = 50, offset: Long = 0, filter: Selection.() -> Unit = {}): Page<T> {
        require(size in 1..1000 && offset in 0..Long.MAX_VALUE - size)
        val rows = read(size + 1, offset, filter)
        return if (rows.size > size) Page(rows.take(size), offset + size) else Page(rows, null)
    }

    /**
     * 以 [key] 为排序键做稳定键集分页。顺序固定为 [descending] 指定的升序或降序，
     * [filter] 内调用 `orderBy` 会被拒绝；[key] 必须是当前查询中的非空唯一列，通常是主键。
     *
     * [size] 允许 1 至 1000，默认 50。查询多读取一行判断 [CursorPage.hasMore]；
     * [CursorPage.nextCursor] 是本次实际返回的最后一项的键，不是多读取的探测项，末页和空结果为 null。
     * 首屏传 `after = null`，续页传上一页的 `nextCursor`：升序比较 `key > after`，降序比较 `key < after`。
     * 键值经过列编码器绑定为参数，筛选值和键值均不拼接进 SQL。
     *
     * 调用方负责保证 [key] 在全部筛选结果中唯一且非空；同值会导致跨页重复或跳过。
     * [K] 非空，因此可空列或外连接后可能为 NULL 的列不能作为键。分组或聚合查询不支持键集分页。
     * [keyOf] 从返回记录提取同一个键；若返回记录与键不匹配，续页位置不可信。
     */
    suspend fun <K : Any> cursorBy(
        key: Column<K>,
        size: Int = 50,
        after: K? = null,
        descending: Boolean = false,
        keyOf: (T) -> K,
        filter: Selection.() -> Unit = {},
    ): CursorPage<T, K> {
        require(size in 1..1000) { "Invalid cursor page size" }
        require(groups == null) { "Cursor pagination requires an ungrouped query" }
        require(key in source.fields) { "Column outside query" }
        val selection = Selection(source.fields, source.bindings.size, aggregates, dialect).apply(filter)
        val cursor = after?.let { key.encode(it) }
        val suffix = selection.cursorSuffix(source.active, key, descending, cursor)
        val params = source.bindings + selection.parameters
        require(params.size <= 65533) { "Too many query parameters" }
        val sql = "SELECT $projection FROM ${source.from}$suffix LIMIT ${dialect.placeholder(params.size + 1)}"
        val rows = decode(session.fetch(sql, *params.toTypedArray(), SqlParameter.int(size + 1)))
        if (rows.size <= size) return CursorPage(rows, null, false)
        return CursorPage(rows.take(size), keyOf(rows[size - 1]), true)
    }

    private suspend fun read(limit: Int, offset: Long, filter: Selection.() -> Unit): List<T> {
        val selection = Selection(source.fields, source.bindings.size, aggregates, dialect).apply(filter)
        val params = source.bindings + selection.parameters
        require(params.size <= 65533) { "Too many query parameters" }
        val sql = "SELECT $projection FROM ${source.from}" + selection.suffix(source.keys, groups, source.active) +
            " LIMIT ${dialect.placeholder(params.size + 1)} OFFSET ${dialect.placeholder(params.size + 2)}"
        return decode(session.fetch(sql, *params.toTypedArray(), SqlParameter.int(limit), SqlParameter.long(offset)))
    }
}

/** 支持连续等值连接、字段投影和聚合的事务查询。 */
open class SqlQuery<T> internal constructor(
    private val session: SqlSession,
    private val source: QuerySource,
    private val decode: (List<SqlRow>) -> T,
) : ResultQuery<T>(session, source, source.projection, null, emptyMap(), { result ->
    result.mapped(source.aliases, decode)
}) {
    /** 用任一已有表的同类型列连接新表，附加条件进入本次 ON。 */
    fun <R : Any, V> innerJoin(
        other: SqlTable<R, *>,
        local: Column<V>,
        foreign: Column<V>,
        on: Conditions.() -> Unit = {},
    ): SqlQuery<Pair<T, R>> {
        val joined = source.join(other, local, foreign, false, on)
        return SqlQuery(session, joined) { rows -> decode(rows) to other.decode(rows[source.tables.size]) }
    }

    /** 左连接保留已有行，未匹配右表主键时新增的实体为 null。 */
    fun <R : Any, V> leftJoin(
        other: SqlTable<R, *>,
        local: Column<V>,
        foreign: Column<V>,
        on: Conditions.() -> Unit = {},
    ): SqlQuery<Pair<T, R?>> {
        val joined = source.join(other, local, foreign, true, on)
        return SqlQuery(session, joined) { rows ->
            val right = rows[source.tables.size]
            decode(rows) to right.textOrNull(other.id.name)?.let { other.decode(right) }
        }
    }

    /** 只读取声明的表达式。选择聚合时，普通列作为分组键。 */
    fun <R> select(vararg expressions: Expression<*>, map: ProjectedRow.() -> R): ResultQuery<R> =
        project(session, source, expressions.toList(), map)

    /** 统计筛选后的行数。指定列时只计非空值，左连接可传右表主键。 */
    suspend fun count(column: Column<*>? = null, filter: Conditions.() -> Unit = {}): Long {
        val count = countOf(column)
        return select(count) { this[count] }.list(limit = 1) { filter() }.single()
    }
}
