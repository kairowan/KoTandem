package io.kotandem.test.database

import io.kotandem.data.error.ConstraintKind
import io.kotandem.data.error.ConstraintViolation
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Project Name: KoTandem
 * Class Name: InMemoryEntityStore
 * Description: 为服务端仓储单元测试提供协程安全的内存替身，支持唯一主键、乐观锁版本校验、逻辑删除与事务回滚快照。
 */
class InMemoryEntityStore<ID : Any, E : Any>(
    private val idOf: (E) -> ID,
    private val versionOf: ((E) -> Long)? = null,
    private val deletedOf: ((E) -> Boolean)? = null,
    private val uniqueKeys: List<(E) -> Any?> = emptyList(),
) {
    private val lock = Mutex()
    private val records = linkedMapOf<ID, E>()

    /** 预置测试数据；若主键或唯一键冲突则立即抛出约束违规。 */
    suspend fun seed(vararg entities: E) {
        lock.withLock {
            for (entity in entities) insertLocked(entity)
        }
    }

    /** 按主键读取未逻辑删除的记录，不存在或已删除时返回 null。 */
    suspend fun findById(id: ID): E? = lock.withLock {
        records[id]?.takeUnless(::isDeleted)
    }

    /** 按调用方主键顺序批量读取并去重，行为与生成仓储的 findByIds 一致。 */
    suspend fun findByIds(ids: List<ID>): List<E> = lock.withLock {
        val seen = linkedSetOf<ID>()
        val result = mutableListOf<E>()
        for (id in ids) {
            if (!seen.add(id)) continue
            val value = records[id] ?: continue
            if (!isDeleted(value)) result.add(value)
        }
        result
    }

    /** 返回全部未逻辑删除的记录快照。 */
    suspend fun findAll(): List<E> = lock.withLock {
        records.values.filterNot(::isDeleted)
    }

    /** 插入新记录；主键或声明的唯一键重复时抛出 [ConstraintViolation]。 */
    suspend fun insert(entity: E): E = lock.withLock {
        insertLocked(entity)
    }

    /** 插入或覆盖同一主键记录，仍校验其他记录上的唯一键冲突。 */
    suspend fun upsert(entity: E): E = lock.withLock {
        val id = idOf(entity)
        checkUniqueConstraintsLocked(entity, ignoreId = id)
        records[id] = entity
        entity
    }

    /**
     * 按主键更新记录。启用版本字段且提供 [expectedVersion] 时，仅在版本匹配时应用变更，
     * 不匹配或记录不存在时返回 null。
     */
    suspend fun updateById(
        id: ID,
        expectedVersion: Long? = null,
        transform: (E) -> E,
    ): E? = lock.withLock {
        val existing = records[id]?.takeUnless(::isDeleted) ?: return@withLock null
        if (!matchesVersion(existing, expectedVersion)) return@withLock null
        val updated = transform(existing)
        require(idOf(updated) == id) { "Primary key cannot change during updateById" }
        checkUniqueConstraintsLocked(updated, ignoreId = id)
        records[id] = updated
        updated
    }

    /** 按主键删除记录；版本不匹配或不存在时返回 null。 */
    suspend fun deleteById(id: ID, expectedVersion: Long? = null): E? = lock.withLock {
        val existing = records[id]?.takeUnless(::isDeleted) ?: return@withLock null
        if (!matchesVersion(existing, expectedVersion)) return@withLock null
        records.remove(id)
        existing
    }

    /**
     * 在内存快照边界内执行一组操作；若 [block] 抛出任何异常或被取消，自动恢复进入前的全部记录。
     */
    suspend fun <T> transaction(block: suspend () -> T): T {
        val snapshot = lock.withLock { LinkedHashMap(records) }
        return try {
            block()
        } catch (error: Throwable) {
            lock.withLock {
                records.clear()
                records.putAll(snapshot)
            }
            throw error
        }
    }

    /** 清空全部内存记录。 */
    suspend fun clear() {
        lock.withLock { records.clear() }
    }

    private fun insertLocked(entity: E): E {
        val id = idOf(entity)
        val existing = records[id]
        if (existing != null && !isDeleted(existing)) {
            throw ConstraintViolation(ConstraintKind.UNIQUE)
        }
        checkUniqueConstraintsLocked(entity, ignoreId = null)
        records[id] = entity
        return entity
    }

    private fun checkUniqueConstraintsLocked(candidate: E, ignoreId: ID?) {
        if (uniqueKeys.isEmpty() || isDeleted(candidate)) return
        for (extractor in uniqueKeys) {
            val key = extractor(candidate) ?: continue
            val conflict = records.entries.any { (otherId, other) ->
                otherId != ignoreId && !isDeleted(other) && extractor(other) == key
            }
            if (conflict) throw ConstraintViolation(ConstraintKind.UNIQUE)
        }
    }

    private fun isDeleted(entity: E): Boolean = deletedOf?.invoke(entity) == true

    private fun matchesVersion(entity: E, expectedVersion: Long?): Boolean {
        if (expectedVersion == null) return true
        val reader = versionOf ?: return true
        return reader(entity) == expectedVersion
    }
}
