# 数据库方言与适配器

## 方言与能力

[SqlDialect](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/dialect/SqlDialect.kt) 定义占位符、标识符引用、当前时间和分页的统一入口，并使用 `DatabaseCapabilities` 明确 `returning`、`savepoint`、`upsert`、通知和咨询锁能力。当前提供 `PostgresDialect`、`MySqlDialect`、`SqliteDialect` 三个描述对象；声明不支持的能力时，调用方不能把它当作可静默降级的语义。共享仓储的 SQL 生成尚未整体迁移到该接口——SQLite 复用双引号与 `$n` 名称占位符，MySQL 的生成策略仍未实现。

## SQLite 适配器

`kotandem-data-sqlite` 的 `sqlite(path, …)` 使用 `ConnectionPool` 创建惰性连接池，默认容量为 1，调用方负责 `close()`。

```kotlin
val database = sqlite("data/kotandem.db")
try {
    database.transaction {
        fetch("CREATE TABLE IF NOT EXISTS items (id TEXT PRIMARY KEY, name TEXT NOT NULL)")
        repository(items).insert("1") { set(name, "Ada") }
    }
} finally {
    database.close()
}
```

- 驱动在运行时用 `dlopen` 加载 SQLite 3；macOS 默认 `/usr/lib/libsqlite3.dylib`，Linux 默认 `libsqlite3.so.0`。可以用 `KOTANDEM_SQLITE` 指定可信的绝对路径。
- 已在本机 macOS ARM64 上用内存库测试参数绑定、`RETURNING` 的插入/更新/删除、分页读取、回滚和托管时间字段。SQLite 的 `$n` 占位符按名称绑定，参数顺序不受 SQL 出现顺序影响。
- 事务只接受 `DEFAULT` 或 `SERIALIZABLE`，其他隔离级别明确拒绝。保存点名称、提交与回滚沿用 `SqlConnection` 契约。
- 共享仓储仍使用 PostgreSQL 生成的 `NOW_MILLIS` 表达式；SQLite 连接在驱动边界把它替换为等价的 SQLite 毫秒表达式。`xmin`、`LISTEN/NOTIFY`、`pg_advisory_xact_lock` 等直接写在应用 SQL 中的 PostgreSQL 专有语法不属于共享生成器能力，需要应用为使用的数据库提供各自 SQL。SQLite 已有迁移执行与目录校验；通知使用轮询来源。
- 连接调用是同步 SQLite C API，通过连接池的 `Dispatchers.IO` 执行；没有异步取消或流式结果接口。

## SQLite 迁移与目录校验

`kotandem-data-sqlite` 的 `schema` 包提供 `SqliteMigrationAdapter`（实现 `MigrationAdapter`）、`Database.sqliteMigrationStatus(scripts)`、`Database.migrateSqlite(scripts, tables)`、`SqlSession.validateSqliteSchema(tables)` 与 `SqlSession.sqliteSchemaSnapshot(...)`。

- SQLite 的 DDL 可随事务回滚：迁移、历史记录和最终结构校验在同一事务内提交或回滚。连接使用 `BEGIN IMMEDIATE` 写事务，因此多个连接的迁移由 SQLite 的数据库级写锁串行化，不依赖服务器级咨询锁。
- 目录读取使用 `PRAGMA table_xinfo`，映射 TEXT／VARCHAR／CHAR、INTEGER／INT、BIGINT 与 BOOLEAN，识别生成列和主键；允许额外列。SQLite 的数据库限定符按 `main.table` 命名约定记录，迁移历史表位于当前数据库。
- 通知已有通用的 `PollingChangeFeed` 可接入；SQLite 没有原生变更通知、异步查询或流式查询实现。

## MySQL 适配器

`kotandem-data-mysql` 的 `mysql(host, database, username, password, port = 3306, …)` 通过动态加载 libmysqlclient/libmariadb（`KOTANDEM_MYSQL` 可指定可信绝对路径）创建连接池。它没有使用服务端 `?` 预编译语句：连接开启 `ANSI_QUOTES` 后，用 `mysql_real_escape_string` 把 `SqlParameter` 转成按类型的安全字面量；`SqlParameter.type` 保留 TEXT/INT/LONG/BOOLEAN，`TypedSqlConnection` 让连接池在事务内把原始类型交给驱动。

