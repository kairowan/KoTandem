package io.kotandem.scheduler.job

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Project Name: KoTandem
 * Class Name: InMemoryJobStore
 * Description: 单进程内保护任务定义的内存测试存储，不提供持久化或跨实例共享。
 *
 * [list] 按 ID 升序返回，便于测试与展示得到稳定结果；写入覆盖相同 ID。
 */
class InMemoryJobStore : JobStore {
    private val mutex = Mutex()
    private val definitions = mutableMapOf<String, JobDefinition>()

    override suspend fun get(id: String): JobDefinition? = mutex.withLock { definitions[id] }

    override suspend fun list(): List<JobDefinition> =
        mutex.withLock { definitions.values.sortedBy { it.id } }

    override suspend fun put(definition: JobDefinition) {
        mutex.withLock { definitions[definition.id] = definition }
    }

    override suspend fun remove(id: String): Boolean = mutex.withLock { definitions.remove(id) != null }
}
