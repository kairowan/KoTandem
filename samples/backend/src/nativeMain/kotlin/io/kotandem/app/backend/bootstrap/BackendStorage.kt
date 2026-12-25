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

/** 服务与迁移复用同一数据源，迁移调用方只申请一条连接。 */
internal fun BackendDatabase.openDatabase(capacity: Int = pool.poolSize, events: EventSink? = null): Database = with(pool) {
    val telemetry = if (monitoringEnabled && events != null) {
        SqlTelemetry(events, slowQueryMillis, logStatements, traceTransactions)
    } else null
    when (driver) {
        BackendDriver.POSTGRESQL -> postgres(
            // 样例的独立读取只访问自有普通表及 013 的只读视图，不执行会话设置。
            reusePrimaryKeyReads = true,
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
