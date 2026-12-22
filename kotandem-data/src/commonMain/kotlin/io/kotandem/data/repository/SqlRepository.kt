package io.kotandem.data.repository

import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.statement.SqlRow
import io.kotandem.data.transaction.PrimaryKeyRead
import io.kotandem.data.transaction.RepositoryContext
import io.kotandem.data.transaction.SqlSession

private const val MAX_IN_VALUES = 1000

private fun identifier(name: String): String {
    require(name.matches(Regex("[a-z][a-z0-9_]{0,62}"))) { "Invalid SQL identifier" }
    return "\"$name\""
}

/** 带类型编码器的列描述，按对象身份验证所属表。 */
class Column<T>(val name: String, internal val encode: (T) -> SqlParameter) : Expression<T> {
    internal val sql = identifier(name)

    /** 作为排序项时按降序排列。 */
    fun desc(): SortOrder = SortOrder(this, descending = true)

    /** 作为排序项时按升序排列。 */
    fun asc(): SortOrder = SortOrder(this, descending = false)
}

/** 声明显式投影和允许修改的字段，主键仅允许在新增时指定。 */
class SqlTable<T : Any, K : Any>(
    name: String,
    internal val id: Column<K>,
    columns: List<Column<*>>,
    writable: Set<Column<*>>,
    internal val managed: ManagedColumns,
    internal val decode: SqlRow.() -> T,
) {
    /** 省略托管列时保留普通表的读写行为。 */
    constructor(
        name: String,
        id: Column<K>,
        columns: List<Column<*>>,
        writable: Set<Column<*>>,
        decode: SqlRow.() -> T,
    ) : this(name, id, columns, writable, ManagedColumns(), decode)

    internal val sql = name.split('.').joinToString(".", transform = ::identifier)
    internal val fields = columns.toList()
    internal val allowed = writable.toSet()
    internal val names = fields.map { it.name }
    internal val projection = fields.joinToString { it.sql }
    internal val fieldSql = fields.associateWith { it.sql }

    init {
        require(id in fields && names.distinct().size == fields.size)
        require(id !in allowed && fields.containsAll(allowed))
        require(managed.initial.keys.all { it in fields && it !in allowed && it !== id }) { "Invalid managed column" }
    }

    internal val source = QuerySource(this)
    internal val active = managed.active(fieldSql)?.let { " AND $it" }.orEmpty()
    internal val byId = "${id.sql} = \$1$active"
    private val selectById = "SELECT $projection FROM $sql WHERE $byId"

    /** 独立主键读取可由驱动执行单语句事务，已有事务内复用当前会话。 */
    suspend fun findById(context: RepositoryContext, key: K): T? =
        context.readById(PrimaryKeyRead(selectById, { id.encode(key) }) { it.oneOrNull(names, decode) })
}

/** 收集写入白名单内的赋值，同一字段只能赋值一次。 */
class Assignments internal constructor(private val allowed: Set<Column<*>>) {
    internal val entries = linkedMapOf<Column<*>, SqlParameter>()

    /** 字段类型决定参数类型。 */
    fun <T> set(column: Column<T>, value: T) {
        require(column in allowed && column !in entries) { "Column is read-only, unknown or already set" }
        entries[column] = column.encode(value)
    }
}

