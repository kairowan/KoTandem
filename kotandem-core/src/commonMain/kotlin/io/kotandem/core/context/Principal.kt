package io.kotandem.core.context

/**
 * Project Name: KoTandem
 * Class Name: Principal
 * Description: 在一次调用内传递服务端确认的身份，不包含原始凭证。
 */
class Principal(
    val subject: String,
    val sessionId: String? = null,
    roles: Set<String> = emptySet(),
    permissions: Set<String> = emptySet(),
) {
    private val granted = roles.toSet()
    private val allowed = permissions.toSet()

    /** 仅检查当前请求在服务端取得的角色快照。 */
    fun hasRole(role: String): Boolean = role in granted

    /** 仅检查当前请求在服务端取得的权限快照。 */
    fun hasPermission(permission: String): Boolean = permission in allowed

    init {
        require(subject.isNotBlank()) { "Missing subject" }
        require(granted.none(String::isBlank) && allowed.none(String::isBlank)) { "Blank authorization name" }
    }
}
