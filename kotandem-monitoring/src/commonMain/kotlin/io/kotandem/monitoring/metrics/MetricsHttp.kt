package io.kotandem.monitoring.metrics

import io.kotandem.monitoring.lifecycle.Monitoring

/**
 * 与 HTTP 框架无关的监控响应：status 为 HTTP 状态码，contentType 为完整 Content-Type，
 * headers 只包含缓存、协商与 Allow 等辅助头，不重复 Content-Type。
 */
data class MetricsHttpResponse(
    val status: Int,
    val contentType: String,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
)

/**
 * 把 Monitoring 快照包装为路由层可直接适配的 HTTP 响应，处理请求方法、Accept 协商和可选就绪标记，不依赖 Ktor。
 *
 * 本对象不执行认证或授权。server 必须先在受保护的端点完成身份与权限校验，再把已认证请求交给本对象；
 * 不得把辅助函数本身当作访问控制，也不应记录 Accept 等请求头中的敏感信息。
 */
object MetricsHttp {
    /** Prometheus exposition format 0.0.4 的 Content-Type，显式带 UTF-8 字符集。 */
    const val PROMETHEUS_CONTENT_TYPE: String = "text/plain; version=0.0.4; charset=utf-8"

    private const val TEXT_CONTENT_TYPE: String = "text/plain; charset=utf-8"

    /**
     * 生成指标响应。GET 返回 `monitor.exportPrometheus()` 的当前文本；HEAD 保持相同状态和头且 body 为空。
     *
     * @param monitor 监控插件实例，调用时读取当前快照。
     * @param method HTTP 方法名，只接受 GET 与 HEAD（忽略大小写），其余返回 405 并带 Allow 头。
     * @param accept 请求的 Accept 头；缺失或为空时接受任意类型，否则仅接受覆盖 text/plain 的通配或精确类型且 q>0。
     * @param ready 应用是否就绪；false 时在方法与 Accept 检查通过后返回 503，不导出指标。
     */
    fun prometheus(
        monitor: Monitoring,
        method: String = "GET",
        accept: String? = null,
        ready: Boolean = true,
    ): MetricsHttpResponse {
        val normalizedMethod = method.uppercase()
        val head = normalizedMethod == "HEAD"
        if (normalizedMethod != "GET" && !head) {
            return plain(405, "Method Not Allowed\n", head = false, headers = mapOf("Allow" to "GET, HEAD"))
        }
        if (!ready) return plain(503, "Service Unavailable\n", head = head)
        if (qualityForPrometheusText(accept) <= 0.0) return plain(406, "Not Acceptable\n", head = head)
        val body = monitor.exportPrometheus()
        return MetricsHttpResponse(
            status = 200,
            contentType = PROMETHEUS_CONTENT_TYPE,
            body = if (head) "" else body,
            headers = mapOf("Cache-Control" to "no-store", "Vary" to "Accept"),
        )
    }

    private fun plain(
        status: Int,
        body: String,
        head: Boolean,
        headers: Map<String, String> = emptyMap(),
    ): MetricsHttpResponse = MetricsHttpResponse(
        status = status,
        contentType = TEXT_CONTENT_TYPE,
        body = if (head) "" else body,
        headers = headers,
    )

    private fun qualityForPrometheusText(accept: String?): Double {
        if (accept.isNullOrBlank()) return 1.0
        var bestSpecificity = 0
        var bestQuality = 0.0
        for (range in accept.split(',')) {
            val parameters = range.split(';')
            val mediaType = parameters.first().trim().lowercase()
            val specificity = when (mediaType) {
                "text/plain" -> 3
                "text/*" -> 2
                "*/*" -> 1
                else -> continue
            }
            val quality = quality(parameters.drop(1)) ?: continue
            if (specificity > bestSpecificity || (specificity == bestSpecificity && quality > bestQuality)) {
                bestSpecificity = specificity
                bestQuality = quality
            }
        }
        return bestQuality
    }

    private fun quality(parameters: List<String>): Double? {
        for (parameter in parameters) {
            val trimmed = parameter.trim()
            if (trimmed.isEmpty()) continue
            val separator = trimmed.indexOf('=')
            if (separator <= 0) continue
            if (!trimmed.substring(0, separator).trim().equals("q", ignoreCase = true)) continue
            val value = trimmed.substring(separator + 1).trim().toDoubleOrNull() ?: return null
            return if (value in 0.0..1.0) value else null
        }
        return 1.0
    }
}
