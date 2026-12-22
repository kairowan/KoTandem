package io.kotandem.core.context

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.jvm.JvmInline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/** 已校验的租户标识：1 至 64 个 ASCII 字母、数字或 `.`、`_`、`-`，首字符为字母或数字，区分大小写。 */
@JvmInline
value class TenantId private constructor(val value: String) {
    companion object {
        /** 校验并创建租户标识；非法输入只报告固定错误，不回显原值。 */
        fun parse(value: String): TenantId {
            require(isValid(value)) { "Invalid tenant ID" }
            return TenantId(value)
        }

        /** 判断外部传入的租户标识是否安全；拒绝空值、超长、控制字符、空白和非 ASCII 字符。 */
        fun isValid(value: String): Boolean {
            if (value.length !in 1..64) return false
            if (!value[0].isTenantLetterOrDigit()) return false
            for (index in 1 until value.length) {
                val symbol = value[index]
                if (!symbol.isTenantLetterOrDigit() && symbol != '.' && symbol != '_' && symbol != '-') return false
            }
            return true
        }
    }
}

private fun Char.isTenantLetterOrDigit(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

/**
 * 在协程上下文中传播当前租户的不可变元素，只保存已校验标识。
 * 与 [RequestContext] 组合时必须通过 [withTenant] 或 [withRequestContext] 安装，保证两个元素的租户一致。
 * 租户上下文不是数据授权的替代：仓储的 SQL、JOIN 条件与唯一约束仍必须显式包含并绑定 tenant_id；
 * 本阶段只提供上下文与缓存键 helper，不修改既有表结构。
 */
class TenantContext(val tenantId: TenantId) : AbstractCoroutineContextElement(Key) {
    /**
     * Project Name: KoTandem
     * Class Name: Key
     * Description: 租户协程上下文的稳定键，每个作用域使用普通元素替换旧值。
     */
    companion object Key : CoroutineContext.Key<TenantContext>
}

/** 读取当前作用域的租户；没有租户时明确失败，避免把共享数据误当默认租户访问。 */
suspend fun currentTenant(): TenantId = tenantContextOrNull()?.tenantId ?: error("No tenant context")

/** 供可选集成与后台任务读取当前租户；没有租户作用域时返回 null。 */
suspend fun currentTenantOrNull(): TenantId? = tenantContextOrNull()?.tenantId

/**
 * 返回当前有效的租户上下文，没有租户时返回 null。
 * 通过 [withRequestContext] 安装的请求上下文会与 [TenantContext] 同步；手工拼装出冲突元素时明确失败。
 */
suspend fun tenantContextOrNull(): TenantContext? {
    val context = currentCoroutineContext()
    val tenant = context[TenantContext]
    val declared = context[RequestContext]?.tenantId
    if (declared == null) return tenant
    if (tenant != null) {
        check(tenant.tenantId.value == declared) { "Conflicting tenant context" }
        return tenant
    }
    return TenantContext(TenantId.parse(declared))
}

/**
 * 在调用作用域内安装已验证租户，退出时恢复外层租户，子协程与挂起调用继续继承。
 * 当前存在 [RequestContext] 时同步换成带同一 tenantId 的副本，避免上下文元素互相矛盾。
 * 这里只切换标识，不校验数据权限；数据层必须在 SQL 与唯一约束中显式按租户过滤，缓存访问使用租户键 helper。
 * 已校验的租户 ID 可用于审计，但缓存键和原始请求文本不得写入日志。
 */
suspend fun <T> withTenant(tenantId: TenantId, block: suspend CoroutineScope.() -> T): T {
    val current = currentCoroutineContext()
    val scopedRequest = current[RequestContext]?.withTenantId(tenantId.value)
    val tenant = TenantContext(tenantId)
    return withContext(if (scopedRequest == null) current + tenant else current + scopedRequest + tenant, block)
}

/** 校验字符串后安装租户作用域，语义与 [withTenant] 的 TenantId 重载一致。 */
suspend fun <T> withTenant(tenantId: String, block: suspend CoroutineScope.() -> T): T =
    withTenant(TenantId.parse(tenantId), block)
