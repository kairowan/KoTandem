package io.kotandem.app.backend.bootstrap

import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import platform.posix.fputs
import platform.posix.getenv
import platform.posix.stderr

/** 仅供 Linux 同机压测使用。独立进程入口只向标准错误写入 GC 序号和单调时钟时间戳。 */
@OptIn(ExperimentalForeignApi::class, ExperimentalStdlibApi::class, NativeRuntimeApi::class)
fun gcProbeMain(args: Array<String>): Unit = runBlocking {
    // 只在独立探针设置。目标堆仍可自动调整，最大值不限制进程 RSS。
    getenv("KOTANDEM_PROBE_HEAP_MIB")?.toKString()?.let { raw ->
        val sizes = raw.split(',').map { it.toLongOrNull() ?: 0L }
        require(sizes.size == 3 && sizes.all { it in 1..256 } && sizes[0] <= sizes[1] && sizes[1] <= sizes[2])
        GC.minHeapBytes = sizes[0] * 1_048_576L
        GC.maxHeapBytes = sizes[2] * 1_048_576L
        GC.targetHeapBytes = sizes[1] * 1_048_576L
    }
    fputs("KOTANDEM_GC ready\n", stderr)
    val sampler = launch(Dispatchers.Default) {
        var previous = -1L
        while (isActive) {
            val info = GC.lastGCInfo
            if (info != null && info.epoch != previous) {
                previous = info.epoch
                // 只统计所有业务线程都已挂起的区间，排除等待线程到达安全点的时间。
                val before = info.memoryUsageBefore.getValue("heap").totalObjectsSizeBytes
                val after = info.memoryUsageAfter.getValue("heap").totalObjectsSizeBytes
                val swept = info.sweepStatistics.getValue("heap").sweptCount
                fputs(
                    "KOTANDEM_GC ${info.epoch} ${info.firstPauseStartTimeNs} ${info.firstPauseEndTimeNs} " +
                        "${info.secondPauseStartTimeNs ?: 0} ${info.secondPauseEndTimeNs ?: 0} " +
                        "$before $after $swept\n",
                    stderr,
                )
            }
            delay(1)
        }
    }
    try {
        main(args)
    } finally {
        sampler.cancelAndJoin()
    }
}
