# kotandem-data

KoTandem 的驱动无关数据访问抽象层，仅面向服务端与 JVM 测试目标编译，不暴露任何底层数据库驱动类型。具体数据库驱动分别由独立适配器模块提供。

## 核心能力

- **事务与连接池**：`Database`、`SqlSession`、`ConnectionPool`、`ReloadableDatabase`、`TransactionPropagation`（`REQUIRED` / `REQUIRES_NEW` / `NESTED` 保存点）、协程内事务传播、`afterCommit` 回调与 `SqlTelemetry` 脱敏监控。
- **实体与类型化仓储**：`@Entity`、`@Id`、`@Writable`、`@Version`、`@SoftDelete`、`@CreatedAt`、`@UpdatedAt`、`@Repository`、`SqlRepository`，默认显式投影与字段写入白名单，支持批量写入、分片 `findByIds`、`upsertAll` 与游标分页 `cursorBy`。
- **类型化查询与批读**：`TypedQuery` DSL、`DataLoader` 请求内按键合并读取、`Database.stream` 流式 `Flow<SqlRow>` 与 `QueryDiagnostics`。
- **多数据源与事件可靠性**：`@DataSource` 读写路由（活动事务内禁止隐式跨库）、`SqlDialect` / `DatabaseCapabilities` 方言抽象、带租约与版本围栏的 `Outbox` / `OutboxRelay` / `Inbox` 端口。

## 驱动适配器

| 模块 | 底层库 | 说明 |
|---|---|---|
| [kotandem-data-postgres](../kotandem-data-postgres) | 动态加载 `libpq` | 非阻塞异步查询、流式单行模式、COPY、咨询锁迁移、目录校验、LISTEN/NOTIFY 与 Outbox/Inbox 归档 |
| [kotandem-data-sqlite](../kotandem-data-sqlite) | 动态加载 `libsqlite3` | 单连接串行事务、`BEGIN IMMEDIATE` 迁移与目录校验、轮询变更 |
| [kotandem-data-mysql](../kotandem-data-mysql) | 动态加载 `libmysqlclient` / `libmariadb` | `ON DUPLICATE KEY UPDATE`、受影响行数回读、命名锁迁移与目录校验 |

详细差异、迁移格式与三库实测范围见 [数据库方言与适配器](../docs/engineering/database-adapters.md)。

## 验证

```sh
./gradlew -PkoTarget=jvm :kotandem-data:jvmTest
./build.sh postgres
python3 tools/test_backend_databases.py macosArm64
```
