# 数据库方言与适配器

## 方言与能力

[SqlDialect](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/dialect/SqlDialect.kt) 定义占位符、标识符引用、当前时间、分页、upsert 子句和冲突行值表达的统一入口，并使用 `DatabaseCapabilities` 明确 `returning`、`savepoint`、`upsert`、通知和咨询锁能力。当前提供 `PostgresDialect`、`MySqlDialect`、`SqliteDialect` 三个描述对象；声明不支持的能力时，调用方不能把它当作可静默降级的语义。

`RepositoryContext.dialect` 暴露当前数据库方言，共享仓储、连接池事务会话、`QueryDiagnostics` 和按主键读取都按该方言生成 SQL。PostgreSQL 使用 `$n` 与双引号；SQLite 使用 `?`、双引号、`RETURNING` 和 `ON CONFLICT`；MySQL 使用 `?`、反引号、`FLOOR(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3)) * 1000)` 与原生 `ON DUPLICATE KEY UPDATE`。旧的自定义 `RepositoryContext` 未覆盖 dialect 时继续采用 PostgreSQL 兼容默认值。

MySQL 不支持 `RETURNING`，所以仓储在 MySQL 上通过 `SqlSession.execute` 取得受影响行数并在同一事务内回读结果：单行新增按主键回读，单行更新按主键回读并仅在受影响时返回，单行删除先按主键锁定读取再删除。批量 upsert 在写入后用本次冲突键和逻辑删除条件统计仍存活的冲突行；这条路径要求冲突列包含在本次写入列中并在执行前显式拒绝不满足条件的调用。手工 SQL 中继续经过适配器原有 `RETURNING` 转写时仍属于兼容路径，不应作为跨数据库业务代码的稳定能力。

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
- 共享仓储按 `SqliteDialect` 生成时间、引用和占位符，不再在连接边界替换 PostgreSQL 时间表达式。`xmin`、`LISTEN/NOTIFY`、`pg_advisory_xact_lock` 等直接写在应用 SQL 中的 PostgreSQL 专有语法不属于共享生成器能力，需要应用为使用的数据库提供各自 SQL。SQLite 已有迁移执行与目录校验；通知使用轮询来源。
- 连接调用是同步 SQLite C API，通过连接池的 `Dispatchers.IO` 执行；没有异步取消或流式结果接口。

## SQLite 迁移与目录校验

`kotandem-data-sqlite` 的 `schema` 包提供 `SqliteMigrationAdapter`（实现 `MigrationAdapter`）、`Database.sqliteMigrationStatus(scripts)`、`Database.migrateSqlite(scripts, tables)`、`SqlSession.validateSqliteSchema(tables)` 与 `SqlSession.sqliteSchemaSnapshot(...)`。

- SQLite 的 DDL 可随事务回滚：迁移、历史记录和最终结构校验在同一事务内提交或回滚。连接使用 `BEGIN IMMEDIATE` 写事务，因此多个连接的迁移由 SQLite 的数据库级写锁串行化，不依赖服务器级咨询锁。
- 目录读取使用 `PRAGMA table_xinfo`，映射 TEXT／VARCHAR／CHAR、INTEGER／INT、BIGINT 与 BOOLEAN，识别生成列和主键；允许额外列。SQLite 的数据库限定符按 `main.table` 命名约定记录，迁移历史表位于当前数据库。
- 通知已有通用的 `PollingChangeFeed` 可接入；SQLite 没有原生变更通知、异步查询或流式查询实现。

## MySQL 适配器

`kotandem-data-mysql` 的 `mysql(host, database, username, password, port = 3306, …)` 通过动态加载 libmysqlclient/libmariadb（`KOTANDEM_MYSQL` 可指定可信绝对路径）创建连接池。它没有使用服务端 `?` 预编译语句：连接开启 `ANSI_QUOTES` 后，用 `mysql_real_escape_string` 把 `SqlParameter` 转成按类型的安全字面量；`SqlParameter.type` 保留 TEXT/INT/LONG/BOOLEAN，`TypedSqlConnection` 让连接池在事务内把原始类型交给驱动。

