package io.kotandem.file.store

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Project Name: KoTandem
 * Class Name: ByteArrayFileSource
 * Description: 将已有字节数组包装为可随机读取的 FileSource。
 *
 * 公共构造器复制字节，调用方之后修改原数组不会影响源；内部工厂 [takeOwnership] 接管已独立分配的数组
 * 以避免重复复制。读取返回新数组切片，不暴露内部缓冲。`close` 无操作且可重复调用。这里是内存视图，
 * 大小已知且读取不会阻塞；协程取消在读取前后检查并传播。
 */
class ByteArrayFileSource private constructor(
    private val bytes: ByteArray,
    @Suppress("UNUSED_PARAMETER") owned: Boolean,
) : FileSource {
    /** 复制 [bytes] 构造数据源；输出归调用方所有且之后可独立修改。 */
    constructor(bytes: ByteArray) : this(bytes.copyOf(), true)

    override val size: Long = bytes.size.toLong()

    override suspend fun read(offset: Long, limit: Int): ByteArray? {
        requireFileReadArguments(offset, limit)
        currentCoroutineContext().ensureActive()
        if (offset >= size) return null
        val count = minOf(limit.toLong(), size - offset).toInt()
        val start = offset.toInt()
        return bytes.copyOfRange(start, start + count)
    }

    override suspend fun close() {}

    internal companion object {
        /** 接管已经独立分配的数组，不再复制；调用方此后不得修改该数组。 */
        fun takeOwnership(bytes: ByteArray): ByteArrayFileSource = ByteArrayFileSource(bytes, false)
    }
}
