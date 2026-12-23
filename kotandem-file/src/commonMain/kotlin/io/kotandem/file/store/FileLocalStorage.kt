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
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okio.FileHandle
import okio.FileNotFoundException
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import kotlin.random.Random
import kotlin.time.Clock

/**
 * Project Name: KoTandem
 * Class Name: FileLocalStorage
 * Description: 基于 Okio FileSystem.SYSTEM 的跨平台本地文件存储，每个标识的单文件含头部和内容并原子替换。
 *
 * 目录由调用方提供并专用于本存储，首次保存时创建；空白目录被拒绝，标识必须是 [FileNames] 允许的 ASCII
 * 单段，展示名只写入头部而不参与路径拼接。保存先在目录内写 `.<临时名>` 的占位文件，完整流式写入内容并
 * 校验长度、FNV-1a 摘要和策略后，在同一目录用 `atomicMove` 原子替换目标，因此失败或取消不会发布半文件，
 * 未允许覆盖时旧文件保持不变。临时文件以点号开头，不可能与合法标识冲突；异常退出可能遗留此类文件，
 * 当前实现不扫描或自动清理它们，也不暴露为文件。
 *
 * 同一实例用互斥锁串行化提交、元数据读取和删除；读取阶段在锁外持有已打开的文件句柄，所以打开时的内容
 * 是稳定快照，之后同一实例的删除或覆盖不会使已取得源混入新版本。源必须由调用方关闭，否则会泄漏句柄。
 * 不支持多个实例或进程协调同一目录，也没有跨进程文件锁；外部进程直接修改或截断文件会产生
 * [FileStorageCorruptedException]。`overwrite = true` 时的同标识并发保存在本实例内最后提交者生效。
 *
 * Okio 的系统文件调用是阻塞的，取消在每次源读取前后和提交前由协程检查，不能在阻塞系统调用中途抢占。
 * 内容不加密，依靠操作系统文件权限保护；平台没有可用的 `FileSystem.SYSTEM`（例如浏览器）时不能构造或
 * 使用本实现，应在入口降级为 [InMemoryFileStorage] 或禁用文件功能。写入和重命名不额外执行目录 fsync，
 * 因此不承诺断电后的持久性，只保证正常返回、异常与取消下的原子可见性。HTTP 接入由 kotandem-server
 * 的 `/files` 路由负责，本存储自身不处理请求、认证或分块续传会话。
 */
