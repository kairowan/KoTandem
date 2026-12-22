package io.kotandem.client.transport

import io.kotandem.contract.error.BusinessFailure
import io.kotandem.contract.error.KoTandemException
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.contract.validation.FieldViolation

private val businessCode = Regex("[a-z][a-z0-9_]{0,63}")

/** 将服务端稳定错误码还原为框架错误或应用业务错误；未知的非法编码保守归为 UNKNOWN。 */
internal fun serverFailure(
    code: String,
    status: Int? = null,
    fields: List<FieldViolation> = emptyList(),
): KoTandemException {
    val known = RpcError.entries.firstOrNull { it.code == code }
    if (known != null) {
        if (status == null || known.status == status) {
            return RpcFailure(known, if (known == RpcError.INVALID_REQUEST) fields else emptyList())
        }
        return RpcFailure(RpcError.UNKNOWN)
    }
    if (businessCode.matches(code)) return BusinessFailure(code, status, fields)
    return RpcFailure(RpcError.UNKNOWN, if (status == 400) fields else emptyList())
}
