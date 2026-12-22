package io.kotandem.client.transport

import io.kotandem.contract.codec.procedure
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.HttpHeaders
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dispatcher
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.time.TimeSource

/** 仅在回环端口运行，参数依次是每组请求数、并发订阅数和保持秒数。 */
fun main(args: Array<String>): Unit = runBlocking {
    val requests = args.getOrNull(0)?.toInt() ?: 500
    val streams = args.getOrNull(1)?.toInt() ?: 64
    val seconds = args.getOrNull(2)?.toInt() ?: 30
    require(args.size <= 3 && requests >= 10 && streams > 0 && seconds >= 3)
    val sockets = AtomicInteger()
    val ports = List(2) { ConcurrentHashMap.newKeySet<Int>() }
    val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
        install(WebSockets)
        routing {
            post("/rpc/v1.bench.echo") {
                val input = call.receiveText()
                if (input == "0") call.response.headers.append(HttpHeaders.Connection, "close")
                ports[input.toInt()].add(call.request.local.remotePort)
                call.respondText(input)
            }
            webSocket("/sync/v1.bench.updates") {
                sockets.incrementAndGet()
                try {
                    incoming.receive()
                    var revision = 0
                    while (true) {
                        send("""{"revision":$revision,"snapshot":${revision == 0},"value":$revision}""")
                        val ack = incoming.receive() as Frame.Text
                        check(ack.readText() == """{"revision":$revision}""")
                        revision++
                        delay(1_000)
                    }
                } finally {
                    sockets.decrementAndGet()
                }
            }
        }
    }
    try {
        server.startSuspend()
        val port = server.engine.resolvedConnectors().single().port
        KoTandemClient("http://127.0.0.1:$port") { "loopback" }.use { client ->
            val rpc = procedure<Int, Int>("v1.bench.echo")
            repeat(200) { check(client.call(rpc, it % 2) == it % 2) }
            ports.forEach { it.clear() }
            // 两组交替测量，减少编译预热和机器负载变化对先后顺序的影响。
            val samples = List(2) { LongArray(requests) }
            val rounds = minOf(10, requests / 10)
            repeat(rounds) { round ->
                for (reuse in 0..1) {
                    val range = round * requests / rounds until (round + 1) * requests / rounds
                    for (index in range) {
                        val before = TimeSource.Monotonic.markNow()
                        check(client.call(rpc, reuse) == reuse)
                        samples[reuse][index] = before.elapsedNow().inWholeNanoseconds
                    }
                }
            }
            for (reuse in 0..1) {
                val nanos = samples[reuse].sortedArray()
                val rate = requests * 1_000_000_000L / nanos.sum()
                fun percentile(p: Int) = nanos[ceil(requests * p / 100.0).toInt() - 1] / 1_000
                val count = ports[reuse].size
                println("http reuse=$reuse requests=$requests ports=$count rps=$rate " +
                    "p50_us=${percentile(50)} p95_us=${percentile(95)} p99_us=${percentile(99)}")
                check(if (reuse == 1) count < requests else count == requests)
            }
            check(client.metrics.value.completed == 200L + requests * 2 && client.metrics.value.failed == 0L)
            if (streams < 64) runSubscriptions(client, streams, seconds)
        }
        // 长连接占用 OkHttp 调度名额。仅在大并发压测中按订阅量分配，避免抬高移动端默认开销。
        if (streams >= 64) {
            HttpClient(OkHttp) {
                engine {
                    config {
                        retryOnConnectionFailure(false)
                        dispatcher(Dispatcher().apply { maxRequests = streams + 8 })
                    }
                }
            }.use { shared ->
                KoTandemClient("http://127.0.0.1:$port", shared) { "loopback" }.use { client ->
                    runSubscriptions(client, streams, seconds)
                }
            }
        }
        withTimeout(15_000) { while (sockets.get() != 0) delay(50) }
        memory("ws server_remaining=0")
    } finally {
        server.stopSuspend(0, 2_000)
    }
}

private suspend fun runSubscriptions(client: KoTandemClient, streams: Int, seconds: Int) = coroutineScope {
    val updates = procedure<Int, Int>("v1.bench.updates")
    // 所有收集者在 runBlocking 的单线程事件循环更新计数。
    val received = IntArray(streams)
    memory("ws before_start")
    val start = TimeSource.Monotonic.markNow()
    val jobs = List(streams) { index ->
        launch {
            client.observe(updates, index).collect { value ->
                check(value == received[index])
                received[index]++
            }
        }
    }
    withTimeout(60_000) { client.connectionState.first { it.connected == streams } }
    println("ws streams=$streams ready_ms=${start.elapsedNow().inWholeMilliseconds}")
    check(client.call(procedure<Int, Int>("v1.bench.echo"), 1) == 1)
    var elapsed = 0
    var previous = received.copyOf()
    while (elapsed < seconds) {
        val step = minOf(30, seconds - elapsed)
        delay(step * 1_000L)
        elapsed += step
        val status = client.connectionState.value
        check(status.connected == streams && status.reconnects == 0L)
        if (step >= 3) check(received.indices.all { received[it] > previous[it] })
        previous = received.copyOf()
        memory("ws seconds=$elapsed messages=${received.sumOf { it.toLong() }} reconnects=${status.reconnects}")
    }
    jobs.forEach { it.cancel() }
    withTimeout(15_000) { jobs.joinAll() }
    check(client.connectionState.value == SubscriptionStatus())
    memory("ws remaining=0")
}

private fun memory(label: String) {
    System.gc()
    val runtime = Runtime.getRuntime()
    println("$label heap_bytes=${runtime.totalMemory() - runtime.freeMemory()}")
}
