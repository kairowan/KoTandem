@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, io.ktor.utils.io.InternalAPI::class)

package io.kotandem.server.transport

import io.ktor.events.Events
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.cio.CIOHeaders
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationEnvironment
import io.ktor.server.engine.ApplicationEngineFactory
import io.ktor.server.engine.BaseApplicationEngine
import io.ktor.server.engine.withPort
import io.ktor.util.pipeline.execute
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import platform.posix.fputs
import platform.posix.stderr

/** 按启动配置创建独立的套接字引擎，回环探针单独限制路由。 */
internal class SocketEngineFactory(
    private val open: (String, Int) -> List<SocketDriver>,
    private val probe: Boolean = false,
    private val lifecycle: Job? = null,
) : ApplicationEngineFactory<SocketEngine, BaseApplicationEngine.Configuration> {
    override fun configuration(configure: BaseApplicationEngine.Configuration.() -> Unit) =
        BaseApplicationEngine.Configuration().apply(configure)

    override fun create(
        environment: ApplicationEnvironment,
        monitor: Events,
        developmentMode: Boolean,
        configuration: BaseApplicationEngine.Configuration,
        applicationProvider: () -> Application,
    ) = SocketEngine(environment, monitor, developmentMode, configuration, applicationProvider, open, probe, lifecycle)
}

/** 在单独的网络线程上执行 Ktor 引擎管线，将应用调用交给正式路由。 */
internal class SocketEngine(
    environment: ApplicationEnvironment,
    monitor: Events,
    developmentMode: Boolean,
    configuration: Configuration,
    private val application: () -> Application,
    private val open: (String, Int) -> List<SocketDriver>,
    private val probe: Boolean,
    lifecycle: Job?,
) : BaseApplicationEngine(environment, monitor, developmentMode) {
    private val connector = configuration.connectors.single()
    private val loops = CompletableDeferred<List<SocketLoop>>()
    private val worker = CoroutineScope(Dispatchers.IO).async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
        try {
            val drivers = open(connector.host, connector.port)
            try {
                val all = drivers.map { it.createLoop() }
                loops.complete(all)
                coroutineScope {
                    val ports = all.map { CompletableDeferred<Int>() }
                    val jobs = all.mapIndexed { index, loop ->
                        async {
                            try {
                                serve(loop, ports[index])
                            } finally {
                                all.forEach { it.stop() }
                            }
                        }
                    }
                    val port = ports.awaitAll().distinct().single()
                    if (probe) fputs("KOTANDEM_EVENT_LOOP ready\n", stderr)
                    resolvedConnectorsDeferred.complete(listOf(connector.withPort(port)))
                    jobs.awaitAll()
                }
            } finally {
                drivers.forEach { it.release() }
            }
        } catch (cause: Throwable) {
            loops.completeExceptionally(cause)
            if (!resolvedConnectorsDeferred.completeExceptionally(cause)) {
                // 发布就绪后监听失败时唤醒正式服务，交给入口释放订阅、连接池与监控。
                lifecycle?.cancel("HTTP listener stopped", cause)
            }
            throw cause
        }
    }

    private fun serve(loop: SocketLoop, ready: CompletableDeferred<Int>) {
        var boundPort = 0
        loop.run({ port ->
            boundPort = port
            ready.complete(port)
        }) { request ->
            try {
                val uri = request.uri.toString()
                val path = uri.substringBefore('?')
                val upgrade = request.headers[HttpHeaders.Upgrade]
                val sync = path.startsWith("/sync/")
                val stream = path.startsWith("/events/")
                val rpc = path.startsWith("/rpc/")
                val file = !probe && path.startsWith("/files/")
                val http11 = request.version.contentEquals("HTTP/1.1")
                val expect = request.headers[HttpHeaders.Expect]
                if (expect != null) {
                    val value = CIOHeaders(request.headers).getAll(HttpHeaders.Expect)?.singleOrNull()
                    val acceptsBody = (rpc && request.method == HttpMethod.Post) ||
                        (file && request.method in listOf(HttpMethod.Put, HttpMethod.Post, HttpMethod.Patch))
                    if (!acceptsBody || !http11 || upgrade != null ||
                        !value.equals("100-continue", ignoreCase = true)
                    ) {
                        output.writeStringUtf8("HTTP/1.1 417 Expectation Failed\r\nContent-Length: 0\r\n\r\n")
                        return@run
                    }
                    output.writeStringUtf8("HTTP/1.1 100 Continue\r\n\r\n")
                    output.flush()
                }
                val validUpgrade = sync && http11 && request.method == HttpMethod.Get && upgraded != null &&
                    upgrade?.toString().equals("websocket", ignoreCase = true)
                if (((sync || upgrade != null || upgraded != null) && !validUpgrade) ||
                    (stream && !http11) ||
                    (probe && !(rpc || stream || sync || path == "/ready" || path == "/health" || path.startsWith("/health/")))
                ) {
                    output.writeStringUtf8("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n")
                } else {
                    pipeline.execute(NativeCall(application(), request, uri, this, boundPort, loop))
                }
            } finally {
                request.release()
            }
        }
    }

    override fun start(wait: Boolean): SocketEngine {
        worker.start()
        runBlocking {
            resolvedConnectors()
            if (wait) worker.await()
        }
        return this
    }

    override fun stop(gracePeriodMillis: Long, timeoutMillis: Long) {
        if (!worker.isActive && !worker.isCompleted) return
        runBlocking {
            loops.await().forEach { it.stop(minOf(gracePeriodMillis, timeoutMillis).coerceAtLeast(0)) }
            worker.await()
        }
    }
}
