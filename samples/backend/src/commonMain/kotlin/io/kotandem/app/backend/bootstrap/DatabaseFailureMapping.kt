package io.kotandem.app.backend.bootstrap

import io.kotandem.contract.error.RpcError
import io.kotandem.data.error.CommitResultUnknown
import io.kotandem.data.error.ConnectionAcquireTimeout
import io.kotandem.data.error.ConstraintKind
import io.kotandem.data.error.ConstraintViolation
import io.kotandem.data.error.DatabaseException
import io.kotandem.data.error.DatabaseUnavailable
import io.kotandem.data.error.DeadlockDetected
import io.kotandem.data.error.SerializationFailure
import io.kotandem.data.error.TransactionTimeout

/** 只把已分类的数据故障映射为稳定 RPC 错误，未知异常继续由入口返回通用内部错误。 */
internal fun mapDatabaseFailure(error: Throwable): RpcError? = when (error) {
    is ConnectionAcquireTimeout, is DatabaseUnavailable -> RpcError.UNAVAILABLE
    is TransactionTimeout -> RpcError.DEADLINE_EXCEEDED
    is CommitResultUnknown -> RpcError.OUTCOME_UNKNOWN
    is ConstraintViolation -> when (error.kind) {
        ConstraintKind.UNIQUE, ConstraintKind.FOREIGN_KEY -> RpcError.CONFLICT
        ConstraintKind.NOT_NULL, ConstraintKind.CHECK, ConstraintKind.OTHER -> RpcError.INVALID_REQUEST
    }
    is SerializationFailure, is DeadlockDetected -> RpcError.CONFLICT
    is DatabaseException -> RpcError.UNAVAILABLE
    else -> null
}
