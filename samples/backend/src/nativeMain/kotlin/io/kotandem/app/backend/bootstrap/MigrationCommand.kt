package io.kotandem.app.backend.bootstrap

import io.kotandem.app.backend.config.BackendDatabase
import io.kotandem.app.backend.config.BackendDriver
import io.kotandem.app.backend.config.backendFields
import io.kotandem.core.config.InvalidSetting
import io.kotandem.data.error.DatabaseException
import io.kotandem.data.mysql.schema.MysqlSchemaMismatch
import io.kotandem.data.postgres.schema.SchemaMismatch
import io.kotandem.data.schema.MigrationConflict
import io.kotandem.data.sqlite.schema.SqliteSchemaMismatch
import io.kotandem.server.application.kotandemApplication
import kotlin.system.exitProcess
import kotlinx.coroutines.CancellationException

/** 迁移入口只读取数据源，不启动服务、认证、缓存和监听任务。 */
internal fun migrationCommand(args: Array<String>) {
    val apply = args.first() == "--migrate"
    if (args.size != 1 && (args.size != 3 || args[1] != "--config" || args[2].startsWith("--"))) {
        println("""{"event":"config.invalid","key":"ARGUMENTS"}""")
        exitProcess(2)
    }
    try {
        kotandemApplication(args.drop(1).toTypedArray(), backendFields) {
            val datasource = BackendDatabase(configuration)
            if (datasource.driver == BackendDriver.MEMORY) throw InvalidSetting("POSTGRES")
            start {
                val db = datasource.openDatabase(capacity = 1)
                val result = try {
                    datasource.migrations(db, apply)
                } finally {
                    db.close()
                }
                val event = if (apply) "migration.complete" else "migration.status"
                println("""{"event":"$event","version":${result.version},"applied":${result.applied},"pending":${result.pending}}""")
            }
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: SchemaMismatch) {
        throw error
    } catch (error: MysqlSchemaMismatch) {
        throw error
    } catch (error: SqliteSchemaMismatch) {
        throw error
    } catch (error: MigrationConflict) {
        println("""{"event":"migration.conflict","reason":"${error.reason}"}""")
        exitProcess(3)
    } catch (_: DatabaseException) {
        println("""{"event":"migration.failed"}""")
        exitProcess(4)
    } catch (_: IllegalStateException) {
        println("""{"event":"migration.failed"}""")
        exitProcess(4)
    }
}
