@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package io.kotandem.data.postgres.connection

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toKString
import platform.posix.RTLD_LOCAL
import platform.posix.RTLD_NOW
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.getenv
import kotlin.native.Platform

internal typealias CString = CPointer<ByteVar>
internal typealias Strings = CPointer<CPointerVar<ByteVar>>
internal typealias Receiver = CPointer<CFunction<(COpaquePointer?, COpaquePointer?) -> Unit>>

/**
 * Project Name: KoTandem
 * Class Name: Libpq
 * Description: 按 libpq 5 的 C ABI 绑定所需符号，内存模式不加载 PostgreSQL 客户端库。
 */
internal class Libpq {
    // 进程内共享符号表，连接仅持有自己的 PGconn。所有调用结束前不能卸载动态库。
    private val handle = run {
        val path = getenv("KOTANDEM_LIBPQ")?.toKString()
        require(path == null || path.startsWith('/')) { "KOTANDEM_LIBPQ must be an absolute path" }
        val library = path ?: when (Platform.osFamily) {
            kotlin.native.OsFamily.MACOSX -> "/opt/homebrew/opt/libpq/lib/libpq.5.dylib"
            else -> "libpq.so.5"
        }
        dlopen(library, RTLD_NOW or RTLD_LOCAL) ?: error("Cannot load libpq 5")
    }

    private fun symbol(name: String): COpaquePointer = dlsym(handle, name) ?: error("Missing libpq symbol: $name")

    val connect = symbol("PQconnectdbParams").reinterpret<CFunction<(Strings, Strings, Int) -> COpaquePointer?>>()
    val connectStartParams = symbol("PQconnectStartParams")
        .reinterpret<CFunction<(Strings, Strings, Int) -> COpaquePointer?>>()
    val connectPoll = symbol("PQconnectPoll").reinterpret<CFunction<(COpaquePointer) -> Int>>()
    val finish = symbol("PQfinish").reinterpret<CFunction<(COpaquePointer) -> Unit>>()
    val status = symbol("PQstatus").reinterpret<CFunction<(COpaquePointer) -> Int>>()
    val socket = symbol("PQsocket").reinterpret<CFunction<(COpaquePointer) -> Int>>()
    val consume = symbol("PQconsumeInput").reinterpret<CFunction<(COpaquePointer) -> Int>>()
    val notifies = symbol("PQnotifies").reinterpret<CFunction<(COpaquePointer) -> COpaquePointer?>>()
    val free = symbol("PQfreemem").reinterpret<CFunction<(COpaquePointer) -> Unit>>()
    val transactionStatus = symbol("PQtransactionStatus").reinterpret<CFunction<(COpaquePointer) -> Int>>()
    val setNoticeReceiver = symbol("PQsetNoticeReceiver")
        .reinterpret<CFunction<(COpaquePointer, Receiver, COpaquePointer?) -> Receiver?>>()
    val exec = symbol("PQexecParams").reinterpret<CFunction<(
        COpaquePointer, CString, Int, COpaquePointer?, Strings?, COpaquePointer?, COpaquePointer?, Int,
    ) -> COpaquePointer?>>()
    val execPrepared = symbol("PQexecPrepared").reinterpret<CFunction<(
        COpaquePointer, CString, Int, Strings?, COpaquePointer?, COpaquePointer?, Int,
    ) -> COpaquePointer?>>()
    val sendPrepare = symbol("PQsendPrepare").reinterpret<CFunction<(
        COpaquePointer, CString, CString, Int, COpaquePointer?,
    ) -> Int>>()
    val sendQueryPrepared = symbol("PQsendQueryPrepared").reinterpret<CFunction<(
        COpaquePointer, CString, Int, Strings?, COpaquePointer?, COpaquePointer?, Int,
    ) -> Int>>()
    val setNonBlocking = symbol("PQsetnonblocking").reinterpret<CFunction<(COpaquePointer, Int) -> Int>>()
    val sendQueryParams = symbol("PQsendQueryParams").reinterpret<CFunction<(
        COpaquePointer, CString, Int, COpaquePointer?, Strings?, COpaquePointer?, COpaquePointer?, Int,
    ) -> Int>>()
    val flush = symbol("PQflush").reinterpret<CFunction<(COpaquePointer) -> Int>>()
    val busy = symbol("PQisBusy").reinterpret<CFunction<(COpaquePointer) -> Int>>()
    val getResult = symbol("PQgetResult").reinterpret<CFunction<(COpaquePointer) -> COpaquePointer?>>()
    val setSingleRowMode = symbol("PQsetSingleRowMode").reinterpret<CFunction<(COpaquePointer) -> Int>>()
    val putCopyData = symbol("PQputCopyData").reinterpret<CFunction<(COpaquePointer, CString, Int) -> Int>>()
    val putCopyEnd = symbol("PQputCopyEnd").reinterpret<CFunction<(COpaquePointer, CString?) -> Int>>()
    val getCopyData = symbol("PQgetCopyData")
        .reinterpret<CFunction<(COpaquePointer, CPointer<CPointerVar<ByteVar>>?, Int) -> Int>>()
    val getCancel = symbol("PQgetCancel").reinterpret<CFunction<(COpaquePointer) -> COpaquePointer?>>()
    val freeCancel = symbol("PQfreeCancel").reinterpret<CFunction<(COpaquePointer) -> Unit>>()
    val cancel = symbol("PQcancel").reinterpret<CFunction<(COpaquePointer, CString, Int) -> Int>>()
    val clear = symbol("PQclear").reinterpret<CFunction<(COpaquePointer) -> Unit>>()
    val resultStatus = symbol("PQresultStatus").reinterpret<CFunction<(COpaquePointer) -> Int>>()
    val resultErrorField = symbol("PQresultErrorField").reinterpret<CFunction<(COpaquePointer, Int) -> CString?>>()
    val command = symbol("PQcmdStatus").reinterpret<CFunction<(COpaquePointer) -> CString?>>()
    val rowCount = symbol("PQntuples").reinterpret<CFunction<(COpaquePointer) -> Int>>()
    val columnName = symbol("PQfname").reinterpret<CFunction<(COpaquePointer, Int) -> CString?>>()
    val columnCount = symbol("PQnfields").reinterpret<CFunction<(COpaquePointer) -> Int>>()
    val isNull = symbol("PQgetisnull").reinterpret<CFunction<(COpaquePointer, Int, Int) -> Int>>()
    val value = symbol("PQgetvalue").reinterpret<CFunction<(COpaquePointer, Int, Int) -> CString?>>()
}
