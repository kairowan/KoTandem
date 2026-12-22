package io.kotandem.contract.route

/** 声明接口或方法的 API 版本标签；仅作为契约元数据，不参与路由匹配。 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class ApiVersion(val value: String)

/** 标记仍可调用但已进入废弃周期的 API 方法，可附替代方法名。 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class DeprecatedApi(val since: String, val replacement: String = "")
