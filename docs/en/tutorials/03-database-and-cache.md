# Tutorial 03: Tri-Database Persistence, Explicit Migrations, Typed Repositories & Redis

KoTandem's data layer follows a **shared abstraction + native driver adapter** architecture: business services and typed repositories live in `commonMain`, while the runtime seamlessly switches between **SQLite 3**, **PostgreSQL (async `libpq`)**, and **MySQL / MariaDB** — with zero JVM and zero reflection-based ORM.

## 1. Declare Entities & Typed Repositories

Scaffold an entity and repository interface with the CLI:

```sh
./kotandem generate repository Product
```

The generated files live in `server/src/commonMain/kotlin/.../persistence/`:

```kotlin title="ProductEntity.kt · Declarative Tri-Database Repository"
@Entity(table = "products", schema = "kotandem") // @tip: Same entity definition emits dialect-specific SQL across PostgreSQL, SQLite, and MySQL
data class ProductEntity(
    @Id val id: String, // @tip: Primary key column used for `findById` / `deleteById` and optimistic version updates
    @Writable val name: String, // @tip: Explicitly whitelists mutable columns so batch updates never overwrite unintended fields
)

@Repository // @tip: Generates concrete repository implementation at compile time — zero reflection and 100% Kotlin/Native compatible
interface ProductRepository {
    suspend fun findById(id: String): ProductEntity?
    suspend fun insert(entity: ProductEntity): ProductEntity
    suspend fun update(entity: ProductEntity): Boolean
    suspend fun deleteById(id: String): Boolean
}
```

At build time, the code generator emits the concrete `ProductRepository` implementation and automatically adapts placeholders (`$1` vs `?`), `RETURNING`, and `UPSERT` syntax via the active `SqlDialect` (`PostgresDialect` / `SqliteDialect` / `MysqlDialect`).

## 2. Explicit Transactions & Savepoints

Wrap multiple repository writes inside `database.transaction { ... }` for full ACID guarantees; nested transaction blocks join the outer transaction and use SQL savepoints for partial rollback:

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
> In the async PostgreSQL driver, every SQL value uses parameterized binding, and **monitoring events and exceptions never log raw SQL text, parameter values, or connection strings**.

## 3. Versioned SQL Migrations (Explicit Execution Only)

KoTandem **never mutates schemas silently during normal server startup**. Schema scripts live in `server/sql/` with contiguous 3-digit prefixes (`001_*.sql`, `002_*.sql`) wrapped in explicit transactions:

```sh
# Create the next versioned migration template
./kotandem migration create add_product_price

# Verify sequence continuity, SHA-256 checksums, and dangerous DDL/DML statements offline
./kotandem migration status
./kotandem migration preview --sql
```

During deployment or staging, run migrations explicitly via the native server binary:

```sh
./server.kexe --migration-status --config config/application.yaml
./server.kexe --migrate --config config/application.yaml
```

## 4. Async Single-Row Streaming (Isolated from OLTP Pool)

Loading huge result sets in a single `SELECT` risks OOM and starves regular traffic. The PostgreSQL adapter provides a dedicated streaming pool backed by `libpq` single-row mode:

```kotlin title="AsyncPostgresStreaming.kt · Async Single-Row Streaming"
database.stream(
    sql = "SELECT id, name FROM kotandem.products ORDER BY id",
    batchSize = 64, // @tip: Copies each batch into Kotlin values before freeing native `PGresult`, keeping memory constant
    maxRows = 10_000, // @tip: Automatically issues `PQcancel` and drains the connection once the row cap is reached
).collect { row -> // @tip: Borrows from an isolated streaming pool so online transactions are never blocked
    process(row.text("id"), row.text("name"))
}
```

Streaming uses non-blocking `PQconsumeInput` + `poll(POLLIN, 0)` draining: slow downstream consumers apply natural socket backpressure, and coroutine cancellation cleanly sends `PQcancel` before recycling the connection.

## 5. Native Redis Caching & Cross-Instance Invalidation

For multi-instance deployments, enable `kotandem-cache-redis` (pure Kotlin/Native TCP/Unix Socket client):

- **Hot-data caching**: guarded by database row revisions so stale reads never overwrite newer writes.
- **Distributed rate limiting**: protects login, registration, and high-frequency write endpoints across instances.
- **Outbox + Inbox invalidation**: writes invalidation records inside the business transaction; an async relay executes Redis `DEL` and `PUBLISH` to evict peer caches without losing events on crash.

See [Database Dialects & Adapters](../../engineering/database-adapters.md) for the complete adapter capability matrix.

---

← Previous: [Tutorial 02: Write One Contract](02-shared-contract.md) · **Next Chapter**: [Tutorial 04: Realtime Subscriptions (WebSocket / SSE) & Multi-Instance Sync](04-realtime-sync.md) →
