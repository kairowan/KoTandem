package @pkg@.server.bootstrap

import io.kotandem.config.database.DatabasePoolSettings
import io.kotandem.core.config.Configuration
import io.kotandem.data.dialect.MySqlDialect
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.jdbcDatabase

/** JVM 开发态通过 JDBC 打开 MySQL/MariaDB 连接池（按需在 server 的 jvmMain 依赖中加入 MySQL/MariaDB JDBC 驱动）。 */
internal actual fun openConfiguredDatabase(configuration: Configuration): Database? {
    val host = configuration["PG_HOST"]?.takeIf { it.isNotBlank() } ?: return null
    val database = configuration["PG_DATABASE"]?.takeIf { it.isNotBlank() } ?: return null
    val username = configuration["PG_USERNAME"]?.takeIf { it.isNotBlank() } ?: return null
    val password = configuration["PG_PASSWORD"].orEmpty()
    val port = configuration.integer("PG_PORT", 1..65535, 3306)
    val pool = DatabasePoolSettings(configuration, 4)
    return jdbcDatabase(
        url = "jdbc:mysql://$host:$port/$database",
        dialect = MySqlDialect,
        username = username,
        password = password,
        capacity = pool.poolSize,
        acquireTimeoutMillis = pool.acquireTimeoutMillis,
        idleTimeoutMillis = pool.idleTimeoutMillis,
        maxLifetimeMillis = pool.maxLifetimeMillis,
        transactionTimeoutMillis = pool.transactionTimeoutMillis,
    )
}
