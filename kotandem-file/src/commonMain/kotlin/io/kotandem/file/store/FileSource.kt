package io.kotandem.file.store

import io.kotandem.file.model.FileLimits

/**
 * Project Name: KoTandem
 * Class Name: FileSource
 * Description: 拥有所有权的随机访问字节源，按偏移读取至多 limit 字节并在 EOF 返回 null。
 *
 * 每次 [read] 是独立挂起调用，生产者只在被请求时产生一个分块，因此调用方逐块处理即获得背压；实现不得
 * 在内部预读无界内容。返回值是调用方拥有的新数组，长度在 1 到 limit 之间（允许短读），offset 大于等于
 * 逻辑末尾时返回 null；offset 为负或 limit 不在 1 到 [FileLimits.MAX_CHUNK_SIZE_BYTES] 时抛出
 * [IllegalArgumentException]。`size` 在未知时为 null，此时只能从 0 顺序读取直到 null。
 *
 * 挂起读取必须在取消时抛出 CancellationException（不能吞掉取消），并且不应在取消后继续占用新资源。
 * 源在关闭前独占其底层资源，由取得它的调用方负责在 finally 中调用可重复的 [close]；存储的 `save` 不关闭
 * 传入的源。一个源不应被多个协程并发读取，需要并发时各自打开独立源。
 */
interface FileSource {
    /** 已知的字节总长度；未知时为 null。 */
    val size: Long?

    /** 读取从 [offset] 开始至多 [limit] 字节；到达末尾返回 null，允许返回不足 limit 的数据。 */
    suspend fun read(offset: Long, limit: Int): ByteArray?

    /** 释放本源的资源；必须可重复调用，调用后不应再读取。 */
    suspend fun close()
}

internal fun requireFileReadArguments(offset: Long, limit: Int) {
    require(offset >= 0) { "Invalid read offset" }
    require(limit in 1..FileLimits.MAX_CHUNK_SIZE_BYTES) { "Invalid read limit" }
}

internal fun requireValidSourceChunk(chunk: ByteArray, requestedLimit: Int) {
    check(chunk.isNotEmpty()) { "FileSource returned an empty chunk" }
    check(chunk.size <= requestedLimit) { "FileSource returned more bytes than requested" }
}
