package io.kotandem.contract.mapping

/**
 * Project Name: KoTandem
 * Class Name: Mapping
 * Description: 在映射方法上声明一个目标字段使用不同名的源字段。
 */
@Repeatable
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class Mapping(val source: String, val target: String)
