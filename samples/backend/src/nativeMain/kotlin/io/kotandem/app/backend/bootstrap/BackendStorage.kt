package io.kotandem.app.backend.bootstrap

import io.kotandem.app.backend.config.BackendDatabase
import io.kotandem.app.backend.config.BackendDriver
import io.kotandem.app.backend.migration.generatedMigrations
import io.kotandem.app.backend.migration.mysql.generatedMigrations as mysqlMigrations
import io.kotandem.app.backend.migration.sqlite.generatedMigrations as sqliteMigrations
import io.kotandem.app.backend.persistence.generatedSchema
import io.kotandem.core.logging.EventSink
import io.kotandem.data.mysql.connection.mysql
import io.kotandem.data.mysql.schema.MysqlMigrationAdapter
import io.kotandem.data.mysql.schema.validateMysqlSchema
import io.kotandem.data.postgres.connection.postgres
import io.kotandem.data.postgres.schema.PostgresMigrationAdapter
import io.kotandem.data.postgres.schema.validateSchema
import io.kotandem.data.schema.MigrationStatus
import io.kotandem.data.schema.TableSchema
import io.kotandem.data.sqlite.connection.sqlite
import io.kotandem.data.sqlite.schema.SqliteMigrationAdapter
import io.kotandem.data.sqlite.schema.validateSqliteSchema
import io.kotandem.data.statement.SqlTelemetry
import io.kotandem.data.transaction.Database
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

// 独立审计的完整命令序列。生成器或仓储改写 SQL 后必须重新核对会话副作用，不能自动扩大复用范围。
private val replayLookup = """
        SELECT request_body, response_body, expired
        FROM kotandem.lock_replay($1::text, $2::text, $3::text, $4::text, $5::text);
    """.trimIndent()

internal val profileTransaction = listOf(
    replayLookup,
    """UPDATE "kotandem"."users" SET "username" = $1 WHERE "id" = $2 RETURNING "id", "username", "avatar"""",
    """
        INSERT INTO kotandem.idempotency_keys
            (procedure, principal, idempotency_key, request_body, response_body, expires_at, tenant)
        VALUES
            ($1, $2, $3, $4, $5,
             now() + ($6 * interval '1 millisecond'), $7)
        ON CONFLICT (tenant, procedure, principal, idempotency_key) DO UPDATE
        SET request_body = EXCLUDED.request_body,
            response_body = EXCLUDED.response_body,
            expires_at = EXCLUDED.expires_at;
    """.trimIndent(),
)

internal val combinedProfileTransaction = listOf(
    replayLookup,
    """
        WITH updated AS (
            UPDATE kotandem.users SET username = $1 WHERE id = $2
            RETURNING id, username, avatar
        ), saved AS (
            INSERT INTO kotandem.idempotency_keys
                (procedure, principal, idempotency_key, request_body, response_body, expires_at, tenant)
            SELECT $3, id, $4, $5, $6,
                   now() + ($7 * interval '1 millisecond'), $8
            FROM updated WHERE avatar IS NULL AND id = $2 AND username = $1
            ON CONFLICT (tenant, procedure, principal, idempotency_key) DO UPDATE
            SET request_body = EXCLUDED.request_body,
                response_body = EXCLUDED.response_body,
                expires_at = EXCLUDED.expires_at
            RETURNING 1
        )
        SELECT id, username, avatar, EXISTS (SELECT 1 FROM saved) AS saved FROM updated;
    """.trimIndent(),
)

/** 服务与迁移复用同一数据源，迁移调用方只申请一条连接。 */
internal fun BackendDatabase.openDatabase(
    capacity: Int = pool.poolSize,
    events: EventSink? = null,
    workers: CoroutineDispatcher? = null,
): Database = with(pool) {
    val telemetry = if (monitoringEnabled && events != null) {
        SqlTelemetry(events, slowQueryMillis, logStatements, traceTransactions)
    } else null
    when (driver) {
        BackendDriver.POSTGRESQL -> postgres(
            // 样例的独立读取只访问自有普通表及 013 的只读视图，不执行会话设置。
            reusePrimaryKeyReads = true,
            workerDispatcher = workers ?: Dispatchers.IO,
            prepareReusableTransaction = prepareProfileTransaction,
            reusableTransaction = when {
                combineProfileRename -> combinedProfileTransaction
                reuseProfileTransaction -> profileTransaction
                else -> emptyList()
            },
            connectionInfo = checkNotNull(postgres), capacity = capacity, acquireTimeoutMillis = acquireTimeoutMillis,
            idleTimeoutMillis = idleTimeoutMillis, maxLifetimeMillis = maxLifetimeMillis,
            transactionTimeoutMillis = transactionTimeoutMillis, telemetry = telemetry,
        )
        BackendDriver.MYSQL -> mysql(
            host, database, username, password, port, capacity, acquireTimeoutMillis, idleTimeoutMillis,
            maxLifetimeMillis, transactionTimeoutMillis, telemetry,
        )
        BackendDriver.SQLITE -> sqlite(
            database, capacity, acquireTimeoutMillis, idleTimeoutMillis, maxLifetimeMillis,
            transactionTimeoutMillis, telemetry, foreignKeys = true,
        )
        BackendDriver.MEMORY -> error("No persistent database")
    }
}

private fun BackendDatabase.tables(): List<TableSchema> = generatedSchema.map {
    TableSchema("$namespace.${it.table.substringAfter('.')}", it.key, it.columns)
}

/** 每种方言使用独立的版本历史和脚本清单。 */
internal suspend fun BackendDatabase.migrations(db: Database, apply: Boolean): MigrationStatus {
    val (adapter, scripts) = when (driver) {
        BackendDriver.POSTGRESQL -> PostgresMigrationAdapter to generatedMigrations
        BackendDriver.MYSQL -> MysqlMigrationAdapter to mysqlMigrations
        BackendDriver.SQLITE -> SqliteMigrationAdapter to sqliteMigrations
        BackendDriver.MEMORY -> error("No persistent database")
    }
    return if (apply) adapter.migrate(db, namespace, scripts, tables()) else adapter.status(db, namespace, scripts)
}

/** 启动阶段只读核对实体映射和轮询业务所需列，不自动执行迁移。 */
internal suspend fun BackendDatabase.checkSchema(db: Database): Unit = db.transaction {
    when (driver) {
        BackendDriver.POSTGRESQL -> validateSchema(generatedSchema)
        BackendDriver.MYSQL -> validateMysqlSchema(tables())
        BackendDriver.SQLITE -> validateSqliteSchema(tables())
        BackendDriver.MEMORY -> error("No persistent database")
    }
    if (driver != BackendDriver.POSTGRESQL) {
        query("SELECT revision, generation FROM users LIMIT 0")
        query("SELECT user_id, revision, username, avatar FROM user_updates LIMIT 0")
        query("SELECT user_id, login, password_hash, role FROM accounts LIMIT 0")
        query("SELECT id, user_id, access_hash, refresh_hash, access_until, refresh_until FROM sessions LIMIT 0")
        query("SELECT digest, session_id FROM used_refresh LIMIT 0")
        query("SELECT scope_key, request_body, response_body, expires_at FROM idempotency_keys LIMIT 0")
    }
}