class FileLocalStorage(
    directory: String,
    private val policy: FilePolicy = FilePolicy(),
) : FileStorage {
    private val fileSystem: FileSystem = localFileSystem()
    private val mutex = Mutex()
    private val root: Path

    init {
        require(directory.isNotBlank()) { "Invalid storage directory" }
        root = directory.toPath()
        require(fileSystem.metadataOrNull(root)?.isDirectory != false) { "Storage path is not a directory" }
    }

    override suspend fun save(request: FileWriteRequest, source: FileSource): FileInfo {
        currentCoroutineContext().ensureActive()
        policy.checkMetadata(request.name, request.contentType)?.let { throw FilePolicyException(it) }
        request.expectedSize?.let { size ->
            policy.checkSize(size)?.let { throw FilePolicyException(it) }
        }
        if (!request.overwrite) {
            mutex.withLock {
                if (fileSystem.metadataOrNull(filePath(request.id)) != null) throw FileExistsException(request.id)
            }
        }
        fileSystem.createDirectories(root)
        val temporaryPath = newTemporaryPath(request.id)
        var committed = false
        try {
            val checksum = FileChecksumAccumulator()
            var total = 0L
            var offset = 0L
            fileSystem.write(temporaryPath, mustCreate = true) {
                write(ByteArray(HEADER_BLOCK_SIZE))
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val chunk = source.read(offset, FileLimits.DEFAULT_CHUNK_SIZE_BYTES) ?: break
                    requireValidSourceChunk(chunk, FileLimits.DEFAULT_CHUNK_SIZE_BYTES)
                    val chunkSize = chunk.size.toLong()
                    if (chunkSize > policy.maxFileSizeBytes - total) {
                        throw FilePolicyException(
                            FilePolicyViolation(FilePolicyReason.FileTooLarge, policy.maxFileSizeBytes),
                        )
                    }
                    total += chunkSize
                    val expectedSize = request.expectedSize
                    if (expectedSize != null && total > expectedSize) {
                        throw FileSizeMismatchException(expectedSize, total)
                    }
                    write(chunk)
                    checksum.update(chunk)
                    offset += chunk.size
                }
                flush()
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
            writeHeader(temporaryPath, info)
            currentCoroutineContext().ensureActive()
            mutex.withLock {
                val target = filePath(request.id)
                if (!request.overwrite && fileSystem.metadataOrNull(target) != null) {
                    throw FileExistsException(request.id)
                }
                fileSystem.atomicMove(temporaryPath, target)
                committed = true
            }
            return info
        } finally {
            if (!committed) {
                // ponytail: 清理失败不能覆盖原始异常或取消；遗留的点号临时文件不参与读取，暂不自动清扫。
                try {
                    fileSystem.delete(temporaryPath, mustExist = false)
                } catch (_: Exception) {
                }
            }
        }
    }

    override suspend fun open(id: String, range: FileRange?): FileSource? {
        currentCoroutineContext().ensureActive()
        val path = filePath(id)
        return mutex.withLock {
            val handle = try {
                fileSystem.openReadOnly(path)
            } catch (_: FileNotFoundException) {
                return@withLock null
            }
            var handedOff = false
            try {
                val info = readHeader(handle, id)
                if (range != null) require(range.endInclusive < info.size) { "Range outside file" }
                val start = range?.start ?: 0L
                val length = range?.length ?: info.size
                val source = LocalFileSource(handle, id, CONTENT_BLOCK_SIZE + start, length)
                handedOff = true
                source
            } finally {
                if (!handedOff) handle.close()
            }
        }
    }

    override suspend fun stat(id: String): FileInfo? {
        currentCoroutineContext().ensureActive()
        val path = filePath(id)
        return mutex.withLock {
            val handle = try {
                fileSystem.openReadOnly(path)
            } catch (_: FileNotFoundException) {
                return@withLock null
            }
            try {
                readHeader(handle, id)
            } finally {
                handle.close()
            }
        }
    }

    override suspend fun delete(id: String): Boolean {
        currentCoroutineContext().ensureActive()
        val path = filePath(id)
        return mutex.withLock {
            if (fileSystem.metadataOrNull(path) == null) return@withLock false
            fileSystem.delete(path, mustExist = false)
            true
        }
    }

    private fun filePath(id: String): Path {
        FileNames.requireId(id)
        val path = root / id
        check(path.name == id) { "Invalid storage path" }
        return path
    }

    private fun newTemporaryPath(id: String): Path {
        val nonce = Random.nextLong().toString(16)
        val other = Random.nextLong().toString(16)
        return root / ".tmp-$id-$nonce-$other"
    }

    private fun writeHeader(path: Path, info: FileInfo) {
        val header = StoredFileHeader(
            format = HEADER_FORMAT,
            id = info.id,
            name = info.name,
            contentType = info.contentType,
            size = info.size,
            checksum = info.checksum ?: error("Saved file is missing a checksum"),
            createdAtMillis = info.createdAtMillis,
        )
        val json = FILE_HEADER_JSON.encodeToString(StoredFileHeader.serializer(), header).encodeToByteArray()
        if (json.size > HEADER_BLOCK_SIZE - 8) throw FileStorageException("File metadata exceeds header capacity")
        val block = ByteArray(8 + json.size)
        HEADER_MAGIC.copyInto(block, 0)
        block[4] = ((json.size ushr 24) and 0xFF).toByte()
        block[5] = ((json.size ushr 16) and 0xFF).toByte()
        block[6] = ((json.size ushr 8) and 0xFF).toByte()
        block[7] = (json.size and 0xFF).toByte()
        json.copyInto(block, 8)
        val handle = fileSystem.openReadWrite(path, mustExist = true)
        try {
            handle.write(0, block, 0, block.size)
            handle.flush()
        } finally {
            handle.close()
        }
    }

    private fun readHeader(handle: FileHandle, expectedId: String): FileInfo {
        val block = ByteArray(HEADER_BLOCK_SIZE)
        var filled = 0
        while (filled < HEADER_BLOCK_SIZE) {
            val count = handle.read(filled.toLong(), block, filled, HEADER_BLOCK_SIZE - filled)
            if (count <= 0) throw FileStorageCorruptedException(expectedId)
            filled += count
        }
        if (!block.copyOfRange(0, 4).contentEquals(HEADER_MAGIC)) throw FileStorageCorruptedException(expectedId)
        val headerLength = ((block[4].toInt() and 0xFF) shl 24) or
            ((block[5].toInt() and 0xFF) shl 16) or
            ((block[6].toInt() and 0xFF) shl 8) or
            (block[7].toInt() and 0xFF)
        if (headerLength <= 0 || headerLength > HEADER_BLOCK_SIZE - 8) {
            throw FileStorageCorruptedException(expectedId)
        }
        val header = try {
            FILE_HEADER_JSON.decodeFromString(
                StoredFileHeader.serializer(),
                block.decodeToString(8, 8 + headerLength),
            )
        } catch (error: SerializationException) {
            throw FileStorageCorruptedException(expectedId, error)
        } catch (error: IllegalArgumentException) {
            throw FileStorageCorruptedException(expectedId, error)
        }
        if (header.format != HEADER_FORMAT || header.id != expectedId) {
            throw FileStorageCorruptedException(expectedId)
        }
        val info = try {
            header.toFileInfo()
        } catch (error: IllegalArgumentException) {
            throw FileStorageCorruptedException(expectedId, error)
        }
        val expectedLength = CONTENT_BLOCK_SIZE + info.size
        if (handle.size() != expectedLength) throw FileStorageCorruptedException(expectedId)
        return info
    }

    /**
     * Project Name: KoTandem
     * Class Name: LocalFileSource
     * Description: 持有已打开本地文件句柄的快照读取会话，支持范围偏移并在关闭后拒绝读取。
     */
    private class LocalFileSource(
        private val handle: FileHandle,
        private val id: String,
        private val contentOffset: Long,
        override val size: Long,
    ) : FileSource {
        private var closed = false

        override suspend fun read(offset: Long, limit: Int): ByteArray? {
            requireFileReadArguments(offset, limit)
            check(!closed) { "File source is closed" }
            currentCoroutineContext().ensureActive()
            if (offset >= size) return null
            val count = minOf(limit.toLong(), size - offset).toInt()
            val bytes = ByteArray(count)
            var filled = 0
            while (filled < count) {
                val read = handle.read(contentOffset + offset + filled, bytes, filled, count - filled)
                if (read <= 0) throw FileStorageCorruptedException(id)
                filled += read
            }
            currentCoroutineContext().ensureActive()
            return bytes
        }

        override suspend fun close() {
            if (closed) return
            closed = true
            handle.close()
        }
    }
}

private const val HEADER_FORMAT = 1
private const val HEADER_BLOCK_SIZE = 4096
private const val CONTENT_BLOCK_SIZE = HEADER_BLOCK_SIZE.toLong()
private val HEADER_MAGIC = byteArrayOf('K'.code.toByte(), 'T'.code.toByte(), 'F'.code.toByte(), '1'.code.toByte())
private val FILE_HEADER_JSON = Json { ignoreUnknownKeys = true }

/** 仅在提供系统文件访问的平台取得 Okio 文件系统。 */
internal expect fun localFileSystem(): FileSystem
