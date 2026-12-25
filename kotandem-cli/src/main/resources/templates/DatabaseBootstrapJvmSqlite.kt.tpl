package @pkg@.server.bootstrap

import io.kotandem.core.config.Configuration
import io.kotandem.data.dialect.SqliteDialect
import io.kotandem.data.transaction.Database
import io.kotandem.data.transaction.jdbcDatabase
import java.io.File

/** JVM 开发态通过 JDBC 打开 SQLite 连接池（按需在 server 的 jvmMain 依赖中加入 sqlite-jdbc 驱动）。 */
internal actual fun openConfiguredDatabase(configuration: Configuration): Database {
    val path = configuration["PG_DATABASE"]?.takeIf { it.isNotBlank() } ?: "build/data/app.db"
    if (path != ":memory:" && !path.startsWith("file:")) {
        File(path).parentFile?.mkdirs()
    }
    return jdbcDatabase(url = "jdbc:sqlite:$path", dialect = SqliteDialect, capacity = 1)
}
