package io.kotandem.server.transport

import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.context.Principal
import io.kotandem.core.health.HealthProbe
import io.kotandem.core.health.HealthRegistry
import io.kotandem.core.health.HealthReport
import io.kotandem.core.health.HealthStatus
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * liveness 端点：只在接受流量时评估 LIVENESS 检查，从不读取 readiness 或 startup 依赖。
 * 未接受流量时返回 503，明确区分进程存活与应用停机。
 */
internal suspend fun ApplicationCall.respondLiveness(accepting: Boolean, health: HealthRegistry) {
    response.headers.append(HttpHeaders.CacheControl, NO_STORE)
    if (!accepting) {
        respondHealthStatus(HttpStatusCode.ServiceUnavailable, "unavailable")
        return
    }
    val report = health.liveness()
    when (report.status) {
        HealthStatus.UP -> respondHealthStatus(HttpStatusCode.OK, "ok")
        HealthStatus.DOWN -> respondHealthStatus(HttpStatusCode.ServiceUnavailable, "unavailable")
        HealthStatus.DEGRADED -> respondHealthStatus(HttpStatusCode.OK, "degraded")
        HealthStatus.UNKNOWN -> respondHealthStatus(HttpStatusCode.OK, "unknown")
    }
}

/**
 * readiness 端点：接受流量且 readiness 聚合非 DOWN 时可用；可选依赖失败或 DEGRADED 返回 200 和 degraded，
 * UNKNOWN 视为尚不能接入流量并返回 503。没有检查时保持原有 ready 响应。
 */
internal suspend fun ApplicationCall.respondReadiness(accepting: Boolean, health: HealthRegistry) {
    response.headers.append(HttpHeaders.CacheControl, NO_STORE)
    if (!accepting) {
        respondHealthStatus(HttpStatusCode.ServiceUnavailable, "unavailable")
        return
    }
    val report = health.readiness()
    when (report.status) {
        HealthStatus.UP -> respondHealthStatus(HttpStatusCode.OK, "ready")
        HealthStatus.DOWN -> respondHealthStatus(HttpStatusCode.ServiceUnavailable, "unavailable")
        HealthStatus.DEGRADED -> respondHealthStatus(HttpStatusCode.OK, "degraded")
        HealthStatus.UNKNOWN -> respondHealthStatus(HttpStatusCode.ServiceUnavailable, "unknown")
    }
}

/** startup 端点：接受流量后评估 STARTUP 检查；空注册表立即可用，强依赖失败或未知状态返回 503。 */
internal suspend fun ApplicationCall.respondStartup(accepting: Boolean, health: HealthRegistry) {
    response.headers.append(HttpHeaders.CacheControl, NO_STORE)
    if (!accepting) {
        respondHealthStatus(HttpStatusCode.ServiceUnavailable, "unavailable")
        return
    }
    val report = health.startup()
    when (report.status) {
        HealthStatus.UP -> respondHealthStatus(HttpStatusCode.OK, "started")
        HealthStatus.DOWN -> respondHealthStatus(HttpStatusCode.ServiceUnavailable, "unavailable")
        HealthStatus.DEGRADED -> respondHealthStatus(HttpStatusCode.OK, "degraded")
        HealthStatus.UNKNOWN -> respondHealthStatus(HttpStatusCode.ServiceUnavailable, "unknown")
    }
}

/**
 * 受保护的详情端点：验证 Bearer 身份与访问策略后返回所有检查的聚合视图。
 * 只输出名称、状态、required、probes、可公开说明和依赖摘要；注册表合成的超时/异常不会携带原文。
 * 未认证返回 401，权限策略拒绝返回 403，授权通过后无论聚合状态如何都返回 200 供诊断。
 */
internal suspend fun ApplicationCall.respondHealthDetails(
    authenticate: suspend (String) -> Principal?,
    allowed: (Principal) -> Boolean,
    health: HealthRegistry,
) {
    response.headers.append(HttpHeaders.CacheControl, NO_STORE)
    authorizedPrincipal(authenticate, allowed) ?: return
    respondText(healthDetailsJson(health.details()), ContentType.Application.Json)
}

/**
 * 共享的 Bearer 访问检查：使用传入的认证函数验证凭证并执行策略，拒绝时写出稳定错误并返回 null。
 * 认证异常只映射为固定错误码，不把异常原文写入响应。
 */
internal suspend fun ApplicationCall.authorizedPrincipal(
    authenticate: suspend (String) -> Principal?,
    allowed: (Principal) -> Boolean,
): Principal? {
    val actor = try {
        authenticate(bearer())
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (failure: RpcFailure) {
        val error = failure.error
        if (error == RpcError.UNAUTHENTICATED) response.headers.append(HttpHeaders.WWWAuthenticate, "Bearer")
        respondErrorJson(HttpStatusCode.fromValue(error.status), error.code)
        return null
    } catch (_: Exception) {
        respondErrorJson(HttpStatusCode.InternalServerError, RpcError.INTERNAL.code)
        return null
    }
    if (actor == null) {
        response.headers.append(HttpHeaders.WWWAuthenticate, "Bearer")
        respondErrorJson(HttpStatusCode.Unauthorized, RpcError.UNAUTHENTICATED.code)
        return null
    }
    val permitted = try {
        allowed(actor)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        respondErrorJson(HttpStatusCode.InternalServerError, RpcError.INTERNAL.code)
        return null
    }
    if (!permitted) {
        respondErrorJson(HttpStatusCode.Forbidden, RpcError.FORBIDDEN.code)
        return null
    }
    return actor
}

/** 用固定错误码写 JSON 错误响应；调用方负责先设置 no-store。 */
internal suspend fun ApplicationCall.respondErrorJson(status: HttpStatusCode, code: String) {
    respondText("""{"code":"$code"}""", ContentType.Application.Json, status)
}

/** 把聚合报告编码为稳定的详情 JSON，只保留白名单字段，不包含异常类别或原文。 */
internal fun healthDetailsJson(report: HealthReport): String = buildJsonObject {
    put("status", report.status.wireName())
    put("checks", buildJsonArray {
        for (check in report.checks) {
            add(buildJsonObject {
                put("name", check.name)
                put("status", check.status.wireName())
                put("required", check.required)
                put("probes", buildJsonArray {
                    for (probe in HealthProbe.entries) {
                        if (probe in check.probes) add(JsonPrimitive(probe.name.lowercase()))
                    }
                })
                put("message", check.message)
                put("dependencies", buildJsonArray {
                    for (dependency in check.dependencies) {
                        add(buildJsonObject {
                            put("name", dependency.name)
                            put("status", dependency.status.wireName())
                            put("required", dependency.required)
                            put("message", dependency.message)
                        })
                    }
                })
            })
        }
    })
}.toString()

private const val NO_STORE = "no-store"

private suspend fun ApplicationCall.respondHealthStatus(status: HttpStatusCode, name: String) {
    respondText("""{"status":"$name"}""", ContentType.Application.Json, status)
}

private fun HealthStatus.wireName(): String = when (this) {
    HealthStatus.UP -> "up"
    HealthStatus.DOWN -> "down"
    HealthStatus.DEGRADED -> "degraded"
    HealthStatus.UNKNOWN -> "unknown"
}
