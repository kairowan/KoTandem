package io.kotandem.contract.validation

import kotlinx.serialization.Serializable

/** 标识一个字段的公开校验错误，字段名和错误码保持跨端稳定，不携带用户输入。 */
@Serializable
data class FieldViolation(val field: String, val code: String)

/** 对已解析请求执行无反射校验；生成器使用它装配声明式规则。 */
fun interface RequestValidator {
    /** 返回全部违规项，空列表表示通过。不得泄露输入值。 */
    fun validate(input: Any?): List<FieldViolation>
}

/** 声明非空且不仅包含空白字符的字符串字段。 */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class NotBlank

/** 声明字符串或集合的长度边界。 */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class Length(val min: Int = 0, val max: Int = Int.MAX_VALUE)

/** 拒绝包含 ASCII/Unicode 控制字符的字符串字段。 */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class NoControlCharacters

/** 要求字符串等于其去首尾空白后的结果。 */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class Trimmed

/** 对整数声明闭区间范围。 */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class Range(val min: Long = Long.MIN_VALUE, val max: Long = Long.MAX_VALUE)

/** 对集合声明包含元素个数的闭区间范围。 */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class Size(val min: Int = 0, val max: Int = Int.MAX_VALUE)

/** 按明确给出的完整正则表达式校验字符串。 */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.SOURCE)
annotation class Matches(val pattern: String)
