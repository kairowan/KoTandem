package io.kotandem.server.transport

import io.kotandem.file.model.FileChecksum
import io.kotandem.file.model.FileContentTypes
import io.kotandem.file.model.FileLimits
import io.kotandem.file.model.FileNames
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use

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
)

/** 续传会话的持久化端口；所有失败都交给会话层关闭该会话，不返回伪造的成功结果。 */
internal interface FileResumeStore {
    /** 按更新时间倒序读取有界数量的会话和已确认前缀；损坏或超出界限的条目被忽略。 */
    suspend fun load(maxSessions: Int, maxBufferedBytes: Long): List<RestoredUpload>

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
) {
    /** 转成会话键；只在调用方已确认存在时使用。 */
    fun key(): UploadSessionKey = UploadSessionKey(tenantId, subject, id)
}

/**
 * Project Name: KoTandem
 * Class Name: DirectoryFileResumeStore
 * Description: 在专用目录中用哈希命名的元数据和追加式分块文件保存续传会话，支持重启恢复。
 *
 * 同一目录同一时间只允许一个服务实例使用，没有跨进程锁；哈希冲突会在创建时显式失败而不是覆盖其他会话。
 * 分块文件只追加，元数据通过临时文件原子替换。损坏、超限或不匹配的条目在恢复时被忽略；未完成的随机临时
 * 文件不参与读取。目录内容是未加密的临时上传数据，应由操作系统权限和部署目录保护。
 */
internal class DirectoryFileResumeStore(directory: String) : FileResumeStore {
    private val root: Path = directory.toPath()
    private val fileSystem: FileSystem = FileSystem.SYSTEM

    init {
        require(directory.isNotBlank() && '\u0000' !in directory) { "Invalid upload session directory" }
        require(fileSystem.metadataOrNull(root)?.isDirectory != false) { "Upload session path is not a directory" }
    }

    override suspend fun load(maxSessions: Int, maxBufferedBytes: Long): List<RestoredUpload> =
        withContext(Dispatchers.IO) {
            if (maxSessions <= 0 || maxBufferedBytes <= 0) return@withContext emptyList()
            val directory = fileSystem.metadataOrNull(root) ?: return@withContext emptyList()
            if (!directory.isDirectory) return@withContext emptyList()
            val candidates = mutableListOf<StoredResumeMeta>()
            for (path in fileSystem.list(root)) {
                if (!path.name.endsWith(META_SUFFIX)) continue
                val size = fileSystem.metadataOrNull(path)?.size ?: continue
                if (size !in 0..MAX_META_BYTES) continue
                val text = try {
                    fileSystem.source(path).buffer().use { it.readUtf8() }
                } catch (_: Exception) {
                    continue
                }
                val meta = try {
                    resumeJson.decodeFromString(StoredResumeMeta.serializer(), text)
                } catch (_: SerializationException) {
                    continue
                } catch (_: IllegalArgumentException) {
                    continue
                }
                if (!valid(meta)) continue
                val expected = fileName(meta.key()) + META_SUFFIX
                if (path.name != expected) continue
                candidates += meta
            }
            val result = mutableListOf<RestoredUpload>()
            var total = 0L
            for (meta in candidates.sortedByDescending { it.updatedAtMillis }) {
                if (result.size >= maxSessions) break
                val bytes = readPrefix(meta.key()) ?: continue
                if (bytes.size.toLong() > meta.totalSize || bytes.size.toLong() > maxBufferedBytes) continue
                if (total + bytes.size > maxBufferedBytes) continue
                result += RestoredUpload(
                    meta.key(), meta.name, meta.contentType, meta.totalSize, meta.checksum,
                    meta.overwrite, meta.chunkSize, meta.updatedAtMillis, bytes,
                )
                total += bytes.size
            }
            result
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

    private fun readPrefix(key: UploadSessionKey): ByteArray? {
        val path = dataPath(key)
        val size = fileSystem.metadataOrNull(path)?.size ?: 0L
        if (size < 0) return null
        return try {
            if (size == 0L) ByteArray(0) else fileSystem.source(path).buffer().use { it.readByteArray() }
        } catch (_: Exception) {
            null
        }
    }

    private fun readMeta(path: Path): StoredResumeMeta? = try {
        val size = fileSystem.metadataOrNull(path)?.size ?: return null
        if (size !in 0..MAX_META_BYTES) return null
        resumeJson.decodeFromString(StoredResumeMeta.serializer(), fileSystem.source(path).buffer().use { it.readUtf8() })
    } catch (_: Exception) {
        null
    }

    private fun writeMeta(key: UploadSessionKey, meta: StoredResumeMeta) {
        val target = metaPath(key)
        val temporary = root / (fileName(key) + ".meta.tmp")
        fileSystem.sink(temporary).buffer().use {
            it.writeUtf8(resumeJson.encodeToString(StoredResumeMeta.serializer(), meta))
            it.flush()
        }
        fileSystem.atomicMove(temporary, target)
    }

    private fun valid(meta: StoredResumeMeta): Boolean {
        if (!FileNames.isValidId(meta.id) || !FileNames.isValidName(meta.name)) return false
        if (!FileContentTypes.isValid(meta.contentType) || meta.totalSize < 0) return false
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
