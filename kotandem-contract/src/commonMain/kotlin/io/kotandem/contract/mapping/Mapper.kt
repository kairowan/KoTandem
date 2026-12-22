package io.kotandem.contract.mapping

/**
 * Project Name: KoTandem
 * Class Name: Mapper
 * Description: 标记 DTO 映射接口，由构建期生成无反射的映射实现类。
 *
 * 接口方法声明源类型和目标类型。字段默认按同名复制，重命名与忽略必须显式标注。
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.SOURCE)
annotation class Mapper
