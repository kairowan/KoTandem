package io.kotandem.data.annotation

import kotlin.reflect.KClass

/** 将持久化模型映射到指定的 PostgreSQL 模式和表。 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.SOURCE)
annotation class Entity(val table: String, val schema: String)

/** 指定唯一的非空主键。主键只能用于定位和新增。 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class Id

/** 将构造参数加入可写字段白名单，未标记的普通字段只读。 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class Writable

/** 将构造参数映射到指定列，默认使用属性名的小写下划线形式。 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class ColumnName(val name: String)

/** 为同包实体生成仅实现本接口声明的事务仓储。 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.SOURCE)
annotation class Repository(val entity: KClass<*>)

/** 标记非空 Long 版本号。初值为零，更新和删除须提供读取时的版本。 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class Version

/** 标记非空 Boolean 删除状态，普通查询自动排除已删除的行。 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class SoftDelete

/** 由 PostgreSQL 在新增时写入非空 Long 类型的 Unix 毫秒时间。 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class CreatedAt

/** 由 PostgreSQL 在新增、更新和逻辑删除时写入非空 Long 类型的 Unix 毫秒时间。 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class UpdatedAt