- 在连接层将 `INSERT … ON CONFLICT … DO UPDATE SET` 转成 `ON DUPLICATE KEY UPDATE`，并处理 `EXCLUDED` 与行上的逻辑删除条件；`RETURNING` 由连接层根据 INSERT/UPDATE/DELETE 执行前后的 SELECT 回读结果。单行 INSERT 依赖生成 SQL 把主键列为第一列；批量 INSERT 的计数来自 VALUES 元组数。使用任意手写 SQL 的 `RETURNING` 不保证被重写覆盖。
- UPDATE 回读会从 WHERE 中去掉本次 SET 修改的列（例如 `version`、`deleted`），用剩余稳定谓词查询；`CLIENT_FOUND_ROWS` 的受影响行数为零时返回空列元数据，避免把乐观锁失败或已删除行误报为成功。upsert 计数对冲突键回查仍存活的匹配行，逻辑删除保护的冲突不计数。
- 事务使用 `START TRANSACTION`、`COMMIT`、`ROLLBACK` 和 `SAVEPOINT`，支持 READ COMMITTED、REPEATABLE READ、SERIALIZABLE；`MySqlDialect` 报 `supportsReturning=false`（回读是适配器模拟，不是数据库原生能力），`supportsAdvisoryLock=false`，通知仍不可用。
- 已在真实本地 **MariaDB 13.1.2**（MySQL 协议、127.0.0.1）上验证：连接、ANSI_QUOTES、类型化参数、insert / findById / list / updateById / deleteById、insertAll / updateAll / upsertAll、事务回滚与托管时间字段。MySQL／MariaDB 的 `skip-name-resolve`、认证插件、时区和字符集仍会依部署而异，目标环境上线前需要复测。`KOTANDEM_MYSQL_TEST` 集合关闭时集成测试跳过；本功能集 Native 测试在设置测试环境变量后全部通过。

### MySQL 迁移与目录校验

`kotandem-data-mysql` 的 `schema` 包提供 `MysqlMigrationAdapter`（实现 `data.schema.MigrationAdapter`）、`Database.mysqlMigrationStatus(database, scripts)`、`Database.migrateMysql(database, scripts, tables)`、`SqlSession.validateMysqlSchema(tables)` 与 `SqlSession.mysqlSchemaSnapshot(...)`。迁移在 READ COMMITTED 事务内用 `GET_LOCK` 串行化，核对 `kotandem_migrations` 中的 version／name／checksum 后执行待执行脚本并校验实体结构；拿不到锁或历史不一致会报迁移冲突。

**MySQL 的 DDL 会隐式提交**，因此不能像 PostgreSQL 那样把 DDL、历史记录和最终结构校验放在同一个可回滚事务内。失败后未记录的版本可在修复脚本后重试，迁移脚本必须保持幂等；提交结果不确定时先核对历史和结构再决定如何继续。目录快照与校验只读 `information_schema`，映射 `CHAR`／`VARCHAR`／文本类型、`BOOLEAN`／`TINYINT(1)`、`INT` 与 `BIGINT`，允许额外列；缺失表、主键、类型、空值或生成列不符会失败。新增的 `MigrationAdapter` 统一入口（`dialect`、`status`、`migrate`）已由 `PostgresMigrationAdapter`、`MysqlMigrationAdapter` 与 `SqliteMigrationAdapter` 实现。

`MysqlMigrationTest` 需要显式设置 `KOTANDEM_MYSQL_TEST`（及主机／端口／数据库／凭据环境）才能在真实 MariaDB 上运行；本次已在本地 MariaDB 上通过空库迁移、再次执行、历史冲突、命名锁、目录快照、结构校验与错误映射测试。没有为本轮安装 Oracle MySQL 发行版；已用 MariaDB 兼容协议验收，Oracle MySQL 版本上的差异仍需在目标环境确认。

## 多数据源选择与变更唤醒

- 生成器支持 `@DataSource("name")`：声明在仓储接口上时作为所有方法的默认数据源，声明在方法上时覆盖默认值；带该注解的仓储改为注入 `DataSourceRegistry`，读取调用 `forRead(name)`，写入调用 `forWrite(name)`。没有该注解的仓储继续注入 `RepositoryContext`，保持原有构造方式。未声明默认值时必须为每个方法提供注解，否则生成在编译前失败。
- `DataSourceRegistry.healthChecks(prefix)` 为每个登记数据源生成独立 readiness 健康检查，在主库执行 `SELECT 1`；失败只返回 DOWN，不回传驱动异常文本。
- [ChangeFeed](../../kotandem-core/src/commonMain/kotlin/io/kotandem/core/change/ChangeFeed.kt) 统一数据库通知与轮询：`PollingChangeFeed` 按固定间隔发送全量唤醒，`PostgresChangeFeed` 包装 LISTEN/NOTIFY 分区通知。`ChangeSignal.listen(feed)` 负责连接在首次就绪和重连时补读、分区唤醒映射；应用仍负责取消与重连循环。MySQL 没有原生通知，使用轮询来源。

## 尚未完成

[DataSourceRouting 与 DataSourceRegistry](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/transaction/DataSourceRouting.kt) 提供具名主库/只读副本的显式选择和关闭生命周期；`@DataSource` 只选择入口，不解析 SQL、不做跨库事务。示例后端的 PostgreSQL PL/pgSQL、触发器和部分索引脚本尚未移植为 MySQL 版本；方言独立 SQL 生成、统一数据库兼容性套件与示例后端切换数据库也尚未完成。
