package io.kotandem.file.store

import io.kotandem.file.model.FileChecksumAccumulator
import io.kotandem.file.model.FileChecksumMismatchException
import io.kotandem.file.model.FileInfo
import io.kotandem.file.model.FileLimits
import io.kotandem.file.model.FileNames
import io.kotandem.file.model.FileRange
import io.kotandem.file.transfer.FilePolicy
import io.kotandem.file.transfer.FilePolicyException
import io.kotandem.file.transfer.FilePolicyReason
import io.kotandem.file.transfer.FilePolicyViolation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/**
 * Project Name: KoTandem
 * Class Name: InMemoryFileStorage
 * Description: 在进程内保存不可变字节快照的 [FileStorage]，适合测试、临时上传和显式选择非持久化存储的会话。
 *
 * 同一实例用互斥锁原子提交元数据和内容；读取源前不在锁内等待调用方提供的 [FileSource]，所以可以用同一
 * 存储打开的源保存新文件而不会自锁。提交前所有内容都放在私有暂存数组里，取消、源异常、策略拒绝、长度
 * 或校验和失败都不会留下可见文件，也不会破坏旧版本。`overwrite = true` 时同一标识的并发保存按锁顺序
 * 最后提交者生效，每个版本都完整；`overwrite = false` 时只有一个并发保存能成功，其余抛出
 * [FileExistsException]。`open` 返回独立的字节副本，打开后覆盖或删除不影响正在读取的快照。
 *
 * 数据只在当前实例内且重启丢失，不加密、不共享、不限制总内存占用；默认上限来自
 * [FilePolicy.maxFileSizeBytes]，且不能超过 Int 最大值。源在每次挂起读取和提交前检查协程取消；保存在
 * 暂存阶段的取消不产生可见副作用。本实现不代替 HTTP 层的连接取消或限流。
 */
class InMemoryFileStorage(
    private val policy: FilePolicy = FilePolicy(),
) : FileStorage {
    private val mutex = Mutex()
    private val entries = mutableMapOf<String, Entry>()

    init {
        require(policy.maxFileSizeBytes <= Int.MAX_VALUE.toLong()) { "In-memory file size limit is too large" }
    }

    override suspend fun save(request: FileWriteRequest, source: FileSource): FileInfo {
        currentCoroutineContext().ensureActive()
        policy.checkMetadata(request.name, request.contentType)?.let { throw FilePolicyException(it) }
        request.expectedSize?.let { size ->
            policy.checkSize(size)?.let { throw FilePolicyException(it) }
        }
        if (!request.overwrite) {
            mutex.withLock {
                if (request.id in entries) throw FileExistsException(request.id)
            }
        }
        val chunks = mutableListOf<ByteArray>()
        val checksum = FileChecksumAccumulator()
        var total = 0L
        var offset = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val chunk = source.read(offset, FileLimits.DEFAULT_CHUNK_SIZE_BYTES) ?: break
            requireValidSourceChunk(chunk, FileLimits.DEFAULT_CHUNK_SIZE_BYTES)
            val chunkSize = chunk.size.toLong()
            if (chunkSize > policy.maxFileSizeBytes - total) {
                throw FilePolicyException(FilePolicyViolation(FilePolicyReason.FileTooLarge, policy.maxFileSizeBytes))
            }
            total += chunkSize
            val expectedSize = request.expectedSize
            if (expectedSize != null && total > expectedSize) {
                throw FileSizeMismatchException(expectedSize, total)
            }
            checksum.update(chunk)
            chunks.add(chunk)
            offset += chunk.size
        }
        val expectedSize = request.expectedSize
        if (expectedSize != null && total != expectedSize) throw FileSizeMismatchException(expectedSize, total)
        val actualChecksum = checksum.finish()
        request.expectedChecksum?.let { expected ->
            if (actualChecksum != expected) throw FileChecksumMismatchException(expected, actualChecksum)
        }
        val info = FileInfo(
            id = request.id,
            name = request.name,
            contentType = request.contentType,
            size = total,
            checksum = actualChecksum,
            createdAtMillis = Clock.System.now().toEpochMilliseconds(),
        )
        val bytes = ByteArray(total.toInt())
        var position = 0
        for (chunk in chunks) {
            chunk.copyInto(bytes, destinationOffset = position)
            position += chunk.size
        }
        currentCoroutineContext().ensureActive()
        mutex.withLock {
            if (!request.overwrite && request.id in entries) throw FileExistsException(request.id)
            entries[request.id] = Entry(info, bytes)
        }
        return info
    }

    override suspend fun open(id: String, range: FileRange?): FileSource? {
        currentCoroutineContext().ensureActive()
        FileNames.requireId(id)
        return mutex.withLock {
            val entry = entries[id] ?: return@withLock null
            val bytes = if (range == null) {
                entry.bytes.copyOf()
            } else {
                require(range.endInclusive < entry.info.size) { "Range outside file" }
                entry.bytes.copyOfRange(range.start.toInt(), range.endInclusive.toInt() + 1)
            }
            ByteArrayFileSource.takeOwnership(bytes)
        }
    }

    override suspend fun stat(id: String): FileInfo? {
        currentCoroutineContext().ensureActive()
        FileNames.requireId(id)
        return mutex.withLock { entries[id]?.info }
    }

    override suspend fun delete(id: String): Boolean {
        currentCoroutineContext().ensureActive()
        FileNames.requireId(id)
        return mutex.withLock { entries.remove(id) != null }
    }

    /**
     * Project Name: KoTandem
     * Class Name: Entry
     * Description: 保存一个已提交版本的公开元数据和不可变内容快照。
     */
    private class Entry(val info: FileInfo, val bytes: ByteArray)
}
