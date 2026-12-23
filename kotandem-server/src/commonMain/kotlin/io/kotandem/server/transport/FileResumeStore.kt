package io.kotandem.server.transport

import io.kotandem.file.model.FileChecksum
import io.kotandem.file.model.FileChecksumAccumulator
import io.kotandem.file.model.FileContentTypes
import io.kotandem.file.model.FileLimits
import io.kotandem.file.model.FileNames
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import kotlin.time.Clock

private const val META_SUFFIX = ".meta"
private const val MAX_META_BYTES = 16_384L
private val resumeJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/** 恢复到内存中的续传会话元数据与连续前缀，由持久化实现按界限读取。 */
internal data class RestoredUpload(
    val key: UploadSessionKey,
    val name: String,
    val contentType: String,
    val totalSize: Long,
    val checksum: FileChecksum?,
    val overwrite: Boolean,
    val chunkSize: Int,
    val updatedAtMillis: Long,
    val bytes: ByteArray,
    val prefix: FileChecksumAccumulator,
)

/** 续传会话的持久化端口；追加失败后可从磁盘重新确认提交边界。 */
internal interface FileResumeStore {
    /** 按更新时间倒序读取有界数量的会话和已确认前缀；损坏或超出界限的条目被忽略。 */
    suspend fun load(limits: FileResumeLimits): List<RestoredUpload>

    /** 写入失败后按磁盘最后一次成功提交的元数据恢复该会话。 */
    suspend fun recover(key: UploadSessionKey, remaining: Long): RestoredUpload?

    /** 创建新会话元数据并清空旧的未确认内容。 */
    suspend fun create(key: UploadSessionKey, meta: StoredResumeMeta)

    /** 原子更新已存在会话的元数据。 */
    suspend fun update(key: UploadSessionKey, meta: StoredResumeMeta)

    /** 将已接受的分块追加到连续前缀末尾；文件当前长度必须等于 [offset]。 */
    suspend fun append(key: UploadSessionKey, offset: Long, bytes: ByteArray)

    /** 幂等删除会话元数据和已确认前缀。 */
    suspend fun delete(key: UploadSessionKey)
}

/** 可序列化的续传元数据文件；与连续前缀数据文件同名但分离，避免每次分块重写全部内容。 */
@Serializable
internal data class StoredResumeMeta(
    val tenantId: String? = null,
    val subject: String,
    val id: String,
    val name: String,
    val contentType: String,
    val totalSize: Long,
    val checksum: FileChecksum? = null,
    val overwrite: Boolean,
    val chunkSize: Int,
    val updatedAtMillis: Long,
    val confirmedBytes: Long? = null,
    val prefixChecksum: FileChecksum? = null,
) {
    /** 转成会话键；只在调用方已确认存在时使用。 */
    fun key(): UploadSessionKey = UploadSessionKey(tenantId, subject, id)
}

internal expect fun localFileSystem(): FileSystem

/**
 * Project Name: KoTandem
 * Class Name: DirectoryFileResumeStore
 * Description: 在专用目录中用哈希命名的元数据和追加式分块文件保存续传会话，支持重启恢复。
 *
 * 同一目录同一时间只允许一个服务实例使用，没有跨进程锁；哈希冲突会在创建时显式失败而不是覆盖其他会话。
 * 分块文件只追加，元数据通过临时文件原子替换。损坏、超限或不匹配的条目在恢复时被忽略；未完成的临时
 * 文件不参与读取。目录内容是未加密的临时上传数据，应由操作系统权限和部署目录保护。
 */
internal class DirectoryFileResumeStore(directory: String) : FileResumeStore {
    private val root: Path = directory.toPath()
    private val fileSystem: FileSystem = localFileSystem()

    init {
        require(directory.isNotBlank() && '\u0000' !in directory) { "Invalid upload session directory" }
        require(fileSystem.metadataOrNull(root)?.isDirectory != false) { "Upload session path is not a directory" }
    }

    override suspend fun load(limits: FileResumeLimits): List<RestoredUpload> =
        withContext(Dispatchers.IO) {
            if (fileSystem.metadataOrNull(root)?.isDirectory != true) return@withContext emptyList()
            val now = Clock.System.now().toEpochMilliseconds()
            val candidates = mutableListOf<StoredResumeMeta>()
            for (path in fileSystem.list(root)) {
                if (!path.name.endsWith(META_SUFFIX)) continue
                val meta = readMeta(path) ?: continue
                if (!valid(meta) || path != metaPath(meta.key())) continue
                if (now - meta.updatedAtMillis > limits.idleTimeout.inWholeMilliseconds) {
                    delete(meta.key())
                    continue
                }
                if (meta.totalSize <= limits.maxBufferedBytes) candidates += meta
            }
            val result = mutableListOf<RestoredUpload>()
            var remaining = limits.maxBufferedBytes
            for (meta in candidates.sortedByDescending { it.updatedAtMillis }) {
                if (result.size >= limits.maxSessions) break
                val entry = readPrefix(meta, remaining) ?: continue
                result += entry
                remaining -= entry.bytes.size
            }
            result
        }

    override suspend fun recover(key: UploadSessionKey, remaining: Long): RestoredUpload? =
        withContext(Dispatchers.IO) {
            val meta = readMeta(metaPath(key)) ?: return@withContext null
            if (!valid(meta) || meta.key() != key) return@withContext null
            readPrefix(meta, remaining)
        }

