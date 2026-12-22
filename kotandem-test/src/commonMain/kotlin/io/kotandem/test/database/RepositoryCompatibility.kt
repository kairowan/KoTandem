package io.kotandem.test.database

import io.kotandem.data.repository.Column
import io.kotandem.data.repository.ManagedColumns
import io.kotandem.data.repository.SqlTable
import io.kotandem.data.repository.repository
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.Propagation

/** 记录共享数据库兼容性套件实际通过的检查名称，供适配器测试附加上下文。 */
data class RepositoryCompatibilityReport(val checks: List<String>)

/** 数据库兼容性套件使用的实体，覆盖标量、托管字段和逻辑删除投影。 */
private data class CompatibilityRow(
    val id: String,
    val name: String,
    val category: String,
    val deleted: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * Project Name: KoTandem
 * Class Name: RepositoryCompatibilitySuite
 * Description: 在一套独立表映射上执行三数据库共用的 CRUD、批量、分页、乐观锁、逻辑删除和事务回归。
 *
 * 本套件会创建并删除 `<prefix>_items` 与 `<prefix>_versioned`，调用方必须提供隔离的临时数据库和唯一前缀。
 * 不覆盖各数据库独有的迁移、目录、通知和流式接口，那些能力由适配器自己的集成测试验收。
 */
class RepositoryCompatibilitySuite {
    /** 在 [database] 上运行完整套件，成功返回检查清单；失败抛出异常且不掩盖原始错误。 */
    suspend fun run(
        database: Database,
        prefix: String = "kotandem_compat",
        schema: String? = null,
    ): RepositoryCompatibilityReport {
        require(prefix.matches(Regex("[a-z][a-z0-9_]{0,40}"))) { "Invalid compatibility table prefix" }
        require(schema == null || schema.matches(Regex("[a-z][a-z0-9_]{0,62}"))) { "Invalid compatibility schema" }
        val name = "${prefix}_items"
        val versionName = "${prefix}_versioned"
        val dialect = database.dialect
        val identifier = { value: String -> dialect.quoteIdentifier(value) }
        val tablePath = if (schema == null) name else "$schema.$name"
        val tableSql = if (schema == null) identifier(name) else "${identifier(schema)}.${identifier(name)}"
        val versionSql = if (schema == null) identifier(versionName) else {
            "${identifier(schema)}.${identifier(versionName)}"
        }
        val versionPath = if (schema == null) versionName else "$schema.$versionName"
        val id = Column<String>("id", SqlParameter::text)
        val itemName = Column<String>("name", SqlParameter::text)
        val category = Column<String>("category", SqlParameter::text)
        val deleted = Column<Boolean>("deleted", SqlParameter::boolean)
        val createdAt = Column<Long>("created_at", SqlParameter::long)
        val updatedAt = Column<Long>("updated_at", SqlParameter::long)
        val table = SqlTable(
            tablePath,
            id,
            listOf(id, itemName, category, deleted, createdAt, updatedAt),
            setOf(itemName, category),
            ManagedColumns(deleted = deleted, createdAt = createdAt, updatedAt = updatedAt),
        ) {
            CompatibilityRow(
                text("id"), text("name"), text("category"), boolean("deleted"),
                long("created_at"), long("updated_at"),
            )
        }
        val version = Column<Long>("version", SqlParameter::long)
        val versionedName = Column<String>("name", SqlParameter::text)
        val versioned = SqlTable(
            versionPath,
            id,
            listOf(id, versionedName, version),
            setOf(versionedName),
            ManagedColumns(version = version),
        ) { Triple(text("id"), text("name"), long("version")) }
        val checks = mutableListOf<String>()
        database.transaction {
            fetch("DROP TABLE IF EXISTS $tableSql")
            fetch("DROP TABLE IF EXISTS $versionSql")
            fetch(
                "CREATE TABLE $tableSql (" +
                    "${identifier("id")} VARCHAR(64) PRIMARY KEY, " +
                    "${identifier("name")} VARCHAR(200) NOT NULL, " +
                    "${identifier("category")} VARCHAR(64) NOT NULL, " +
                    "${identifier("deleted")} BOOLEAN NOT NULL DEFAULT FALSE, " +
                    "${identifier("created_at")} BIGINT NOT NULL, " +
                    "${identifier("updated_at")} BIGINT NOT NULL)",
            )
            fetch(
                "CREATE TABLE $versionSql (" +
                    "${identifier("id")} VARCHAR(64) PRIMARY KEY, " +
                    "${identifier("name")} VARCHAR(200) NOT NULL, " +
                    "${identifier("version")} BIGINT NOT NULL DEFAULT 0)",
            )
        }
        try {
            val first = database.transaction {
                repository(table).insert("1") {
                    set(itemName, "Ada")
                    set(category, "alpha")
                }
            }
            check(first.name == "Ada" && first.category == "alpha" && !first.deleted)
            check(first.createdAt > 0L && first.updatedAt > 0L)
            check(database.transaction { repository(table).findById("1") } == first)
            checks += "insert/findById"

            val inserted = database.transaction {
                repository(table).insertAll(listOf("2", "3"), key = { it }) { value ->
                    set(itemName, "User $value")
                    set(category, "batch")
                }
            }
            check(inserted == 2)
            val updated = database.transaction {
                repository(table).updateAll(
                    listOf("2" to "Batch Two", "3" to "Batch Three"),
                    key = { it.first },
                ) { set(itemName, it.second) }
            }
            check(updated == 2)
            val ordered = database.transaction {
                repository(table).findByIds(listOf("3", "1", "3", "missing")) { it.id }
            }
            check(ordered.map { it.id } == listOf("3", "1"))
            checks += "insertAll/updateAll/findByIds"

            val page = database.transaction {
                repository(table).page(size = 1) { eq(category, "batch") }
            }
            check(page.items.size == 1 && page.nextOffset == 1L)
            val cursor = database.transaction {
                repository(table).cursorBy(id, size = 1, after = "2", keyOf = { it.id }) {
                    eq(category, "batch")
                }
            }
            check(cursor.items.map { it.id } == listOf("3") && cursor.nextCursor == null && !cursor.hasMore)
            check(database.transaction { repository(table).list(limit = 10) }.size == 3)
            checks += "page/list/cursorBy"

            val updatedName = database.transaction {
                repository(table).updateById("1") {
                    set(itemName, "Ada II")
                    set(category, "alpha")
                }
            }
            check(updatedName?.name == "Ada II")
            checks += "updateById"

            check(database.transaction {
                repository(versioned).insert("v1") { set(versionedName, "Initial") } ==
                    Triple("v1", "Initial", 0L)
            })
            val updatedLock = database.transaction {
                repository(versioned).updateById("v1", 0L) { set(versionedName, "Updated") }
            }
            check(updatedLock == Triple("v1", "Updated", 1L))
            check(database.transaction {
                repository(versioned).updateById("v1", 0L) { set(versionedName, "Stale") }
            } == null)
            checks += "optimisticLock"

            val upserted = database.transaction {
                repository(table).upsertAll(
                    listOf("2" to "Upserted Two", "4" to "Upserted Four"),
                    key = { it.first },
                    conflictOn = listOf(id),
                    update = setOf(itemName),
                ) { row ->
                    set(itemName, row.second)
                    set(category, "batch")
                }
            }
            check(upserted == 2)
            check(database.transaction { repository(table).findById("2")?.name } == "Upserted Two")
            check(database.transaction { repository(table).findById("4")?.name } == "Upserted Four")
            checks += "upsertAll"

            val removed = database.transaction { repository(table).deleteById("1") }
            check(removed?.id == "1")
            check(database.transaction { repository(table).findById("1") } == null)
            check(database.transaction {
                repository(table).upsertAll(
                    listOf("1" to "Revived"),
                    key = { it.first },
                    conflictOn = listOf(id),
                    update = setOf(itemName),
                ) { row ->
                    set(itemName, row.second)
                    set(category, "alpha")
                }
            } == 0)
            check(database.transaction { repository(table).list(limit = 20) }.none { it.id == "1" })
            checks += "logicalDelete"

            val rolledBack = expectFailure {
                database.transaction {
                    repository(table).insert("10") {
                        set(itemName, "Rollback")
                        set(category, "tx")
                    }
                    error("rollback outer")
                }
            }
            check(rolledBack)
            check(database.transaction { repository(table).findById("10") } == null)
            checks += "transactionRollback"

            database.transaction {
                repository(table).insert("11") {
                    set(itemName, "Outer")
                    set(category, "tx")
                }
                check(expectFailure {
                    database.transaction(Propagation.NESTED) {
                        repository(table).insert("12") {
                            set(itemName, "Savepoint")
                            set(category, "tx")
                        }
                        error("rollback nested")
                    }
                })
                repository(table).insert("13") {
                    set(itemName, "Joined")
                    set(category, "tx")
                }
                database.transaction(Propagation.REQUIRED) {
                    repository(table).insert("14") {
                        set(itemName, "Required")
                        set(category, "tx")
                    }
                }
            }
            check(database.transaction { repository(table).findById("11") } != null)
            check(database.transaction { repository(table).findById("12") } == null)
            check(database.transaction { repository(table).findById("14") }?.name == "Required")
            checks += "nestedSavepoint/requiredJoin"
        } catch (failure: Throwable) {
            throw IllegalStateException("Compatibility check failed after ${checks.lastOrNull() ?: "setup"}", failure)
        } finally {
            database.transaction {
                fetch("DROP TABLE IF EXISTS $versionSql")
                fetch("DROP TABLE IF EXISTS $tableSql")
            }
        }
        return RepositoryCompatibilityReport(checks.toList())
    }
}

private suspend fun expectFailure(block: suspend () -> Unit): Boolean = try {
    block()
    false
} catch (cancelled: kotlinx.coroutines.CancellationException) {
    throw cancelled
} catch (_: IllegalStateException) {
    true
}
