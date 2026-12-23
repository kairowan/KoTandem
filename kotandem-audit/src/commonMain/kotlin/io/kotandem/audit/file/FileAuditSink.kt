package io.kotandem.audit.file

import io.kotandem.core.audit.AuditEvent
import io.kotandem.core.audit.AuditSink
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.FileSystem
import okio.Path
import okio.buffer

internal expect fun localFileSystem(): FileSystem

/**
 * Project Name: KoTandem
 * Class Name: FileAuditSink
 * Description: 将白名单审计事件逐行 JSON 追加到本地文件，供后续采集或归档。
 *
 * 同一实例写入由互斥锁串行化；文件采用追加写入。设置 `maxFileBytes` 后达到大小阈值时把旧文件
 * 原子移动为同名 `.1` 备份（只保留一份），不提供跨进程锁或多份轮转。
 * 文件可能含主体和资源标识，应用应按业务数据设置访问权限和保留期限。
 */
class FileAuditSink(
    private val path: Path,
    private val fileSystem: FileSystem = localFileSystem(),
    private val maxFileBytes: Long? = null,
) : AuditSink {
    private val mutex = Mutex()

    init {
        require(path.parent != null && path.name.isNotBlank()) { "Invalid audit path" }
        require(maxFileBytes == null || maxFileBytes > 0) { "Invalid audit max size" }
    }

    override suspend fun write(event: AuditEvent) = mutex.withLock {
        if (maxFileBytes != null) {
            val size = fileSystem.metadataOrNull(path)?.size ?: 0L
            if (size >= maxFileBytes) rotate()
        }
        val line = buildJsonObject {
            put("action", event.action)
            put("result", event.result.name.lowercase())
            event.actor?.let { put("actor", it) }
            event.targetType?.let { put("targetType", it) }
            event.targetId?.let { put("targetId", it) }
            event.requestId?.let { put("requestId", it) }
            event.traceId?.let { put("traceId", it) }
        }.toString()
        path.parent?.let { fileSystem.createDirectories(it) }
        val sink = fileSystem.appendingSink(path).buffer()
        try {
            sink.writeUtf8(line)
            sink.writeUtf8("\n")
            sink.flush()
        } finally {
            sink.close()
        }
    }

    private fun rotate() {
        val parent = path.parent ?: error("Invalid audit path")
        val backup = parent / (path.name + ".1")
        if (fileSystem.exists(backup)) fileSystem.delete(backup)
        fileSystem.atomicMove(path, backup)
    }
}
