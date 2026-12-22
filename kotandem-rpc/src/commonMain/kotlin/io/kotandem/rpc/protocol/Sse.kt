package io.kotandem.rpc.protocol

/** 一条已解析或待编码的 Server-Sent Events 事件；[data] 为 null 表示仅携带 retry 等控制字段。 */
data class SseEvent(
    val id: String? = null,
    val event: String? = null,
    val data: String? = null,
    val retryMillis: Long? = null,
)

/** 与传输无关的 SSE 文本编解码，只负责字段语法和大小限制，不解释业务事件。 */
object SseCodec {
    const val DEFAULT_RETRY_MILLIS: Long = 1_000L
    const val MAX_LINE_LENGTH: Int = 8_192
    const val MAX_DATA_LENGTH: Int = 65_536

    /** 将事件编码为以空行结束的文本；字段中的换行只允许出现在 data 中。 */
    fun encode(event: SseEvent): String = buildString {
        event.id?.let { id ->
            require(id.isNotEmpty() && id.length <= 256 && id.none { it == '\r' || it == '\n' || it == '\u0000' }) {
                "Invalid SSE id"
            }
            append("id: ").append(id).append('\n')
        }
        event.event?.let { name ->
            require(name.isNotEmpty() && name.length <= 64 && name.all { it in '!'..'~' }) { "Invalid SSE event name" }
            append("event: ").append(name).append('\n')
        }
        event.retryMillis?.let { retry ->
            require(retry in 0..86_400_000L) { "Invalid SSE retry" }
            append("retry: ").append(retry).append('\n')
        }
        event.data?.let { data ->
            require(data.length <= MAX_DATA_LENGTH) { "SSE data too large" }
            for (line in data.split('\n')) append("data: ").append(line).append('\n')
        }
        append('\n')
    }

    /** 创建有界行解析器；同一个解析器可在重连后继续复用，但重连前应重置未完成字段。 */
    fun parser(): SseParser = SseParser()
}

/**
 * 按行累积 SSE 字段，空行时交付事件。丢弃注释行，限制单行与事件数据大小；
 * 解析失败抛出 IllegalArgumentException，调用方应关闭流并按协议错误处理。
 */
class SseParser internal constructor() {
    private val data = StringBuilder()
    private var eventName: String? = null
    private var eventId: String? = null
    private var retryMillis: Long? = null

    /** 输入一行（不含行尾），返回刚被空行终止的事件；心跳注释返回 null。 */
    fun feed(line: String): SseEvent? {
        require(line.length <= SseCodec.MAX_LINE_LENGTH) { "SSE line too long" }
        if (line.isEmpty()) return dispatch()
        if (line.startsWith(':')) return null
        val colon = line.indexOf(':')
        val field = if (colon < 0) line else line.substring(0, colon)
        var value = if (colon < 0) "" else line.substring(colon + 1)
        if (value.startsWith(' ')) value = value.substring(1)
        when (field) {
            "data" -> {
                val separator = if (data.isEmpty()) 0 else 1
                require(data.length + separator + value.length <= SseCodec.MAX_DATA_LENGTH) { "SSE data too large" }
                if (separator == 1) data.append('\n')
                data.append(value)
            }
            "event" -> {
                require(value.length <= 64) { "SSE event name too long" }
                eventName = value
            }
            "id" -> {
                require(value.length <= 256 && '\u0000' !in value) { "Invalid SSE id" }
                eventId = value
            }
            "retry" -> retryMillis = value.toLongOrNull()?.takeIf { it in 0..86_400_000L }
        }
        return null
    }

    /** 丢弃尚未完成的事件字段，重连后继续使用本解析器时调用。 */
    fun reset() {
        data.clear()
        eventName = null
        eventId = null
        retryMillis = null
    }

    private fun dispatch(): SseEvent? {
        if (data.isEmpty() && eventName == null && eventId == null && retryMillis == null) return null
        val event = SseEvent(
            id = eventId,
            event = eventName,
            data = if (data.isEmpty()) null else data.toString(),
            retryMillis = retryMillis,
        )
        reset()
        return event
    }
}
