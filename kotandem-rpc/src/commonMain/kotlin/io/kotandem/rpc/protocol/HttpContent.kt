package io.kotandem.rpc.protocol

/** 协议层已支持的请求与响应正文编码；默认始终是 JSON，其他编码必须显式协商。 */
enum class HttpContentFormat(val mediaType: String) {
    JSON("application/json"),
    CBOR("application/cbor"),
}

/** 请求正文可声明的 Content-Encoding 值；未知值由传输层拒绝，不得自行忽略。 */
enum class HttpContentCoding(val headerValue: String) {
    IDENTITY("identity"),
    GZIP("gzip"),
}

/**
 * 解析 Accept-Encoding、Accept 与 Content-Encoding 的共享规则。
 * 只实现与当前协议相关的 gzip 和 JSON/CBOR 选择，不依赖具体 HTTP 引擎。
 */
object HttpContentNegotiation {
    /** 判断服务端是否可按 gzip 响应；q=0 明确拒绝，通配符只在没有显式 gzip 时生效。 */
    fun acceptsGzip(acceptEncoding: List<String>?): Boolean {
        if (acceptEncoding == null) return false
        var explicit: Double? = null
        var wildcard: Double? = null
        for (value in acceptEncoding) {
            for (token in value.split(',')) {
                val parts = token.split(';')
                val coding = parts.firstOrNull()?.trim()?.lowercase().orEmpty()
                if (coding.isEmpty()) continue
                val quality = parseQuality(parts.drop(1)) ?: continue
                when (coding) {
                    "gzip" -> explicit = maxOf(explicit ?: 0.0, quality)
                    "*" -> wildcard = maxOf(wildcard ?: 0.0, quality)
                }
            }
        }
        return (explicit ?: wildcard ?: 0.0) > 0.0
    }

    /** 解析单个 Content-Encoding 值；空值表示 identity，未知或组合编码返回 null。 */
    fun parseContentEncoding(value: String?): HttpContentCoding? {
        val coding = value?.trim()?.lowercase().orEmpty()
        if (coding.isEmpty()) return HttpContentCoding.IDENTITY
        return HttpContentCoding.entries.firstOrNull { it.headerValue == coding }
    }

    /** 选择响应正文格式；CBOR 只有在比 JSON 权重更高时才被选中，默认与并列都保持 JSON。 */
    fun selectResponseFormat(accept: List<String>?): HttpContentFormat {
        if (accept.isNullOrEmpty()) return HttpContentFormat.JSON
        var json = 0.0
        var cbor = 0.0
        var wildcard = 0.0
        var any = false
        for (value in accept) {
            for (range in value.split(',')) {
                val parts = range.split(';')
                val media = parts.firstOrNull()?.trim()?.lowercase().orEmpty()
                if (media.isEmpty()) continue
                val quality = parseQuality(parts.drop(1)) ?: continue
                any = true
                when (media) {
                    "application/json" -> json = maxOf(json, quality)
                    "application/cbor" -> cbor = maxOf(cbor, quality)
                    "application/*" -> wildcard = maxOf(wildcard, quality)
                    "*/*" -> wildcard = maxOf(wildcard, quality)
                }
            }
        }
        if (!any) return HttpContentFormat.JSON
        if (json == 0.0 && wildcard > 0.0) json = wildcard
        if (cbor == 0.0 && wildcard > 0.0) cbor = wildcard
        return if (cbor > json) HttpContentFormat.CBOR else HttpContentFormat.JSON
    }

    private fun parseQuality(parameters: List<String>): Double? {
        var quality = 1.0
        for (parameter in parameters) {
            val name = parameter.substringBefore('=').trim().lowercase()
            if (name != "q") continue
            val raw = parameter.substringAfter('=', "").trim()
            val parsed = raw.toDoubleOrNull() ?: return null
            if (parsed.isNaN() || parsed !in 0.0..1.0) return null
            quality = parsed
        }
        return quality
    }
}
