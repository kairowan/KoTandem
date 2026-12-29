package io.kotandem.data.repository

import io.kotandem.data.dialect.MySqlDialect
import io.kotandem.data.dialect.PostgresDialect
import io.kotandem.data.dialect.SqlDialect
import io.kotandem.data.dialect.SqliteDialect
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlResult
import io.kotandem.data.statement.SqlRow
import io.kotandem.data.transaction.PrimaryKeyRead
import io.kotandem.data.transaction.RepositoryContext
import io.kotandem.data.transaction.SqlSession

private const val MAX_IN_VALUES = 1000
private val SQL_IDENTIFIER = Regex("[a-z][a-z0-9_]{0,62}")

private fun requireIdentifier(name: String) {
    require(name.matches(SQL_IDENTIFIER)) { "Invalid SQL identifier" }
}

/** 带类型编码器的列描述，按对象身份验证所属表。 */
class Column<T>(val name: String, internal val encode: (T) -> SqlParameter) : Expression<T> {
    init {
        requireIdentifier(name)
    }

    internal fun sql(dialect: SqlDialect): String = dialect.quoteIdentifier(name)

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

    private val path: List<String> = name.split('.').also { parts ->
        require(parts.isNotEmpty() && parts.size <= 2) { "Invalid SQL table name" }
        parts.forEach(::requireIdentifier)
    }
    internal val fields = columns.toList()
    internal val allowed = writable.toSet()
    internal val names = fields.map { it.name }
    private val indices = names.withIndex().associate { it.value to it.index }

    init {
        require(id in fields && indices.size == fields.size)
        require(id !in allowed && fields.containsAll(allowed))
        require(managed.columns.all { it in fields && it !in allowed && it !== id }) { "Invalid managed column" }
    }

    internal fun sql(dialect: SqlDialect): String = path.joinToString(".") { dialect.quoteIdentifier(it) }

    internal fun fieldSql(dialect: SqlDialect): Map<Column<*>, String> =
        fields.associateWith { it.sql(dialect) }

    internal fun projection(dialect: SqlDialect): String =
        fields.joinToString { it.sql(dialect) }

    private val postgres by lazy { TableSql(this, PostgresDialect) }
    private val mysql by lazy { TableSql(this, MySqlDialect) }
    private val sqlite by lazy { TableSql(this, SqliteDialect) }

    // 自定义方言可能随上下文改变。只有内置单例可跨会话复用无绑定参数的单表描述。
    internal fun statements(dialect: SqlDialect): TableSql = when {
        dialect === PostgresDialect -> postgres
        dialect === MySqlDialect -> mysql
        dialect === SqliteDialect -> sqlite
        else -> TableSql(this, dialect)
    }

    internal fun decodeSingle(result: SqlResult): T? = result.oneOrNull(names, indices, decode)

    /** 独立主键读取可由驱动执行单语句事务，已有事务内复用当前会话。 */
    suspend fun findById(context: RepositoryContext, key: K): T? {
        val sql = statements(context.dialect).lookup
        return context.readById(PrimaryKeyRead(sql, { id.encode(key) }, ::decodeSingle))
    }
}

/** 固定单表投影和主键条件。联表、筛选和写入参数始终由各次调用独立构造。 */
internal class TableSql(table: SqlTable<*, *>, val dialect: SqlDialect) {
    val source = QuerySource(table, dialect)
    val id = source.fields.getValue(table.id)
    val active = source.active?.let { " AND $it" }.orEmpty()
    val lookup by lazy {
        "SELECT ${source.projection} FROM ${source.from} WHERE $id = ${dialect.placeholder(1)}$active"
    }
    val upsertGuard by lazy {
        table.managed.active(source.fields.mapValues { (_, column) -> "${source.from}.$column" })
    }
    val initial by lazy { table.managed.initial(dialect) }
    val changes by lazy { table.managed.changes(dialect, source.fields) }

    // 只有一个可写列时，每个非空赋值都对应同一条语句。只缓存内置方言的 SQL，不保留会话和参数。
    val singleUpdate by lazy {
        if (table.allowed.size == 1 && table.managed.version == null &&
            (dialect === PostgresDialect || dialect === SqliteDialect)
        ) update(table.allowed, "") else null
    }

