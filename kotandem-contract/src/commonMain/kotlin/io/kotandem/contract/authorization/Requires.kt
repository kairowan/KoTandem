package io.kotandem.contract.authorization

/** 要求当前身份至少拥有一个列出的角色，空列表不会被生成器接受。 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class RequireRole(vararg val roles: String)

/** 要求当前身份至少拥有一个列出的权限，资源归属仍需由业务层复核。 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class RequirePermission(vararg val permissions: String)
