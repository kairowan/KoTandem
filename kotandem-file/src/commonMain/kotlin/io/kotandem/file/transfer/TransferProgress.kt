package io.kotandem.file.transfer

import kotlinx.serialization.Serializable

/** 进度所属的方向；同一字节数对上传和下载的含义不同。 */
enum class TransferDirection { Upload, Download }

/**
 * 一次传输进度的快照：`transferredBytes` 是当前已确认发送或接收的字节数，`totalBytes` 已知时为总大小，
 * 未知时明确为 null。构造时拒绝负数，以及超过已知总大小的进度；`totalBytes == 0` 的已完成空传输合法。
 */
@Serializable
data class TransferProgress(
    val direction: TransferDirection,
    val transferredBytes: Long,
    val totalBytes: Long?,
) {
    init {
        require(transferredBytes >= 0) { "Invalid transferred byte count" }
        require(totalBytes == null || totalBytes >= transferredBytes) { "Invalid total byte count" }
    }

    /** 已知总大小时的完成比例，范围 0.0 到 1.0；总大小为 0 时为 1.0；总大小未知时为 null。 */
    val fraction: Double?
        get() = totalBytes?.let { total ->
            if (total == 0L) 1.0 else transferredBytes.toDouble() / total.toDouble()
        }

    /** 只有已知总大小且已传输字节数等于总大小时才为 true。 */
    val isComplete: Boolean get() = totalBytes != null && transferredBytes == totalBytes
}

/**
 * 传输循环在每个分块完成或确认后同步调用的进度回调。
 *
 * 回调在调用方协程内按进度递增顺序执行，不是挂起函数；耗时工作应由实现自行交给受管后台任务。回调抛出的
 * 异常原样传播并中止传输（取消异常照常传播）。回调对象由传输循环的调用方持有，不应缓存文件内容。
 */
fun interface TransferProgressListener {
    fun onProgress(progress: TransferProgress)
}