    fun update(columns: Set<Column<*>>, guard: String): String {
        val assignments = columns.mapIndexed { index, field ->
            "${source.fields.getValue(field)} = ${dialect.placeholder(index + 1)}"
        } + changes.map { (column, value) -> "$column = $value" }
        val where = "$id = ${dialect.placeholder(columns.size + 1)}$active"
        val sql = "UPDATE ${source.from} SET ${assignments.joinToString()} WHERE $where$guard"
        return if (dialect.capabilities.supportsReturning) "$sql RETURNING ${source.projection}" else sql
    }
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

/** 按当前会话方言生成参数化 SQL 的事务内仓储，禁止隐式全表更新和删除。 */
class SqlRepository<T : Any, K : Any> internal constructor(
    private val session: SqlSession,
    private val table: SqlTable<T, K>,
    private val statements: TableSql = table.statements(session.dialect),
) : SqlQuery<T>(
    session, statements.source, { table.decode(it.first()) },
) {
    private val dialect = statements.dialect
    private val tableSql = statements.source.from
    private val columnSql = statements.source.fields
    private val projection = statements.source.projection
    private val active = statements.active
    private val canReturn: Boolean = dialect.capabilities.supportsReturning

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
            val placeholders = parameters.indices.joinToString { dialect.placeholder(it + 1) }
            val sql = "SELECT $projection FROM $tableSql " +
                "WHERE ${statements.id} IN ($placeholders)$active"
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
        if (canReturn) return insertRows(batch, projection).one(table.names, table.decode)
        val affected = session.execute(insertStatement(batch, "", null), *batch.parameters.toTypedArray())
        check(affected == 1) { "Insert did not affect one row" }
        return checkNotNull(selectById(id, includeDeleted = false)) { "Inserted row unavailable" }
    }

    /** 用一条 INSERT 写入至多 1000 行，返回实际插入数。所有行必须提供相同的可写字段。 */
    suspend fun <R> insertAll(rows: List<R>, key: (R) -> K, values: Assignments.(R) -> Unit): Int {
        if (rows.isEmpty()) return 0
        val batch = batch(rows, key, false, values)
        if (canReturn) return insertRows(batch, "1 AS inserted").values.size
        return session.execute(insertStatement(batch, "", null), *batch.parameters.toTypedArray())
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
        val changes = batch.fields.filter(update::contains).map {
            val column = it.sql(dialect)
            column to dialect.insertedValue(column)
        } + statements.changes
        if (!canReturn) {
            require(conflictOn.all { it === table.id || it in batch.fields }) {
                "This dialect requires conflict columns to be inserted"
            }
        }
        val conflict = dialect.upsertClause(conflictOn.map { it.sql(dialect) }, changes, statements.upsertGuard)
        if (canReturn) {
            val sql = insertStatement(batch, conflict, "1 AS upserted")
            return session.fetch(sql, *batch.parameters.toTypedArray()).values.size
        }
        session.execute(insertStatement(batch, conflict, null), *batch.parameters.toTypedArray())
        return countUpsertMatches(batch, conflictOn)
    }

    private fun insertStatement(batch: Batch, conflict: String, returning: String?): String {
        val managedInitial = statements.initial
        val names = (listOf(table.id) + batch.fields + managedInitial.keys).joinToString {
            columnSql.getValue(it)
        }
        val tuples = batch.keys.joinToString { start ->
            val params = (start..start + batch.fields.size).map { dialect.placeholder(it) }
            (params + managedInitial.values).joinToString(prefix = "(", postfix = ")")
        }
        val suffix = returning?.let { " RETURNING $it" }.orEmpty()
        return "INSERT INTO $tableSql ($names) VALUES $tuples$conflict$suffix"
    }

    private suspend fun insertRows(batch: Batch, returning: String): SqlResult {
        return session.fetch(insertStatement(batch, "", returning), *batch.parameters.toTypedArray())
    }

    private suspend fun selectById(id: K, includeDeleted: Boolean): T? {
        val condition = if (includeDeleted) "" else active
        val sql = "SELECT $projection FROM $tableSql " +
            "WHERE ${statements.id} = ${dialect.placeholder(1)}$condition"
        return table.decodeSingle(session.fetch(sql, table.id.encode(id)))
    }

    private suspend fun countUpsertMatches(batch: Batch, conflictOn: List<Column<*>>): Int {
        val parameters = mutableListOf<SqlParameter>()
        val predicates = batch.keys.joinToString(" OR ") { start ->
            conflictOn.joinToString(" AND ", prefix = "(", postfix = ")") { column ->
                val position = if (column === table.id) start else start + batch.fields.indexOf(column) + 1
                parameters.add(batch.parameters[position - 1])
                "${column.sql(dialect)} = ${dialect.placeholder(parameters.size)}"
            }
        }
        val sql = "SELECT COUNT(*) AS upserted FROM $tableSql WHERE ($predicates)$active"
        return session.fetch(sql, *parameters.toTypedArray()).one(listOf("upserted")) { int("upserted") }
    }