    override suspend fun create(key: UploadSessionKey, meta: StoredResumeMeta): Unit = withContext(Dispatchers.IO) {
        fileSystem.createDirectories(root)
        val metaPath = metaPath(key)
        if (fileSystem.metadataOrNull(metaPath) != null) {
            val existing = readMeta(metaPath) ?: throw IllegalStateException("Corrupt upload session metadata")
            check(existing.key() == key) { "Upload session storage key collision" }
        }
        fileSystem.delete(dataPath(key), mustExist = false)
        writeMeta(key, meta)
    }

    override suspend fun update(key: UploadSessionKey, meta: StoredResumeMeta): Unit = withContext(Dispatchers.IO) {
        if (fileSystem.metadataOrNull(metaPath(key)) == null) {
            throw IllegalStateException("Upload session metadata missing")
        }
        writeMeta(key, meta)
    }

    override suspend fun append(key: UploadSessionKey, offset: Long, bytes: ByteArray): Unit = withContext(Dispatchers.IO) {
        val path = dataPath(key)
        val size = fileSystem.metadataOrNull(path)?.size ?: 0L
        check(size == offset) { "Upload session journal is not contiguous" }
        val sink = fileSystem.appendingSink(path).buffer()
        try {
            sink.write(bytes)
            sink.flush()
        } finally {
            sink.close()
        }
    }

    override suspend fun delete(key: UploadSessionKey): Unit = withContext(Dispatchers.IO) {
        fileSystem.delete(dataPath(key), mustExist = false)
        fileSystem.delete(metaPath(key), mustExist = false)
    }

    private fun readPrefix(meta: StoredResumeMeta, remaining: Long): RestoredUpload? {
        val path = dataPath(meta.key())
        val info = fileSystem.metadataOrNull(path)
        if (info != null && !info.isRegularFile) return null
        val size = info?.size ?: 0L
        // 旧格式没有提交位置，只能验证空前缀或带完整校验和的成品。
        val confirmed = meta.confirmedBytes ?: when {
            size == 0L -> 0L
            size == meta.totalSize && meta.checksum != null -> size
            else -> return null
        }
        if (confirmed !in 0..remaining || size !in confirmed..meta.totalSize) return null
        if (meta.confirmedBytes != null && meta.prefixChecksum == null) return null
        return try {
            val bytes = if (confirmed == 0L) ByteArray(0) else {
                fileSystem.source(path).buffer().use { it.readByteArray(confirmed) }
            }
            val prefix = FileChecksumAccumulator().apply { update(bytes) }
            val actual = prefix.finish()
            if (meta.prefixChecksum != null && actual != meta.prefixChecksum) return null
            if (confirmed == meta.totalSize && meta.checksum != null && actual != meta.checksum) return null
            // 分块落盘后、元数据替换前进程可能退出。仅在校验通过后裁掉未提交的尾部。
            if (size > confirmed) {
                fileSystem.openReadWrite(path, mustExist = true).use { it.resize(confirmed) }
            }
            RestoredUpload(
                meta.key(), meta.name, meta.contentType, meta.totalSize, meta.checksum,
                meta.overwrite, meta.chunkSize, meta.updatedAtMillis, bytes, prefix,
            )
        } catch (_: IOException) {
            null
        }
    }

    private fun readMeta(path: Path): StoredResumeMeta? = try {
        val info = fileSystem.metadataOrNull(path) ?: return null
        if (!info.isRegularFile) return null
        val size = info.size ?: return null
        if (size !in 0..MAX_META_BYTES) return null
        resumeJson.decodeFromString(StoredResumeMeta.serializer(), fileSystem.source(path).buffer().use { it.readUtf8(size) })
    } catch (_: Exception) {
        null
    }

    private fun writeMeta(key: UploadSessionKey, meta: StoredResumeMeta) {
        val target = metaPath(key)
        val temporary = root / (fileName(key) + ".meta.tmp")
        val encoded = resumeJson.encodeToString(StoredResumeMeta.serializer(), meta).encodeToByteArray()
        require(encoded.size <= MAX_META_BYTES) { "Upload session metadata exceeds limit" }
        fileSystem.sink(temporary).buffer().use {
            it.write(encoded)
            it.flush()
        }
        fileSystem.atomicMove(temporary, target)
    }

    private fun valid(meta: StoredResumeMeta): Boolean {
        if (!FileNames.isValidId(meta.id) || !FileNames.isValidName(meta.name)) return false
        if (!FileContentTypes.isValid(meta.contentType) || meta.totalSize !in 0..Int.MAX_VALUE.toLong()) return false
        if (meta.chunkSize !in 1..FileLimits.MAX_CHUNK_SIZE_BYTES) return false
        if (meta.updatedAtMillis < 0) return false
        if (meta.subject.isBlank() || '\u0000' in meta.subject) return false
        if (meta.tenantId != null && !meta.tenantId.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"))) return false
        if (meta.checksum != null && meta.checksum.algorithm != FileChecksum.FNV1A64) return false
        return true
    }

    private fun fileName(key: UploadSessionKey): String {
        val text = buildString {
            append(key.tenantId?.length ?: -1).append(':').append(key.tenantId.orEmpty()).append('|')
            append(key.subject.encodeToByteArray().size).append(':').append(key.subject).append('|')
            append(key.id)
        }
        return FileChecksum.fnv1a64(text.encodeToByteArray()).value
    }

    private fun metaPath(key: UploadSessionKey): Path = root / (fileName(key) + META_SUFFIX)

    private fun dataPath(key: UploadSessionKey): Path = root / (fileName(key) + ".data")
}
