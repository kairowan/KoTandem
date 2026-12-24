# 教程 03：三库持久化、显式迁移、类型化仓储与 Redis

KoTandem 的数据层采用**“共享抽象 + 原生驱动适配器”**设计：业务服务和类型化仓储写在 `commonMain`，底层可按部署环境无缝切换到 **SQLite 3**、**PostgreSQL（异步 `libpq`）** 或 **MySQL / MariaDB**，全程零 JVM、零反射 ORM。

## 1. 声明实体与类型化仓储

可以用 CLI 一键生成实体与仓储接口：

```sh
./kotandem generate repository Product
```

生成的实体与仓储位于 `server/src/commonMain/kotlin/.../persistence/`：

```kotlin title="ProductEntity.kt · 声明式三库仓储"
@Entity(table = "products", schema = "kotandem") // @tip: 同一套实体定义在 PostgreSQL、SQLite 与 MySQL 适配器下按方言自动生成 SQL
data class ProductEntity(
    @Id val id: String, // @tip: 主键列，用于生成 `findById` / `deleteById` 与版本条件更新
    @Writable val name: String, // @tip: 显式标记允许更新的列，未标记列不会被批量写入意外覆盖
)

@Repository // @tip: 编译期生成具体仓储实现，零反射且完全兼容 Kotlin/Native
interface ProductRepository {
    suspend fun findById(id: String): ProductEntity?
    suspend fun insert(entity: ProductEntity): ProductEntity
    suspend fun update(entity: ProductEntity): Boolean
    suspend fun deleteById(id: String): Boolean
}
```

构建时，代码生成器会为 `ProductRepository` 生成具体实现，并自动根据当前数据源的 `SqlDialect`（`PostgresDialect` / `SqliteDialect` / `MysqlDialect`）输出对应方言的参数占位符（`$1` vs `?`）与 `RETURNING` / `UPSERT` 语句。

## 2. 显式事务与保存点

在服务端业务里，把多个仓储写入放进同一个 `database.transaction { ... }` 块即可获得完整 ACID 语义；嵌套调用默认加入外层事务并通过保存点（Savepoint）控制局部回滚：

```kotlin
suspend fun renameProduct(id: String, nextName: String): ProductEntity =
    database.transaction {
        val current = products.findById(id) ?: throw RpcFailure(RpcError.NOT_FOUND)
        val updated = current.copy(name = nextName)
        products.update(updated)
        updated
    }
```

> [!NOTE]
> 在异步 PostgreSQL 驱动中，所有 SQL 参数始终走参数化绑定，且**任何监控事件与错误异常都严禁打印 SQL 原文、参数值或连接串**。

## 3. 版本化 SQL 迁移（安全显式执行）

KoTandem **拒绝在业务日常启动时悄悄自动改表**。所有表结构变更放在 `server/sql/` 中，使用连续的三位编号（`001_*.sql`、`002_*.sql`）与显式事务包络：

```sh
# 追加下一个版本号的迁移模板
./kotandem migration create add_product_price

# 离线检查版本连续性、SHA-256 与危险语句（DROP / TRUNCATE / 无 WHERE 删除）
./kotandem migration status
./kotandem migration preview --sql
```

在真正部署或测试时，用原生后端二进制显式执行迁移：

```sh
./server.kexe --migration-status --config config/application.yaml
./server.kexe --migrate --config config/application.yaml
```

## 4. 大结果集异步流式查询（不占普通连接池）

导出报表或批量扫描时，如果一次性 `SELECT` 全部行容易撑爆内存并占满普通业务连接池。PostgreSQL 适配器提供独立的流式连接池和 `libpq` 单行模式：

```kotlin title="AsyncPostgresStreaming.kt · 异步单行流式查询"
database.stream(
    sql = "SELECT id, name FROM kotandem.products ORDER BY id",
    batchSize = 64, // @tip: 每批在释放原生 `PGresult` 前复制到 Kotlin 对象，内存占用恒定
    maxRows = 10_000, // @tip: 达到行数上限自动发送 `PQcancel` 并排空连接，避免拖垮数据库
).collect { row -> // @tip: 借用独立流式连接池，绝不阻塞普通在线业务事务池
    process(row.text("id"), row.text("name"))
}
```

流式查询采用非阻塞 `PQconsumeInput` + `poll(POLLIN, 0)` 排空机制，下游慢消费时通过套接字背压稳住服务端，协程取消时自动发送 `PQcancel` 并回收连接。

## 5. 接入原生 Redis 缓存与跨实例失效

当服务端部署为多实例时，可以接入 `kotandem-cache-redis`（纯 Kotlin/Native TCP/Unix Socket 驱动）：

- **热点资料缓存**：配合数据库行版本号校验，防止旧缓存回写覆盖新提交。
- **跨实例共享限流**：保护登录、注册与高频写接口。
- **Outbox + Inbox 跨实例缓存失效**：业务事务提交时同事务写入 Outbox，中继器异步执行 Redis `DEL` 与 `PUBLISH` 通知其他实例清理本地缓存，宕机重启不丢失效事件。

完整配置与三库差异表请参考 [数据库方言与适配器](../engineering/database-adapters.md)。

---

← 上一章：[教程 02：只写一份契约](02-shared-contract.md) · **下一章**：[教程 04：实时订阅（WebSocket / SSE）与多实例同步](04-realtime-sync.md) →