- 共享仓储直接按 `MySqlDialect` 生成反引号标识符、`?` 参数、MySQL 时间表达式和 `ON DUPLICATE KEY UPDATE`：更新列使用 `VALUES(列)`，有逻辑删除条件时对每个赋值使用 `IF(当前行仍存活, 新值, 旧值)`，避免已删除行被复活。单行写入、批量写入、乐观锁更新和删除通过 `SqlSession.execute` 的受影响行数与事务内回读得到结果；不再需要在驱动层替换共享仓储的 PostgreSQL 时间表达式。
- 连接仍保留对已有手写 `INSERT … ON CONFLICT`／`RETURNING` SQL 的兼容转写。该路径可能依赖 `VALUES` 元组计数，不能替代共享仓储按能力分支的写入语义；新增业务 SQL 应使用方言生成器或数据库原生语法。
- UPDATE 回读会从 WHERE 中去掉本次 SET 修改的列（例如 `version`、`deleted`），用剩余稳定谓词查询；`CLIENT_FOUND_ROWS` 的受影响行数为零时返回空列元数据，避免把乐观锁失败或已删除行误报为成功。upsert 计数对冲突键回查仍存活的匹配行，逻辑删除保护的冲突不计数。
- 事务使用 `START TRANSACTION`、`COMMIT`、`ROLLBACK` 和 `SAVEPOINT`，支持 READ COMMITTED、REPEATABLE READ、SERIALIZABLE；`MySqlDialect` 报 `supportsReturning=false`（回读是适配器模拟，不是数据库原生能力），`supportsAdvisoryLock=false`，通知仍不可用。
- 已在真实本地 **MariaDB 13.1.2** 和 **Oracle MySQL 8.4.13**（127.0.0.1 临时实例）上验证：连接、ANSI_QUOTES、类型化参数、insert / findById / list / updateById / deleteById、insertAll / updateAll / upsertAll、乐观锁、逻辑删除、分页、嵌套保存点、事务回滚、托管时间字段、命名锁迁移与目录校验。MySQL 8.4 上发现目录查询的 `generated` 需要显式引用，已修改查询。
- MySQL／MariaDB 的 `skip-name-resolve`、认证插件、时区和字符集仍会依部署而异；CI 已配置 macOS 上的 MySQL 8.4 示例后端检查。驱动专项测试仍需独立设置环境。`KOTANDEM_MYSQL_TEST` 集合关闭时集成测试跳过；本功能集 Native 测试在设置测试环境变量后全部通过。

### MySQL 迁移与目录校验

`kotandem-data-mysql` 的 `schema` 包提供 `MysqlMigrationAdapter`（实现 `data.schema.MigrationAdapter`）、`Database.mysqlMigrationStatus(database, scripts)`、`Database.migrateMysql(database, scripts, tables)`、`SqlSession.validateMysqlSchema(tables)` 与 `SqlSession.mysqlSchemaSnapshot(...)`。迁移在 READ COMMITTED 事务内用 `GET_LOCK` 串行化，核对 `kotandem_migrations` 中的 version／name／checksum 后执行待执行脚本并校验实体结构；拿不到锁或历史不一致会报迁移冲突。

**MySQL 的 DDL 会隐式提交**，因此不能像 PostgreSQL 那样把 DDL、历史记录和最终结构校验放在同一个可回滚事务内。失败后未记录的版本可在修复脚本后重试，迁移脚本必须保持幂等；提交结果不确定时先核对历史和结构再决定如何继续。目录快照与校验只读 `information_schema`，映射 `CHAR`／`VARCHAR`／文本类型、`BOOLEAN`／`TINYINT(1)`、`INT` 与 `BIGINT`，允许额外列；缺失表、主键、类型、空值或生成列不符会失败。新增的 `MigrationAdapter` 统一入口（`dialect`、`status`、`migrate`）已由 `PostgresMigrationAdapter`、`MysqlMigrationAdapter` 与 `SqliteMigrationAdapter` 实现。

`MysqlMigrationTest` 需要显式设置 `KOTANDEM_MYSQL_TEST`（及主机／端口／数据库／凭据环境）才能在真实 MySQL/MariaDB 上运行；已在本地 MariaDB 13.1.2 和临时 Oracle MySQL 8.4.13 上通过空库迁移、再次执行、历史冲突、命名锁、目录快照、结构校验与错误映射测试。Oracle MySQL 8.4 的差异已修复，但目标发行版、认证插件和持续集成矩阵仍需各自部署复测。

## 多数据源选择与变更唤醒

- 生成器支持 `@DataSource("name")`：声明在仓储接口上时作为所有方法的默认数据源，声明在方法上时覆盖默认值；带该注解的仓储改为注入 `DataSourceRegistry`，读取调用 `forRead(name)`，写入调用 `forWrite(name)`。没有该注解的仓储继续注入 `RepositoryContext`，保持原有构造方式。未声明默认值时必须为每个方法提供注解，否则生成在编译前失败。
- 内置连接池在事务业务块内安装当前实际连接池标记。活动事务内的 `forRead` 固定到该事务已经选择的数据库，不再轮转到副本，因此写事务内的读取保持读己之所写；`forWrite` 只有在活动事务位于同一路由主库时才允许继续。活动事务中的调用无法解析到本路由时抛出 `CrossDataSourceTransactionException`，不会隐式另开一个数据源事务或静默回退主库。每个 `forRead()`／`forWrite()` 访问器在下一次事务或流式读取开始时才选择实际连接池；事务外仍按顺序轮转副本。
- `DataSourceRegistry.healthChecks(prefix)` 为每个登记数据源生成独立 readiness 健康检查，在主库执行 `SELECT 1`；失败只返回 DOWN，不回传驱动异常文本。
- [ChangeFeed](../../kotandem-core/src/commonMain/kotlin/io/kotandem/core/change/ChangeFeed.kt) 统一数据库通知与轮询：`PollingChangeFeed` 按固定间隔发送全量唤醒，`PostgresChangeFeed` 包装 LISTEN/NOTIFY 分区通知。`ChangeSignal.listen(feed)` 负责连接在首次就绪和重连时补读、分区唤醒映射；应用仍负责取消与重连循环。MySQL 没有原生通知，使用轮询来源。

