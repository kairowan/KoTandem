package io.kotandem.scheduler.job

import kotlin.random.Random
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path
import okio.buffer

/** 本地 JSON 文件 v1 的包装格式；定义按 id 稳定排序保存。 */
@Serializable
private class JobStoreFile(val version: Int = 1, val definitions: List<JobDefinition> = emptyList())

internal expect fun localFileSystem(): FileSystem

/**
 * Project Name: KoTandem
 * Class Name: FileJobStore
 * Description: 使用 Okio FileSystem 将任务定义原子写入本地 JSON 文件的 JobStore。
 *
 * 同一实例的读写由互斥锁串行化；写入先落临时文件再 `atomicMove`，损坏文件不会被静默当成空表。
 * 多个实例或进程之间没有文件锁，不应同时对同一路径写入。
 */
class FileJobStore(
    private val path: Path,
    private val fileSystem: FileSystem = localFileSystem(),
) : JobStore {
    private val mutex = Mutex()
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = false
        classDiscriminator = "kind"
        prettyPrint = true
    }

    init {
        require(path.parent != null && path.name.isNotBlank()) { "Invalid job store path" }
    }

    override suspend fun get(id: String): JobDefinition? = mutex.withLock {
        load().firstOrNull { it.id == id }
    }

    override suspend fun list(): List<JobDefinition> = mutex.withLock { load().sortedBy { it.id } }

    override suspend fun put(definition: JobDefinition) = mutex.withLock {
        val all = load().associateBy { it.id }.toMutableMap()
        all[definition.id] = definition
        save(all.values.sortedBy { it.id })
    }

    override suspend fun remove(id: String): Boolean = mutex.withLock {
        val all = load().associateBy { it.id }.toMutableMap()
        if (all.remove(id) == null) return@withLock false
        save(all.values.sortedBy { it.id })
        true
    }

    private fun load(): List<JobDefinition> {
        if (!fileSystem.exists(path)) return emptyList()
        val text = try {
            val source = fileSystem.source(path).buffer()
            try {
                source.readUtf8()
            } finally {
                source.close()
            }
        } catch (_: Exception) {
            throw IllegalStateException("Cannot read job store")
        }
        val file = try {
            json.decodeFromString(JobStoreFile.serializer(), text)
        } catch (_: SerializationException) {
            throw IllegalStateException("Invalid job store")
        } catch (_: IllegalArgumentException) {
            throw IllegalStateException("Invalid job store")
        }
        require(file.version == 1) { "Unsupported job store version" }
        require(file.definitions.map { it.id }.distinct().size == file.definitions.size) { "Duplicate job id" }
        return file.definitions
    }

    private fun save(definitions: List<JobDefinition>) {
        val parent = path.parent ?: error("Invalid job store path")
        fileSystem.createDirectories(parent)
        val temporary = parent / ".${path.name}.${Random.nextLong().toString(16)}.tmp"
        try {
            fileSystem.write(temporary, mustCreate = true) {
                writeUtf8(json.encodeToString(JobStoreFile.serializer(), JobStoreFile(definitions = definitions)))
            }
            fileSystem.atomicMove(temporary, path)
        } finally {
            if (fileSystem.exists(temporary)) fileSystem.delete(temporary)
        }
    }
}
