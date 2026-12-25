package io.kotandem.server.plugin

import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.BusinessException
import io.kotandem.contract.error.KoTandemException
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.config.InvalidSetting
import io.kotandem.core.lifecycle.ModuleKey
import io.kotandem.rpc.call.RpcInterceptor
import io.kotandem.server.application.ApplicationPlugin
import io.kotandem.server.application.createApplicationPlugin
import kotlin.time.Clock
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/** 单次经过脱敏录制的契约调用记录，不含原始凭据与敏感正文，用于开发排障与回放比对。 */
@Serializable
data class RecordedCall(
    val procedure: String,
    val requestId: String,
    val traceId: String,
    val actor: String? = null,
    val status: Int,
    val durationMillis: Long,
    val errorCode: String? = null,
    val recordedAtMillis: Long,
)

/** 一次流量回放与预期状态码比对的结果汇总。 */
@Serializable
data class TrafficReplaySummary(
    val total: Int,
    val matched: Int,
    val mismatched: Int,
)

/** 有界契约调用录制器，支持导出与解析标准 NDJSON（JSON Lines）供本地重放排障。 */
class TrafficRecorder(private val capacity: Int = 512) {
    init {
        require(capacity > 0) { "Invalid traffic recorder capacity" }
    }

    private val mutex = Mutex()
    private val entries = ArrayDeque<RecordedCall>()

    /** 记录一条已脱敏的契约调用摘要。 */
    suspend fun record(entry: RecordedCall) {
        mutex.withLock {
            entries.addLast(entry)
            while (entries.size > capacity) entries.removeFirst()
        }
    }

    /** 返回当前有界窗口内的全部录制记录。 */
    suspend fun snapshot(): List<RecordedCall> = mutex.withLock { entries.toList() }

    /** 清空已录制记录。 */
    suspend fun clear() {
        mutex.withLock { entries.clear() }
    }

    /** 将录制记录导出为 NDJSON 文本（每行一条完整 JSON 记录）。 */
    suspend fun exportJsonLines(): String = snapshot().joinToString("\n") { call ->
        responseJson.encodeToString(RecordedCall.serializer(), call)
    }

    /**
     * Project Name: KoTandem
     * Class Name: Companion
     * Description: 提供 NDJSON 录制记录解析与确定性本地回放比对辅助函数。
     */
    companion object {
        /** 解析 NDJSON 文本为 [RecordedCall] 列表，忽略空行。 */
        fun parseJsonLines(jsonl: String): List<RecordedCall> = jsonl
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { line -> responseJson.decodeFromString(RecordedCall.serializer(), line) }
            .toList()

        /** 将录制序列逐条交由 [invoke] 重放，并统计响应 HTTP 状态码与原录制一致/不一致数量。 */
        suspend fun replay(
            calls: List<RecordedCall>,
            invoke: suspend (RecordedCall) -> Int,
        ): TrafficReplaySummary {
            var matched = 0
            var mismatched = 0
            for (call in calls) {
                val actualStatus = invoke(call)
                if (actualStatus == call.status) matched++ else mismatched++
            }
            return TrafficReplaySummary(total = calls.size, matched = matched, mismatched = mismatched)
        }
    }
}

/** [TrafficRecorderPlugin] 的配置项。 */
class TrafficRecorderConfig {
    /** 内存中保留的最近调用记录条数上限。 */
    var capacity: Int = 512

    /** 是否启用全局请求录制中间件。 */
    var enabled: Boolean = true
}

/** [TrafficRecorder] 在 DI 容器中的稳定键。 */
val TrafficRecorderKey: ModuleKey<TrafficRecorder> = ModuleKey("kotandem.traffic.recorder")

/**
 * 契约级流量录制插件：通过全局中间件零侵入记录每次 RPC/HTTP 调用的脱敏摘要、耗时与错误码，
 * 支持导出 NDJSON 并在本地开发/测试环境一键回放复现。
 */
val TrafficRecorderPlugin: ApplicationPlugin<TrafficRecorderConfig> = createApplicationPlugin(
    id = "kotandem.traffic.recorder",
    createConfig = ::TrafficRecorderConfig,
) {
    validate { _, cfg ->
        if (cfg.capacity <= 0) throw InvalidSetting("TRAFFIC_RECORDER_CAPACITY")
    }
    val capturedCfg = config
    modules {
        provide(TrafficRecorderKey) { TrafficRecorder(capturedCfg.capacity) }
    }
    if (capturedCfg.enabled) {
        middleware { services ->
            val recorder = services[TrafficRecorderKey]
            RpcInterceptor { context, next ->
                val started = TimeSource.Monotonic.markNow()
                try {
                    val response = next()
                    recorder.record(
                        RecordedCall(
                            procedure = context.procedure,
                            requestId = context.requestId,
                            traceId = context.traceId,
                            actor = context.principal?.subject,
                            status = 200,
                            durationMillis = started.elapsedNow().inWholeMilliseconds,
                            errorCode = null,
                            recordedAtMillis = Clock.System.now().toEpochMilliseconds(),
                        ),
                    )
                    response
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Throwable) {
                    val status = when (error) {
                        is BusinessException -> error.businessError.status
                        is RpcFailure -> error.error.status
                        else -> 500
                    }
                    val code = if (error is KoTandemException) error.code else "internal_error"
                    recorder.record(
                        RecordedCall(
                            procedure = context.procedure,
                            requestId = context.requestId,
                            traceId = context.traceId,
                            actor = context.principal?.subject,
                            status = status,
                            durationMillis = started.elapsedNow().inWholeMilliseconds,
                            errorCode = code,
                            recordedAtMillis = Clock.System.now().toEpochMilliseconds(),
                        ),
                    )
                    throw error
                }
            }
        }
    }
}