    /** 在一条语句内按主键逐行更新，返回实际匹配数。版本表必须逐行使用带版本的更新。 */
    suspend fun <R> updateAll(rows: List<R>, key: (R) -> K, values: Assignments.(R) -> Unit): Int {
        require(table.managed.version == null) { "Versioned updates require updateById" }
        if (rows.isEmpty()) return 0
        val batch = batch(rows, key, true, values)
        require(batch.parameters.size + batch.keys.size <= 65535) { "Too many batch parameters" }
        val changes = batch.fields.mapIndexed { index, field ->
            val cases = batch.keys.joinToString(" ") { start ->
                "WHEN ${dialect.placeholder(start)} THEN ${dialect.placeholder(start + index + 1)}"
            }
            "${field.sql(dialect)} = CASE ${statements.id} $cases ELSE ${field.sql(dialect)} END"
        } + statements.changes.map { (column, value) -> "$column = $value" }
        val parameters = batch.parameters + batch.keys.map { batch.parameters[it - 1] }
        val ids = batch.keys.mapIndexed { index, _ ->
            dialect.placeholder(batch.parameters.size + index + 1)
        }.joinToString()
        val sql = "UPDATE $tableSql SET ${changes.joinToString()} " +
            "WHERE ${statements.id} IN ($ids)$active"
        if (!canReturn) return session.execute(sql, *parameters.toTypedArray())
        return session.fetch("$sql RETURNING 1 AS updated", *parameters.toTypedArray()).values.size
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
        val entries = Assignments(table.allowed).apply(values).entries
        require(entries.isNotEmpty()) { "Empty update" }
        val guard = table.managed.guard(dialect, expectedVersion, entries.size + 2)
        val single = statements.singleUpdate
        if (single != null) {
            return table.decodeSingle(session.fetch(single, entries.values.single(), table.id.encode(id)))
        }
        val sql = statements.update(entries.keys, guard)
        val params = entries.values + keyParameters(id, expectedVersion)
        if (canReturn) return table.decodeSingle(session.fetch(sql, *params.toTypedArray()))
        val affected = session.execute(sql, *params.toTypedArray())
        return if (affected == 0) null else selectById(id, includeDeleted = false)
    }

    /** 删除指定主键。启用逻辑删除时只修改状态，版本表必须提供旧版本。 */
    suspend fun deleteById(id: K, expectedVersion: Long? = null): T? {
        val guard = table.managed.guard(dialect, expectedVersion, 2)
        val operation = table.managed.deleted?.let {
            val changes = listOf("${it.sql(dialect)} = TRUE") +
                statements.changes.map { (column, value) -> "$column = $value" }
            "UPDATE $tableSql SET ${changes.joinToString()}"
        } ?: "DELETE FROM $tableSql"
        val where = "${statements.id} = ${dialect.placeholder(1)}$active"
        val sql = "$operation WHERE $where$guard"
        val parameters = keyParameters(id, expectedVersion).toTypedArray()
        if (canReturn) return table.decodeSingle(session.fetch("$sql RETURNING $projection", *parameters))
        val before = session.fetch(
            "SELECT $projection FROM $tableSql WHERE ${statements.id} = ${dialect.placeholder(1)}$active FOR UPDATE",
            table.id.encode(id),
        ).oneOrNull(table.names, table.decode) ?: return null
        val affected = session.execute(sql, *parameters)
        if (affected == 0) return null
        return if (table.managed.deleted != null) selectById(id, includeDeleted = true) else before
    }

    private fun keyParameters(id: K, expectedVersion: Long?): List<SqlParameter> =
        listOfNotNull(table.id.encode(id), expectedVersion?.let { SqlParameter.long(it) })
}

/** 每行从主键开始连续绑定，记录主键占位符序号以复用同一批参数。 */
private class Batch(val fields: List<Column<*>>, val keys: List<Int>, val parameters: List<SqlParameter>)

/** 将表映射绑定到已有事务，避免多个仓储操作隐式开辟独立事务。 */
fun <T : Any, K : Any> SqlSession.repository(table: SqlTable<T, K>): SqlRepository<T, K> = SqlRepository(this, table)
