package io.kotandem.file.transfer

import io.kotandem.file.model.FileChecksum

/**
 * Project Name: KoTandem
 * Class Name: UploadChunk
 * Description: 一个带绝对偏移的上传分块，可选携带客户端声明的校验和。
 *
 * 构造时复制 [bytes]，之后修改调用方原数组不会改变分块；[bytes] 在每次读取时返回同一数组，调用方不得
 * 修改它。偏移必须非负，内容不能为空，偏移加长度不能溢出。是否接受分块、校验摘要和执行大小上限由
 * [UploadChunkAssembler] 决定；checksum 非空时组装器只支持 FNV-1a 64 位算法。
 */
class UploadChunk(offset: Long, bytes: ByteArray, val checksum: FileChecksum? = null) {
    /** 分块首字节在完整文件中的绝对偏移。 */
    val offset: Long = offset

    /** 分块字节的私有副本；调用方不得修改。 */
    val bytes: ByteArray = bytes.copyOf()

    init {
        require(offset >= 0) { "Invalid upload chunk offset" }
        require(this.bytes.isNotEmpty()) { "Empty upload chunk" }
        require(offset <= Long.MAX_VALUE - this.bytes.size.toLong()) { "Upload chunk range overflows" }
    }

    /** 分块字节数。 */
    val length: Int get() = bytes.size

    /** 分块结束位置的排他偏移。 */
    val endExclusive: Long get() = offset + length
}
