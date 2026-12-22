package io.kotandem.contract.mapping

/**
 * Project Name: KoTandem
 * Class Name: Ignore
 * Description: 在映射方法上显式忽略目标字段，使生成器保留其默认值而不复制同名源字段。
 */
@Repeatable
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class Ignore(val target: String)
