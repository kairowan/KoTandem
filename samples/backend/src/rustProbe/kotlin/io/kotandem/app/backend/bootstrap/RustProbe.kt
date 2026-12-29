@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.kotandem.app.backend.bootstrap

import io.kotandem.app.backend.bootstrap.rust.kt_bind
import io.kotandem.app.backend.bootstrap.rust.kt_post
import io.kotandem.app.backend.bootstrap.rust.kt_profile
import io.kotandem.app.backend.bootstrap.rust.kt_readable
import io.kotandem.app.backend.bootstrap.rust.kt_reply
import io.kotandem.app.backend.bootstrap.rust.kt_run
import io.kotandem.app.backend.persistence.GeneratedUserRecords
import io.kotandem.app.backend.repository.PostgresUsers
import io.kotandem.app.backend.routing.bindUserApi
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.context.Principal
import io.kotandem.data.error.DatabaseUnavailable
import io.kotandem.data.postgres.connection.PostgresReadWaiter
import io.kotandem.data.postgres.connection.postgres
import io.kotandem.feature.user.contract.api.getUserMethod
import io.kotandem.feature.user.contract.dto.UserDto
import io.kotandem.feature.user.contract.request.GetUser
import io.kotandem.feature.user.service.repository.InMemoryUsers
import io.kotandem.feature.user.service.usecase.UserService
import io.kotandem.rpc.call.RpcRouter
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.native.concurrent.ThreadLocal
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.newFixedThreadPoolContext
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@ThreadLocal
private var owner: ReadLoop? = null

private fun resumeTask(pointer: COpaquePointer?, status: Int) {
    val reference = checkNotNull(pointer).asStableRef<(Int) -> Unit>()
    val task = reference.get()
    reference.dispose()
    task(status)
}

/** 每个调度器绑定一个 Tokio 循环。仅外部完成事件需要回送，连接与读等待始终归属同一线程。 */
private class ReadLoop(val index: Int) : CoroutineDispatcher(), PostgresReadWaiter {
    override fun isDispatchNeeded(context: CoroutineContext): Boolean = owner !== this

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        kt_post(index, StableRef.create<(Int) -> Unit> { block.run() }.asCPointer())
    }

    override suspend fun awaitReadable(fd: Int) {
        check(owner === this)
        // Rust 在 10 ms 内结束单轮等待，再由驱动复核取消和 libpq 输入状态。
        val status = suspendCoroutine<Int> { continuation ->
            val task = StableRef.create<(Int) -> Unit> { continuation.resume(it) }
            kt_readable(fd, task.asCPointer(), staticCFunction(::resumeTask))
        }
        if (status < 0) throw DatabaseUnavailable()
    }
}

private inline fun ByteArray.borrow(block: (CPointer<ByteVar>?) -> Unit) {
    if (isEmpty()) block(null) else usePinned { block(it.addressOf(0)) }
}

private fun UserDto.reply(handle: COpaquePointer) {
    val key = id.encodeToByteArray()
    val name = username.encodeToByteArray()
    val image = avatar?.encodeToByteArray()
    key.borrow { k ->
        name.borrow { n ->
            if (image == null) kt_profile(handle, k, key.size, n, name.size, null, -1)
            else image.borrow { kt_profile(handle, k, key.size, n, name.size, it, image.size) }
        }
    }
}

/** 只支持压测的固定身份只读接口。两种编解码共用契约校验、业务授权与生成仓储。 */
private class ReadWorker(val loop: ReadLoop, connection: String?, mode: String) {
    private val scope = CoroutineScope(SupervisorJob() + loop)
    private val active = mutableMapOf<COpaquePointer, Job>()
    private val database = connection?.let {
        postgres(it, capacity = 1, reusePrimaryKeyReads = true,
            workerDispatcher = if (mode == "rust-io" || mode == "rust-rpc") loop else Dispatchers.IO)
    }
    private val users = database?.let { PostgresUsers(it, GeneratedUserRecords(it)) }
        ?: InMemoryUsers(listOf(UserDto("10001", "Ada")))
    private val principal = Principal("10001", roles = setOf("admin"))
    private val service = UserService(principal.subject, users)
    private val router = RpcRouter { bindUserApi { actor -> UserService(actor.subject, users) } }
    private val typed = mode == "rust-io" || mode == "rust-codec"

    fun run() {
        owner = loop
        val reference = StableRef.create(this)
        try {
            check(kt_run(loop.index, if (typed) 1 else 0, reference.asCPointer(),
                staticCFunction(::request), staticCFunction(::resumeTask)) == 0)
        } finally {
            scope.cancel()
            reference.dispose()
            owner = null
        }
    }

    fun start(handle: COpaquePointer, bytes: CPointer<ByteVar>?, length: Int) {
        if (length == -2) {
            active[handle]?.cancel()
            return
        }
        // 在回调返回前取得输入副本，挂起时仅持有一次性响应句柄。-1 为引擎排空后的关闭命令。
        val input = if (length < 0) null else checkNotNull(bytes).readBytes(length)
        val job = scope.launch {
            try {
                if (input == null) {
                    database?.close()
                    kt_reply(handle, 204, null, 0)
                    return@launch
                }
                val text = input.decodeToString(throwOnInvalidSequence = true)
                if (typed) {
                    val violations = getUserMethod.policy.validator?.validate(GetUser(text))
                    if (!violations.isNullOrEmpty()) throw RpcFailure(RpcError.INVALID_REQUEST)
                    service.getUser(text).reply(handle)
                } else {
                    val result = router.dispatch(getUserMethod.name, principal, text)
                    val output = result.encodeToByteArray()
                    output.borrow { kt_reply(handle, 200, it, output.size) }
                }
            } catch (cancelled: CancellationException) {
                kt_reply(handle, 503, null, 0)
                throw cancelled
            } catch (failure: RpcFailure) {
                kt_reply(handle, failure.error.status, null, 0)
            } catch (invalid: kotlin.text.CharacterCodingException) {
                kt_reply(handle, 400, null, 0)
            } catch (failure: Exception) {
                kt_reply(handle, 500, null, 0)
            } finally {
                active.remove(handle)
            }
        }
        // 单线程回调与恢复串行执行。同步完成的调用无需登记取消句柄。
        if (!job.isCompleted) active[handle] = job
    }
}

private fun request(state: COpaquePointer?, reply: COpaquePointer?, input: CPointer<ByteVar>?, length: Int) {
    checkNotNull(state).asStableRef<ReadWorker>().get().start(checkNotNull(reply), input, length)
}

/** 只在独立诊断构建中启用。父进程通过标准输入传递一次性令牌和隔离库配置。 */
@OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
fun rustProbeMain() {
    val config = Json.parseToJsonElement(readln()).jsonObject
    val mode = config.getValue("mode").jsonPrimitive.content
    require(mode in setOf("rust-router", "rust-codec", "rust-io", "rust-rpc"))
    val token = config.getValue("token").jsonPrimitive.content.encodeToByteArray()
    require(token.isNotEmpty())
    token.borrow { check(kt_bind(it, token.size) == 0) }
    val connection = config.getValue("postgres").jsonPrimitive.contentOrNull
    newFixedThreadPoolContext(4, "rust-read").use { workers ->
        runBlocking {
            repeat(4) { index -> launch(workers) { ReadWorker(ReadLoop(index), connection, mode).run() } }
        }
    }
}
