package io.kotandem.contract.error

import io.kotandem.contract.validation.FieldViolation

/** 声明接口或方法可能返回的稳定业务错误码，供契约清单、兼容性检查与多端 SDK 生成强类型错误常量。 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
annotation class ErrorCodes(vararg val codes: String)

/** 应用声明的稳定业务错误；默认 HTTP 400，可按需要覆盖为 4xx/5xx。 */
interface BusinessError {
    /** 跨端稳定的业务错误码，而不是展示文案。 */
    val code: String

    /** 对外返回的 HTTP 状态码。 */
    val status: Int get() = 400
}

/** 在服务端抛出业务错误；其 code、状态和字段违规会原样进入公开错误体。 */
class BusinessException(
    val businessError: BusinessError,
    val fields: List<FieldViolation> = emptyList(),
) : KoTandemException(businessError.code) {
    init {
        require(businessError.code.matches(businessCodePattern)) { "Invalid business error code" }
        require(businessError.status in 400..599) { "Invalid business error status" }
    }
}

/** 客户端收到的非框架业务错误；[code] 保留服务端声明的稳定错误码。 */
class BusinessFailure(
    val businessCode: String,
    val status: Int? = null,
    val fields: List<FieldViolation> = emptyList(),
) : KoTandemException(businessCode) {
    init {
        require(businessCode.matches(businessCodePattern)) { "Invalid business error code" }
        require(status == null || status in 400..599) { "Invalid business error status" }
    }
}

/** 启动时登记应用业务错误，拒绝重复编码、框架编码冲突和非法状态。 */
class BusinessErrorRegistry(errors: Iterable<BusinessError>) {
    private val entries = errors.toList()
    private val indexed = LinkedHashMap<String, BusinessError>()

    init {
        for (error in entries) {
            require(error.code.matches(businessCodePattern)) { "Invalid business error code" }
            require(error.status in 400..599) { "Invalid business error status" }
            require(RpcError.entries.none { it.code == error.code }) { "Business error conflicts with framework code" }
            require(indexed.put(error.code, error) == null) { "Duplicate business error code" }
        }
    }

    /** 返回注册的错误；未登记时返回 null。 */
    fun errorFor(code: String): BusinessError? = indexed[code]

    /** 返回按登记顺序排列的全部错误编码。 */
    fun codes(): List<String> = indexed.keys.toList()
}

private val businessCodePattern = Regex("[a-z][a-z0-9_]{0,63}")
