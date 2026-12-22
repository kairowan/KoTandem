package io.kotandem.server.transport

import io.kotandem.contract.error.RpcError
import io.kotandem.core.context.Principal
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.response.respondText
import kotlinx.coroutines.CancellationException

/**
 * 受保护的 Prometheus 文本出口：先完成 Bearer 身份与访问策略校验，再处理 GET/HEAD。
 * GET 返回调用方提供的当前导出文本，HEAD 返回相同状态与头部但空正文，其他方法返回 405 与 Allow。
 * 导出失败只返回固定内部错误码，不转发异常原文；所有响应均带 no-store。
 */
internal suspend fun ApplicationCall.respondPrometheus(
    export: () -> String,
    authenticate: suspend (String) -> Principal?,
    allowed: (Principal) -> Boolean,
) {
    response.headers.append(HttpHeaders.CacheControl, NO_STORE_METRICS)
    authorizedPrincipal(authenticate, allowed) ?: return
    val head = when (request.httpMethod) {
        HttpMethod.Get -> false
        HttpMethod.Head -> true
        else -> {
            response.headers.append(HttpHeaders.Allow, "GET, HEAD")
            respondErrorJson(HttpStatusCode.MethodNotAllowed, "method_not_allowed")
            return
        }
    }
    val text = try {
        export()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        respondErrorJson(HttpStatusCode.InternalServerError, RpcError.INTERNAL.code)
        return
    }
    respondText(
        text = if (head) "" else text,
        contentType = ContentType.parse(PROMETHEUS_CONTENT_TYPE),
        status = HttpStatusCode.OK,
    )
}

/** Prometheus 文本格式的稳定 Content-Type，与常见抓取端协商要求的版本参数一致。 */
internal const val PROMETHEUS_CONTENT_TYPE: String = "text/plain; version=0.0.4; charset=utf-8"

private const val NO_STORE_METRICS = "no-store"