## 共享兼容性套件

[RepositoryCompatibilitySuite](../../kotandem-test/src/commonMain/kotlin/io/kotandem/test/database/RepositoryCompatibility.kt) 接受任意 `Database` 与隔离表前缀（PostgreSQL 可指定 `public` 等待建 schema），创建 `<prefix>_items` 与 `<prefix>_versioned` 两张临时表并在结束时删除。套件验证 insert / findById、insertAll / updateAll / findByIds、list / page / cursorBy、updateById、乐观锁、upsertAll、逻辑删除、事务回滚、保存点回滚和 REQUIRED 加入现有事务。它不替代各数据库的迁移、目录、通知和流式测试；各适配器的集成测试直接调用同一套件并断言检查清单，避免三个实现各自漂移。

## 示例后端切换数据库

同一个 Native 可执行文件按 `kotandem.datasource.default.driver` 选择驱动。省略连接字段时演示模式沿用内存仓储。账号模式要求持久化数据源。请使用独立且受信任的数据库或文件，切换驱动不会复制旧数据。多实例部署时各实例应选择同一个数据源。切换数据库时也要更换缓存命名空间。

| driver | 必需配置 | 迁移脚本 | 变更读取 |
|---|---|---|---|
| `postgresql` | 现有 libpq 连接串或分项连接配置 | [默认清单](../../samples/backend/sql) | 触发器和 LISTEN/NOTIFY，旧库按已有能力降级 |
| `mysql` | host、database、username，按需设置 password 和 port（默认 3306） | [MySQL](../../samples/backend/sql/mysql/001_backend.sql) | 事务内写历史，按游标轮询 |
| `sqlite` | database 为持久化文件路径，父目录必须存在 | [SQLite](../../samples/backend/sql/sqlite/001_backend.sql) | IMMEDIATE 事务写历史，按游标轮询 |

SQLite 文件示例可保存为 `sqlite.yaml`。示例要求文件而非 `:memory:`，每条连接都在首次事务前启用并确认外键约束。连接池容量默认 1。不要同时配置网络字段或连接串。

```yaml
kotandem:
  auth:
    mode: accounts
  datasource:
    default:
      driver: sqlite
      database: ./sample.db
```

MySQL 示例可保存为 `mysql.yaml`。先在目标实例准备一个独立的空库，数据库名须匹配 `[a-z][a-z0-9_]{0,62}`。通过可信绝对路径 `KOTANDEM_MYSQL` 指定客户端库。密码使用环境变量占位符，避免将密码写入文件。MySQL DDL 隐式提交，未完成的建表步骤可以重跑。

```yaml
kotandem:
  auth:
    mode: accounts
  datasource:
    default:
      driver: mysql
      host: 127.0.0.1
      port: 3306
      database: sample_db
      username: ${DB_USERNAME}
      password: ${DB_PASSWORD}
```

从仓库根目录运行。把 `cfg` 改成所选配置文件，确保服务与迁移使用相同的工作目录、配置和环境。预检不打开数据库。SQLite 在首次实际连接时可以创建文件。建表仅由显式迁移命令执行。

```sh
./build.sh smoke
server=./samples/backend/build/bin/macosArm64/debugExecutable/backend.kexe
cfg=sqlite.yaml
"$server" --check-config --config "$cfg"
"$server" --migration-status --config "$cfg"
"$server" --migrate --config "$cfg"
"$server" --config "$cfg"
```

MySQL 与 SQLite 使用[共享命名 SQL](../../samples/backend/src/commonMain/sql/portable)。资料变更、最新 128 条历史和幂等结果共用写事务。MySQL 在幂等写入时锁定当前用户行，SQLite 依靠写事务串行化。订阅游标落后于保留窗口时返回当前快照。直接在数据库执行 UPDATE 不会自动写入这两个驱动的变更历史，业务更新必须经过仓储。两个驱动的迁移不包含 PostgreSQL 专用的通知和 Outbox。示例迁移保留演示用户 `10001`，账号注册不会授予管理员权限。

本地验收使用[隔离测试脚本](../../tools/test_backend_databases.py)。先完成宿主的 `./build.sh smoke`，再按需执行以下命令。MySQL 测试需要包含服务端、命令行客户端和动态库的安装目录。脚本仅创建临时实例，连接随机回环端口，退出后释放。

```sh
./build.sh postgres
python3 tools/test_backend_databases.py macosArm64
python3 tools/test_backend_databases.py macosArm64 --mysql-home "$(brew --prefix mysql@8.4)"
```

## 尚未完成

[DataSourceRouting 与 DataSourceRegistry](../../kotandem-data/src/commonMain/kotlin/io/kotandem/data/transaction/DataSourceRouting.kt) 提供具名主库/只读副本的显式选择和关闭生命周期；`@DataSource` 只选择入口，不解析 SQL、不做跨库事务，也不提供分布式事务。显式跨数据源调用需要在活动事务之外打开新事务，并由业务接受其独立提交和失败边界。示例后端每次选择一个驱动，跨库调用与补偿的业务示例尚未完成。