/** PostgreSQL 参数和 RETURNING 语义的事务内仓储，禁止隐式全表更新和删除。 */
class SqlRepository<T : Any, K : Any> internal constructor(
    private val session: SqlSession,
    private val table: SqlTable<T, K>,
) : SqlQuery<T>(
    session, table.source, { table.decode(it.first()) },
) {
    /** 按主键读取一条记录。 */
    suspend fun findById(id: K): T? = table.findById(session, id)

    /**
     * 按主键批量读取，结果按 [ids] 中首次出现的顺序返回；重复编号只返回一次，不存在的编号省略。
     * 空列表不执行任何查询。键去重后按每片最多 1000 个绑定参数自动分片，沿用表的显式投影、
     * 逻辑删除条件与参数化绑定，不拼接主键值。
     *
     * [keyOf] 必须从返回记录提取真实主键，用于把驱动返回的无序行恢复成调用方顺序；提取错误会抛错。
     */
    suspend fun findByIds(ids: List<K>, keyOf: (T) -> K): List<T> {
        if (ids.isEmpty()) return emptyList()
        val unique = linkedMapOf<String?, K>()
        for (id in ids) {
            val encoded = table.id.encode(id).encoded
            if (encoded !in unique) unique[encoded] = id
        }
        val found = mutableMapOf<String?, T>()
        unique.values.chunked(MAX_IN_VALUES).forEach { chunk ->
            val parameters = chunk.map { table.id.encode(it) }
            val placeholders = parameters.indices.joinToString { "\$${it + 1}" }
            val sql = "SELECT ${table.projection} FROM ${table.sql} " +
                "WHERE ${table.id.sql} IN ($placeholders)${table.active}"
            val rows = session.fetch(sql, *parameters.toTypedArray()).many(table.names, table.decode)
            for (row in rows) {
                val key = table.id.encode(keyOf(row)).encoded
                check(key in unique) { "Batch result key was not requested" }
                found[key] = row
            }
        }
        return unique.keys.mapNotNull { found[it] }
    }

    /** 按主键新增，托管字段由仓储初始化，返回数据库实际写入的记录。 */
    suspend fun insert(id: K, values: Assignments.() -> Unit): T {
        val batch = batch(listOf(id), { it }, false) { values() }
        return insertRows(batch, table.projection).one(table.names, table.decode)
    }

    /** 用一条 INSERT 写入至多 1000 行，返回实际插入数。所有行必须提供相同的可写字段。 */
    suspend fun <R> insertAll(rows: List<R>, key: (R) -> K, values: Assignments.(R) -> Unit): Int {
        if (rows.isEmpty()) return 0
        return insertRows(batch(rows, key, false, values), "1 AS inserted").values.size
    }

    /**
     * 用一条 INSERT ... ON CONFLICT DO UPDATE 写入或更新至多 1000 行，返回实际插入或更新的行数。
     *
     * [conflictOn] 必须是非空且不重复的表列，最终必须由数据库中的唯一约束或唯一索引支撑；
     * [update] 是除冲突键外允许被 EXCLUDED 覆盖的列白名单，必须非空、属于可写列，
     * 且出现在每行的 [values] 赋值中。每行必须提供相同的可写字段并具有不同主键；
     * 绑定参数总数不得超过 65535。托管字段仍只由仓储初始化或刷新增量，不在白名单之内。
     *
     * 启用乐观锁（[ManagedColumns.version]）的表拒绝 upsert，须逐行调用 `updateById` 传入旧版本；
     * 启用逻辑删除的表只在冲突行未删除时更新，已删除的主键不会被复活且不计入返回值。
     * 空列表返回 0；空更新、越界白名单、重复主键或参数超限在发出 SQL 之前抛错。
     */
    suspend fun <R> upsertAll(
        rows: List<R>,
        key: (R) -> K,
        conflictOn: List<Column<*>>,
        update: Set<Column<*>>,
        values: Assignments.(R) -> Unit,
    ): Int {
        require(table.managed.version == null) { "Versioned upserts require per-row updates" }
        require(update.isNotEmpty()) { "Empty update" }
        require(update.all { it in table.allowed }) { "Updated column is read-only or unknown" }
        require(conflictOn.isNotEmpty() && conflictOn.distinct().size == conflictOn.size &&
            conflictOn.all { it in table.fields }) { "Conflict columns must be distinct table columns" }
        if (rows.isEmpty()) return 0
        val batch = batch(rows, key, true, values)
        require(batch.fields.containsAll(update)) { "Updated columns must be assigned in every row" }
        val changes = batch.fields.filter(update::contains).map { "${it.sql} = EXCLUDED.${it.sql}" } + table.managed.changes
        val conflict = conflictOn.joinToString(prefix = " ON CONFLICT (", postfix = ") DO UPDATE SET ") { it.sql } +
            changes.joinToString() + (table.managed.active(table.fieldSql)?.let { " WHERE $it" }.orEmpty())
        val sql = insertStatement(batch, conflict, "1 AS upserted")
        return session.fetch(sql, *batch.parameters.toTypedArray()).values.size
    }

    private fun insertStatement(batch: Batch, conflict: String, returning: String): String {
        val initial = table.managed.initial
        val names = (listOf(table.id) + batch.fields + initial.keys).joinToString { it.sql }
        val tuples = batch.keys.joinToString { start ->
            val params = (start..start + batch.fields.size).map { "\$$it" }
            (params + initial.values).joinToString(prefix = "(", postfix = ")")
        }
        return "INSERT INTO ${table.sql} ($names) VALUES $tuples$conflict RETURNING $returning"
    }

    private suspend fun insertRows(batch: Batch, returning: String): SqlResult {
        return session.fetch(insertStatement(batch, "", returning), *batch.parameters.toTypedArray())
    }

    /** 在一条语句内按主键逐行更新，返回实际匹配数。版本表必须逐行使用带版本的更新。 */
    suspend fun <R> updateAll(rows: List<R>, key: (R) -> K, values: Assignments.(R) -> Unit): Int {
        require(table.managed.version == null) { "Versioned updates require updateById" }
        if (rows.isEmpty()) return 0
        val batch = batch(rows, key, true, values)
        val changes = batch.fields.mapIndexed { index, field ->
            val cases = batch.keys.joinToString(" ") { start -> "WHEN \$$start THEN \$${start + index + 1}" }
            "${field.sql} = CASE ${table.id.sql} $cases ELSE ${field.sql} END"
        } + table.managed.changes
        val ids = batch.keys.joinToString { "\$$it" }
        val sql = "UPDATE ${table.sql} SET ${changes.joinToString()} WHERE ${table.id.sql} IN ($ids)${table.active} RETURNING 1 AS updated"
        return session.fetch(sql, *batch.parameters.toTypedArray()).values.size
    }

    private fun <R> batch(rows: List<R>, key: (R) -> K, update: Boolean, values: Assignments.(R) -> Unit): Batch {
        require(rows.size in 1..1000) { "Invalid batch size" }
        val parameters = mutableListOf<SqlParameter>()
        val seen = mutableSetOf<String>()
        var fields = emptyList<Column<*>>()
        val keys = rows.mapIndexed { index, row ->
            val entries = Assignments(table.allowed).apply { values(row) }.entries
            if (index == 0) {
                fields = entries.keys.toList()
                require(!update || fields.isNotEmpty()) { "Empty update" }
                require((fields.size + 1) * rows.size <= 65535) { "Too many batch parameters" }
            }
            require(entries.size == fields.size && fields.all(entries::containsKey)) { "Inconsistent batch columns" }
            val start = parameters.size + 1
            val id = table.id.encode(key(row))
            if (update) require(seen.add(requireNotNull(id.encoded))) { "Duplicate batch key" }
            parameters.add(id)
            fields.forEach { parameters.add(entries.getValue(it)) }
            start
        }
        return Batch(fields, keys, parameters)
    }

    /** 更新未启用乐观锁的记录，返回实际更新的行。 */
    suspend fun updateById(id: K, values: Assignments.() -> Unit): T? = updateById(id, null, values)

    /** 版本表使用主键和旧版本原子更新。记录不存在、已删除或版本过期时返回 null。 */
    suspend fun updateById(id: K, expectedVersion: Long?, values: Assignments.() -> Unit): T? {
        val guard = table.managed.guard(expectedVersion)
        val entries = Assignments(table.allowed).apply(values).entries
        require(entries.isNotEmpty()) { "Empty update" }
        val params = keyParameters(id, expectedVersion)
        val changes = entries.keys.mapIndexed { index, field ->
            "${field.sql} = \$${index + params.size + 1}"
        } + table.managed.changes
        val sql = "UPDATE ${table.sql} SET ${changes.joinToString()} WHERE ${table.byId}$guard RETURNING ${table.projection}"
        return session.fetch(sql, *(params + entries.values).toTypedArray()).oneOrNull(table.names, table.decode)
    }

    /** 删除指定主键。启用逻辑删除时只修改状态，版本表必须提供旧版本。 */
    suspend fun deleteById(id: K, expectedVersion: Long? = null): T? {
        val guard = table.managed.guard(expectedVersion)
        val operation = table.managed.deleted?.let {
            val changes = listOf("${it.sql} = TRUE") + table.managed.changes
            "UPDATE ${table.sql} SET ${changes.joinToString()}"
        } ?: "DELETE FROM ${table.sql}"
        val sql = "$operation WHERE ${table.byId}$guard RETURNING ${table.projection}"
        return session.fetch(sql, *keyParameters(id, expectedVersion).toTypedArray()).oneOrNull(table.names, table.decode)
    }

    private fun keyParameters(id: K, expectedVersion: Long?): List<SqlParameter> =
        listOfNotNull(table.id.encode(id), expectedVersion?.let { SqlParameter.long(it) })
}

/** 每行从主键开始连续绑定，记录主键占位符序号以复用同一批参数。 */
private class Batch(val fields: List<Column<*>>, val keys: List<Int>, val parameters: List<SqlParameter>)

/** 将表映射绑定到已有事务，避免多个仓储操作隐式开辟独立事务。 */
fun <T : Any, K : Any> SqlSession.repository(table: SqlTable<T, K>): SqlRepository<T, K> = SqlRepository(this, table)
