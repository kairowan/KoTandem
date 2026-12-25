package io.kotandem.data.postgres.connection

import io.kotandem.core.context.requestContextOrNull
import io.kotandem.data.error.TransactionTimeout
import io.kotandem.data.statement.SqlParameter
import io.kotandem.data.statement.SqlRow
import io.kotandem.data.transaction.Database
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Project Name: KoTandem
 * Class Name: PostgresDatabase
 * Description: 组合普通连接池与独立流式连接池，普通操作保持原归属，流式查询只借用专用租约。
 *
 * 流式查询不加入当前事务，也在普通连接池之外计数；关闭后不再创建新的流。
 */
internal class PostgresDatabase(
    private val database: Database,
    private val streams: PostgresStreamPool,
    private val selector: SocketSelector?,
) : Database by database {
    override fun stream(
        sql: String,
        vararg parameters: SqlParameter,
        batchSize: Int,
        maxRows: Long,
        timeoutMillis: Long,
    ): Flow<SqlRow> {
        require(sql.isNotBlank() && '\u0000' !in sql) { "Invalid streaming SQL" }
        require(batchSize > 0) { "Invalid stream batch size" }
        require(maxRows >= 0) { "Invalid stream max rows" }
        require(timeoutMillis >= 0) { "Invalid stream timeout" }
        val values = parameters.map { it.encoded }
        require(values.all { it == null || '\u0000' !in it }) { "NUL in text parameter" }
        if (maxRows == 0L) return emptyFlow()
        return flow {
            val deadline = requestContextOrNull()?.deadline
            if (deadline?.expired == true) throw TransactionTimeout()
            val deadlineMillis = deadline?.remainingMillis()
            val limit = if (deadlineMillis == null) timeoutMillis
            else if (timeoutMillis == 0L) deadlineMillis
            else minOf(timeoutMillis, deadlineMillis)
            val run: suspend () -> Unit = {
                streams.use { connection ->
                    connection.streamAsync(sql, values, batchSize, maxRows) { rows ->
                        for (row in rows) emit(row)
                    }
                }
            }
            if (limit == 0L) {
                run()
            } else {
                val finished = withTimeoutOrNull(limit) {
                    run()
                    true
                }
                if (finished == null) {
                    currentCoroutineContext().ensureActive()
                    throw TransactionTimeout()
                }
            }
        }
    }

    override suspend fun close() {
        var failure: Throwable? = null
        try {
            streams.close()
        } catch (error: Throwable) {
            failure = error
        }
        try {
            database.close()
        } catch (error: Throwable) {
            if (failure == null) failure = error else failure.addSuppressed(error)
        }
        selector?.shutdown()
        failure?.let { throw it }
    }
}
