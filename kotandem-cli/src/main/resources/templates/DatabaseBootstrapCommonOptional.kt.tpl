package @pkg@.server.bootstrap

import io.kotandem.core.config.Configuration
import io.kotandem.data.transaction.Database

/** 按当前目标平台打开配置好的数据库连接池（JVM 开发态使用 JDBC，Native 使用原生驱动），未配置时返回 null。 */
internal expect fun openConfiguredDatabase(configuration: Configuration): Database?
