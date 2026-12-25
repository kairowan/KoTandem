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

/** 收集同构校验错误的可写目标，自动拼接嵌套字段前缀并拒绝空白或控制字符。 */
class ValidationSink internal constructor(
    private val target: MutableList<FieldViolation>,
    private val prefix: String = "",
) {
    /** 记录一个字段违规；[field] 与 [code] 须为稳定非空标识，不携带原始用户输入。 */
    fun violation(field: String, code: String) {
        require(field.isNotBlank() && field.none { it.isWhitespace() || it.isISOControl() }) {
            "Invalid violation field"
        }
        require(code.isNotBlank() && code.none { it.isWhitespace() || it.isISOControl() }) {
            "Invalid violation code"
        }
        val qualified = if (prefix.isEmpty()) field else "$prefix.$field"
        target.add(FieldViolation(qualified, code))
    }

    /** 条件 [condition] 不成立时记录对应字段违规，适合表达跨字段不变量。 */
    fun check(condition: Boolean, field: String, code: String) {
        if (!condition) violation(field, code)
    }

    /** 递归校验嵌套的 [Validatable] 对象，并在结果字段名前追加 [fieldPrefix]。 */
    fun nested(fieldPrefix: String, value: Validatable?) {
        if (value == null) return
        val combined = if (prefix.isEmpty()) fieldPrefix else "$prefix.$fieldPrefix"
        value.validate(ValidationSink(target, combined))
    }
}

/**
 * 契约 DTO 可实现的纯 Kotlin 同构校验接口；同一份跨字段业务规则编译到客户端与服务端，
 * 客户端调用前可零网络即刻预检，服务端入口自动复用同一逻辑兜底，零反射、零双写。
 */
interface Validatable {
    /** 执行纯逻辑校验并将全部违规项写入 [sink]；不得访问网络或泄露输入值。 */
    fun validate(sink: ValidationSink)
}

/** 在本地（如 UI 表单或单测）立即执行同构校验并返回稳定违规列表。 */
fun Validatable.validate(): List<FieldViolation> {
    val violations = mutableListOf<FieldViolation>()
    validate(ValidationSink(violations))
    return violations
}

/** 依次执行声明式 [validator] 与对象自身实现的 [Validatable] 校验，供客户端预检和服务端共用。 */
fun validateRequest(validator: RequestValidator?, input: Any?): List<FieldViolation> {
    val violations = mutableListOf<FieldViolation>()
    if (validator != null) violations.addAll(validator.validate(input))
    if (input is Validatable) input.validate(ValidationSink(violations))
    return violations
}

/** 供生成的无反射校验器调用：若字段值实现 [Validatable]，按字段路径前缀收集跨字段违规。 */
fun collectValidatableViolations(value: Any?, prefix: String, target: MutableList<FieldViolation>) {
    val validatable = value as? Validatable ?: return
    validatable.validate(ValidationSink(target, prefix))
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
