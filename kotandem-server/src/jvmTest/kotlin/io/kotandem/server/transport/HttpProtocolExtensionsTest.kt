package io.kotandem.server.transport

import io.kotandem.client.transport.ClientError
import io.kotandem.client.transport.ClientFailure
import io.kotandem.client.transport.KoTandemClient
import io.kotandem.client.transport.SseOptions
import io.kotandem.contract.codec.RpcMethodPolicy
import io.kotandem.contract.codec.procedure
import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.context.Principal
import io.kotandem.core.context.RequestContext
import io.kotandem.core.context.TenantId
import io.kotandem.core.context.currentRequestContext
import io.kotandem.core.context.withTenant
import io.kotandem.core.logging.EventSink
import io.kotandem.core.logging.RpcCompleted
import io.kotandem.core.logging.RuntimeEvent
import io.kotandem.core.logging.SubscriptionClosed
import io.kotandem.rpc.call.RpcInterceptor
import io.kotandem.rpc.call.RpcResponse
import io.kotandem.rpc.protocol.CborJson
import io.kotandem.rpc.protocol.RpcBatchProtocol
import io.kotandem.rpc.protocol.RpcBatchResponse
import io.kotandem.rpc.protocol.RpcHeaders
import io.kotandem.rpc.protocol.SseCodec
import io.kotandem.sync.subscription.Change
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Project Name: KoTandem
 * Class Name: HttpProtocolExtensionsTest
 * Description: 用真实回环服务验证 gzip/CBOR 协商、SSE 事件流与 RPC 批量的成功和失败边界。
 */
class HttpProtocolExtensionsTest {
    @Test
    fun gzipNegotiationCoversAcceptQZeroRequestDecodeAndErrorBoundaries() = runBlocking {
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            compression = HttpCompression(minimumResponseBytes = 64, maximumResponseBytes = 4_096),
            configure = {
                val echo = procedure<String, String>("v1.test.echo")
                bind(echo) { _, value -> value }
            },
        ) { port ->
            val largeText = "a".repeat(2_000)
            val largeBody = responseJson.encodeToString(String.serializer(), largeText)
            val compressed = bytesRequest(
                port, "/rpc/v1.test.echo", largeBody.encodeToByteArray(),
                mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer good",
                    "Accept-Encoding" to "gzip",
                ),
            )
            assertEquals(200, compressed.statusCode())
            assertEquals("gzip", compressed.headers().firstValue("Content-Encoding").orElse(null))
            assertTrue(compressed.headers().allValues("Vary").any { it.contains("Accept-Encoding") })
            assertEquals(
                compressed.body().size.toLong(),
                compressed.headers().firstValue("Content-Length").get().toLong(),
            )
            assertEquals(largeBody, gunzip(compressed.body()).decodeToString())

            val refused = bytesRequest(
                port, "/rpc/v1.test.echo", largeBody.encodeToByteArray(),
                mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer good",
                    "Accept-Encoding" to "gzip;q=0",
                ),
            )
            assertEquals(200, refused.statusCode())
            assertNull(refused.headers().firstValue("Content-Encoding").orElse(null))
            assertEquals(largeBody, refused.body().toString(StandardCharsets.UTF_8))
            assertTrue(refused.headers().allValues("Vary").any { it.contains("Accept-Encoding") })

            val utf8 = responseJson.encodeToString(String.serializer(), "名字🚀").encodeToByteArray()
            val small = bytesRequest(
                port, "/rpc/v1.test.echo", utf8,
                mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer good",
                    "Accept-Encoding" to "gzip",
                ),
            )
            assertEquals(200, small.statusCode())
            assertEquals("application/json", small.headers().firstValue("Content-Type").get())
            assertEquals(utf8.size, small.headers().firstValue("Content-Length").get().toInt())
            assertTrue(utf8.contentEquals(small.body()))
            assertNull(small.headers().firstValue("Content-Encoding").orElse(null))

            // 22 个码元编码后超过 64 字节，不能按字符数跳过压缩。
            val multibyte = responseJson.encodeToString(String.serializer(), "界".repeat(22))
            val boundary = bytesRequest(
                port, "/rpc/v1.test.echo", multibyte.encodeToByteArray(),
                mapOf("Content-Type" to "application/json", "Authorization" to "Bearer good", "Accept-Encoding" to "gzip"),
            )
            assertEquals("gzip", boundary.headers().firstValue("Content-Encoding").get())
            assertEquals(multibyte, gunzip(boundary.body()).decodeToString())

            val invalid = bytesRequest(
                port, "/rpc/v1.test.echo",
                "not-json".encodeToByteArray(),
                mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer good",
                    "Accept-Encoding" to "gzip",
                ),
            )
            assertEquals(400, invalid.statusCode())
            assertNull(invalid.headers().firstValue("Content-Encoding").orElse(null))
            assertTrue(invalid.body().toString(StandardCharsets.UTF_8).contains("invalid_request"))

            val health = httpRequest(port, "/health", headers = mapOf("Accept-Encoding" to "gzip"))
            assertEquals(200, health.statusCode())
            assertNull(health.headers().firstValue("Content-Encoding").orElse(null))

            val requestGzip = bytesRequest(
                port, "/rpc/v1.test.echo",
                gzip(largeBody.encodeToByteArray()),
                mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer good",
                    "Accept-Encoding" to "gzip",
                    "Content-Encoding" to "gzip",
                ),
            )
            assertEquals(200, requestGzip.statusCode())
            assertEquals("gzip", requestGzip.headers().firstValue("Content-Encoding").orElse(null))
            assertEquals(largeBody, gunzip(requestGzip.body()).decodeToString())

            val malformed = bytesRequest(
                port, "/rpc/v1.test.echo",
                byteArrayOf(1, 2, 3),
                mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer good",
                    "Content-Encoding" to "gzip",
                ),
            )
            assertEquals(400, malformed.statusCode())
            val malformedText = malformed.body().toString(StandardCharsets.UTF_8)
            assertTrue(malformedText.contains("invalid_request"))
            assertFalse(malformedText.contains("gzip", ignoreCase = true))

            val unsupported = bytesRequest(
                port, "/rpc/v1.test.echo",
                largeBody.encodeToByteArray(),
                mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer good",
                    "Content-Encoding" to "br",
                ),
            )
            assertEquals(415, unsupported.statusCode())
            assertTrue(unsupported.body().toString(StandardCharsets.UTF_8).contains("unsupported_media_type"))
        }
    }

    @Test
    fun gzipBombIsRejectedWithoutReflectingPayloadAndCompressionCanBeDisabled() = runBlocking {
        val secret = "s3cr3t-payload-".repeat(400)
        val body = responseJson.encodeToString(String.serializer(), secret)
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            maxRequestBytes = 1_024,
            configure = {
                val echo = procedure<String, String>("v1.test.echo")
                bind(echo) { _, value -> value }
            },
        ) { port ->
            val response = bytesRequest(
                port, "/rpc/v1.test.echo", gzip(body.encodeToByteArray()),
                mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer good",
                    "Content-Encoding" to "gzip",
                ),
            )
            assertEquals(413, response.statusCode())
            val text = response.body().toString(StandardCharsets.UTF_8)
            assertTrue(text.contains("payload_too_large"))
            assertFalse(text.contains("s3cr3t"))
            assertFalse(text.contains("gzip", ignoreCase = true))
        }
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            compression = HttpCompression(enabled = false, minimumResponseBytes = 0),
            configure = {
                val echo = procedure<String, String>("v1.test.echo")
                bind(echo) { _, value -> value }
            },
        ) { port ->
            val large = "b".repeat(2_000)
            val accepted = bytesRequest(
                port, "/rpc/v1.test.echo",
                responseJson.encodeToString(String.serializer(), large).encodeToByteArray(),
                mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer good",
                    "Accept-Encoding" to "gzip",
                ),
            )
            assertEquals(200, accepted.statusCode())
            assertNull(accepted.headers().firstValue("Content-Encoding").orElse(null))
            val refused = bytesRequest(
                port, "/rpc/v1.test.echo",
                gzip(responseJson.encodeToString(String.serializer(), large).encodeToByteArray()),
                mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer good",
                    "Content-Encoding" to "gzip",
                ),
            )
            assertEquals(415, refused.statusCode())
        }
    }

    @Test
    fun cborRequestAndResponseNegotiationKeepsJsonDefault() = runBlocking {
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            configure = {
                val echo = procedure<String, String>("v1.test.echo")
                bind(echo) { _, value -> value }
            },
        ) { port ->
            val payload = JsonPrimitive("héllo")
            val cbor = bytesRequest(
                port, "/rpc/v1.test.echo", CborJson.encode(payload),
                mapOf(
                    "Content-Type" to "application/cbor",
                    "Accept" to "application/cbor",
                    "Authorization" to "Bearer good",
                ),
            )
            assertEquals(200, cbor.statusCode())
            assertEquals(
                "application/cbor",
                cbor.headers().firstValue("Content-Type").orElse("").substringBefore(';').trim(),
            )
            assertEquals(payload, CborJson.decode(cbor.body()))

            val json = bytesRequest(
                port, "/rpc/v1.test.echo",
                responseJson.encodeToString(String.serializer(), "héllo").encodeToByteArray(),
                mapOf(
                    "Content-Type" to "application/json",
                    "Authorization" to "Bearer good",
                ),
            )
            assertEquals(200, json.statusCode())
            assertEquals(
                "application/json",
                json.headers().firstValue("Content-Type").orElse("").substringBefore(';').trim(),
            )
            assertEquals("\"héllo\"", json.body().toString(StandardCharsets.UTF_8))

            val malformed = bytesRequest(
                port, "/rpc/v1.test.echo", byteArrayOf(0xff.toByte()),
                mapOf(
                    "Content-Type" to "application/cbor",
                    "Authorization" to "Bearer good",
                ),
            )
            assertEquals(400, malformed.statusCode())
            assertTrue(malformed.body().toString(StandardCharsets.UTF_8).contains("invalid_request"))
        }
    }

    @Test
    fun batchReplayOfSingleWriteRunsInterceptorWithoutRepeatingHandler() = runBlocking {
        val writes = AtomicInteger()
        val visits = AtomicInteger()
        withTestServer(
            authenticate = { Principal("user") },
            idempotency = testIdempotencyStore(),
            interceptors = listOf(RpcInterceptor { _, next ->
                val result = next()
                RpcResponse((result.body.toInt() + visits.incrementAndGet()).toString())
            }),
            configure = {
                bind(procedure<Int, Int>("v1.test.write", RpcMethodPolicy(idempotent = true))) { _, value ->
                    writes.incrementAndGet()
                    value
                }
            },
        ) { port ->
            val first = postRpc(port, "v1.test.write", "5", idempotencyKey = "key-1")
            assertEquals("6", first.body())
            val replay = batchRequest(
                port,
                """[{"procedure":"v1.test.write","body":5,"id":"retry","idempotencyKey":"key-1"}]""",
                token = "good",
            )
            val item = responseJson.decodeFromString<RpcBatchResponse>(replay.body()).results.single()
            assertTrue(item.replayed)
            assertEquals(7, item.body?.jsonPrimitive?.int)
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun batchKeepsOrderAuthorizationIdempotencyAndItemErrors() = runBlocking {
        val writes = AtomicInteger(0)
        val recorded = CopyOnWriteArrayList<RuntimeEvent>()
        withTestServer(
            authenticate = { token ->
                when (token) {
                    "good" -> Principal("user", roles = setOf("admin"))
                    "other" -> Principal("other")
                    else -> null
                }
            },
            idempotency = testIdempotencyStore(),
            events = EventSink { recorded += it },
            limits = ServerLimits(maxSubscriptions = 4, maxSubscriptionsPerUser = 4, maxBatchItems = 8),
            configure = {
                val echo = procedure<Int, Int>("v1.test.echo")
                bind(echo) { _, value -> value * 2 }
                val write = procedure<Int, Int>("v1.test.write", RpcMethodPolicy(idempotent = true))
                bind(write) { _, value ->
                    writes.incrementAndGet()
                    value + 1
                }
                val admin = procedure<Int, Int>("v1.test.admin", RpcMethodPolicy(roles = setOf("admin")))
                bind(admin) { _, value -> value }
                val open = procedure<Int, Int>("v1.test.open", RpcMethodPolicy(anonymous = true))
                bindPublic(open) { it }
                val fail = procedure<Int, Int>("v1.test.fail")
                bind(fail) { _, _ -> throw RpcFailure(RpcError.CONFLICT) }
            },
        ) { port ->
            val request = """
                [
                  {"procedure":"v1.test.echo","body":2,"id":"a"},
                  {"procedure":"v1.test.fail","body":1,"id":"b"},
                  {"procedure":"v1.test.open","body":5,"id":"c"},
                  {"procedure":"v1.test.admin","body":1,"id":"d"},
                  {"procedure":"v1.test.unknown","body":1,"id":"e"},
                  {"procedure":"v1.test.write","body":3,"id":"f","idempotencyKey":"k1"}
                ]
            """.trimIndent()
            val response = batchRequest(port, request, token = "good", traceId = "batch-trace-1")
            assertEquals(200, response.statusCode())
            assertEquals("batch-trace-1", response.headers().firstValue("X-Trace-Id").orElse(null))
            val parsed = responseJson.decodeFromString<RpcBatchResponse>(response.body())
            assertEquals(listOf("a", "b", "c", "d", "e", "f"), parsed.results.map { it.id })
            assertEquals(200, parsed.results[0].status)
            assertEquals(4, parsed.results[0].body?.jsonPrimitive?.int)
            assertEquals(409, parsed.results[1].status)
            assertEquals("conflict", parsed.results[1].error?.code)
            assertNull(parsed.results[1].body)
            assertEquals(5, parsed.results[2].body?.jsonPrimitive?.int)
            assertEquals(1, parsed.results[3].body?.jsonPrimitive?.int)
            assertEquals(404, parsed.results[4].status)
            assertEquals("not_found", parsed.results[4].error?.code)
            assertEquals(4, parsed.results[5].body?.jsonPrimitive?.int)
            assertFalse(parsed.results[5].replayed)
            assertEquals(1, writes.get())

            val replay = batchRequest(
                port,
                """[{"procedure":"v1.test.write","body":3,"id":"again","idempotencyKey":"k1"}]""",
                token = "good",
            )
            val replayed = responseJson.decodeFromString<RpcBatchResponse>(replay.body()).results.single()
            assertEquals(200, replayed.status)
            assertEquals(4, replayed.body?.jsonPrimitive?.int)
            assertTrue(replayed.replayed)
            assertEquals(1, writes.get())

            val other = batchRequest(
                port,
                """[
                    {"procedure":"v1.test.admin","body":1,"id":"denied"},
                    {"procedure":"v1.test.echo","body":7,"id":"allowed"}
                ]""",
                token = "other",
            )
            val otherResults = responseJson.decodeFromString<RpcBatchResponse>(other.body()).results
            assertEquals(403, otherResults[0].status)
            assertEquals("forbidden", otherResults[0].error?.code)
            assertEquals(14, otherResults[1].body?.jsonPrimitive?.int)

            val anonymous = batchRequest(
                port,
                """[
                    {"procedure":"v1.test.echo","body":1,"id":"needs-auth"},
                    {"procedure":"v1.test.open","body":9,"id":"public"}
                ]""",
                token = null,
            )
            val anonymousResults = responseJson.decodeFromString<RpcBatchResponse>(anonymous.body()).results
            assertEquals(401, anonymousResults[0].status)
            assertEquals("unauthenticated", anonymousResults[0].error?.code)
            assertEquals(9, anonymousResults[1].body?.jsonPrimitive?.int)

            val missingKey = batchRequest(
                port, """[{"procedure":"v1.test.write","body":1,"id":"missing"}]""", token = "good",
            )
            assertEquals(
                "invalid_request",
                responseJson.decodeFromString<RpcBatchResponse>(missingKey.body()).results.single().error?.code,
            )
            val unexpectedKey = batchRequest(
                port,
                """[{"procedure":"v1.test.echo","body":1,"id":"extra","idempotencyKey":"k2"}]""",
                token = "good",
            )
            assertEquals(
                400,
                responseJson.decodeFromString<RpcBatchResponse>(unexpectedKey.body()).results.single().status,
            )

            val malformedItem = batchRequest(
                port,
                """[
                    {"procedure":"v1.test.echo","body":1,"id":"bad","unknown":true},
                    {"procedure":"v1.test.echo","body":2,"id":"ok"}
                ]""",
                token = "good",
            )
            val malformedResults = responseJson.decodeFromString<RpcBatchResponse>(malformedItem.body()).results
            assertEquals(400, malformedResults[0].status)
            assertEquals("bad", malformedResults[0].id)
            assertEquals(4, malformedResults[1].body?.jsonPrimitive?.int)

            val tooMany = batchRequest(
                port,
                (1..9).joinToString(",", "[", "]") { """{"procedure":"v1.test.echo","body":$it}""" },
                token = "good",
            )
            assertEquals(413, tooMany.statusCode())
            assertTrue(tooMany.body().contains("payload_too_large"))

            val notArray = batchRequest(port, "{}", token = "good")
            assertEquals(400, notArray.statusCode())
            assertTrue(notArray.body().contains("invalid_request"))

            val empty = batchRequest(port, "[]", token = "good")
            assertEquals(200, empty.statusCode())
            assertEquals(emptyList(), responseJson.decodeFromString<RpcBatchResponse>(empty.body()).results)

            val completed = recorded.filterIsInstance<RpcCompleted>()
            assertTrue(completed.isNotEmpty())
            assertTrue(completed.any { it.procedure == "v1.test.echo" && it.traceId == "batch-trace-1" })
            val samples = completed.filter { it.traceId == "batch-trace-1" }
            assertTrue(samples.size >= 6)
            assertTrue(samples.mapNotNull { it.requestId }.toSet().size >= 6)
        }
    }

    @Test
    fun batchClientParsesMixedResultsAndStableLimits() = runBlocking {
        val echo = procedure<Int, Int>("v1.test.echo")
        val odd = procedure<Int, Int>("v1.test.odd")
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            limits = ServerLimits(maxSubscriptions = 4, maxSubscriptionsPerUser = 4, maxBatchItems = 8),
            configure = {
                bind(echo) { _, value -> value * 2 }
                bind(odd) { _, value -> if (value % 2 == 0) value else throw RpcFailure(RpcError.CONFLICT) }
            },
        ) { port ->
            KoTandemClient("http://127.0.0.1:$port") { "good" }.use { client ->
                val mixed = client.callBatch(odd, listOf(1, 2, 3))
                assertEquals(listOf(null, 2, null), mixed.map { it.value })
                assertEquals(RpcError.CONFLICT, (mixed[0].failure as RpcFailure).error)
                assertEquals(RpcError.CONFLICT, (mixed[2].failure as RpcFailure).error)
                assertEquals(409, mixed[0].status)
                val success = client.callBatch(echo, listOf(1, 2, 3))
                assertEquals(listOf(2, 4, 6), success.map { it.value })
                assertTrue(success.all { it.failure == null && it.status == 200 })
            }
            KoTandemClient.create("http://127.0.0.1:$port") {
                token { "good" }
                batch(1)
            }.use { small ->
                val failure = assertFailsWith<ClientFailure> {
                    small.callBatch(echo, listOf(1, 2))
                }
                assertEquals(ClientError.BATCH_TOO_LARGE, failure.error)
                assertEquals(10, small.callBatch(echo, listOf(5)).single().value)
            }
        }
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            limits = ServerLimits(maxSubscriptions = 4, maxSubscriptionsPerUser = 4, maxBatchItems = 1),
            configure = { bind(echo) { _, value -> value * 2 } },
        ) { port ->
            KoTandemClient("http://127.0.0.1:$port") { "good" }.use { client ->
                val failure = assertFailsWith<RpcFailure> {
                    client.callBatch(echo, listOf(1, 2))
                }
                assertEquals(RpcError.TOO_LARGE, failure.error)
            }
        }
    }

    @Test
    fun batchClientForwardsIdempotencyKeysAndReadsReplayFlag() = runBlocking {
        val write = procedure<Int, Int>("v1.test.write", RpcMethodPolicy(idempotent = true))
        val writes = AtomicInteger(0)
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            idempotency = testIdempotencyStore(),
            configure = {
                bind(write) { _, value ->
                    writes.incrementAndGet()
                    value + 1
                }
            },
        ) { port ->
            KoTandemClient("http://127.0.0.1:$port") { "good" }.use { client ->
                val first = client.callBatch(write, listOf(2, 3), listOf("batch-key-1", "batch-key-2"))
                assertEquals(listOf(3, 4), first.map { it.value })
                assertTrue(first.none { it.replayed })
                val replay = client.callBatch(write, listOf(2, 3), listOf("batch-key-1", "batch-key-2"))
                assertEquals(listOf(3, 4), replay.map { it.value })
                assertTrue(replay.all { it.replayed })
                assertEquals(2, writes.get())
            }
        }
    }

    @Test
    fun sseEndpointStreamsRetryDeliveriesHeartbeatAndLastEventId() = runBlocking {
        val events = procedure<Int, Int>("v1.test.events")
        val idle = procedure<Int, Int>("v1.test.idle")
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            configure = {
                bindStream(events) { _, input, after ->
                    val next = (after ?: 0L) + 1
                    if (next <= 3) Change(next, input + next.toInt(), snapshot = after == null) else null
                }
                bindStream(idle) { _, _, _ -> null }
            },
        ) { port ->
            val raw = readSse(
                port, "/events/v1.test.events?input=10", token = "good",
            ) { blocks -> blocks.count { it.contains("event: delivery") } >= 3 }
            assertTrue(raw.first().startsWith("retry: "))
            val parsed = parseEvents(raw).filter { it.event == "delivery" }
            assertEquals(listOf("1", "2", "3"), parsed.map { it.id })
            assertEquals(listOf("delivery", "delivery", "delivery"), parsed.map { it.event })
            assertEquals(listOf(11, 12, 13), parsed.map { event ->
                responseJson.decodeFromString<io.kotandem.sync.subscription.Delivery>(event.data!!)
                    .value!!.jsonPrimitive.int
            })

            val resumed = readSse(
                port, "/events/v1.test.events?input=10", token = "good",
                extraHeaders = mapOf("Last-Event-ID" to "2"),
            ) { blocks -> blocks.any { it.contains("event: delivery") } }
            val resumedEvent = parseEvents(resumed).single { it.event == "delivery" }
            assertEquals("3", resumedEvent.id)
            assertEquals(
                13,
                responseJson.decodeFromString<io.kotandem.sync.subscription.Delivery>(resumedEvent.data!!)
                    .value!!.jsonPrimitive.int,
            )

            val heartbeat = readSse(
                port, "/events/v1.test.idle?input=1", token = "good",
            ) { blocks -> blocks.any { it.contains("event: heartbeat") } }
            assertTrue(heartbeat.any { it.contains("event: heartbeat") })

            val unauthenticated = httpRequest(port, "/events/v1.test.events?input=10")
            assertEquals(401, unauthenticated.statusCode())
            assertTrue(unauthenticated.body().contains("unauthenticated"))
            val unknown = httpRequest(
                port, "/events/v1.test.unknown?input=10", headers = mapOf("Authorization" to "Bearer good"),
            )
            assertEquals(404, unknown.statusCode())
            val invalidInput = httpRequest(
                port, "/events/v1.test.events?input=not-json",
                headers = mapOf("Authorization" to "Bearer good"),
            )
            assertEquals(400, invalidInput.statusCode())
            val negativeAfter = httpRequest(
                port, "/events/v1.test.events?input=10&after=-1",
                headers = mapOf("Authorization" to "Bearer good"),
            )
            assertEquals(400, negativeAfter.statusCode())
            val badLastEventId = httpRequest(
                port, "/events/v1.test.events?input=10",
                headers = mapOf("Authorization" to "Bearer good", "Last-Event-ID" to "not-a-number"),
            )
            assertEquals(400, badLastEventId.statusCode())
        }
    }

    @Test
    fun sseClientReadsEventsAndCancellationReleasesSubscriptionAdmission() = runBlocking {
        val method = procedure<Int, Int>("v1.test.events")
        val closed = CompletableDeferred<Unit>()
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            events = EventSink { event -> if (event is SubscriptionClosed) closed.complete(Unit) },
            limits = ServerLimits(maxSubscriptions = 1, maxSubscriptionsPerUser = 1),
            configure = {
                bindStream(method) { _, input, after ->
                    // 无限流保证取消后服务端下一次写入就能发现连接已断开。
                    val next = (after ?: 0L) + 1
                    Change(next, input + (next % 1000).toInt(), snapshot = after == null)
                }
            },
        ) { port ->
            KoTandemClient("http://127.0.0.1:$port") { "good" }.use { client ->
                val values = withTimeout(10_000) {
                    client.observeEvents(method, 10, sseOptions()).take(3).toList()
                }
                assertEquals(listOf(11, 12, 13), values)
                withTimeout(10_000) { closed.await() }
                val first = withTimeout(10_000) {
                    client.observeEvents(method, 20, sseOptions()).first()
                }
                assertEquals(21, first)
            }
        }
    }

    @Test
    fun sseRejectsTenantAccessBeforeOpeningStream() = runBlocking {
        val method = procedure<Int, Int>("v1.test.events")
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            tenantAccess = { _, tenant -> tenant.value == "allowed" },
            configure = {
                bindStream(method) { _, input, after -> Change((after ?: 0L) + 1, input, snapshot = after == null) }
            },
        ) { port ->
            val denied = httpRequest(
                port,
                "/events/v1.test.events?input=1",
                token = "good",
                headers = mapOf(RpcHeaders.TENANT_ID to "denied"),
            )
            assertEquals(403, denied.statusCode())
        }
    }

    @Test
    fun sseInstallsRequestAndTenantContextForSubscriptionReads() = runBlocking {
        val method = procedure<Int, Int>("v1.test.events")
        val captured = CompletableDeferred<RequestContext>()
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            tenantAccess = { _, tenant -> tenant.value == "allowed" },
            configure = {
                bindStream(method) { _, input, after ->
                    if (after == null) captured.complete(currentRequestContext())
                    Change((after ?: 0L) + 1, input, snapshot = after == null)
                }
            },
        ) { port ->
            KoTandemClient("http://127.0.0.1:$port") { "good" }.use { client ->
                val value = withTimeout(10_000) {
                    withTenant(TenantId.parse("allowed")) {
                        client.observeEvents(method, 10, sseOptions()).first()
                    }
                }
                assertEquals(10, value)
            }
        }
        val context = withTimeout(10_000) { captured.await() }
        assertEquals("user", context.principal?.subject)
        assertEquals("allowed", context.tenantId)
        assertEquals(method.name, context.procedure)
        assertTrue(context.requestId.isNotEmpty())
    }

    private fun sseOptions(): SseOptions = SseOptions().apply {
        readTimeout = 5.seconds
        maxReconnects = 2
        initialReconnectDelay = 20.milliseconds
    }

    private suspend fun readSse(
        port: Int,
        path: String,
        token: String?,
        extraHeaders: Map<String, String> = emptyMap(),
        stop: (blocks: List<String>) -> Boolean,
    ): List<String> = coroutineScope {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).GET()
        if (token != null) builder.header("Authorization", "Bearer $token")
        extraHeaders.forEach { (name, value) -> builder.header(name, value) }
        val response = HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
        assertEquals(200, response.statusCode())
        val contentType = response.headers().firstValue("Content-Type").orElse("")
        assertTrue(contentType.startsWith("text/event-stream"), "Unexpected content type: $contentType")
        val reader = response.body().bufferedReader()
        val lines = Channel<String>(Channel.UNLIMITED)
        val job = launch(Dispatchers.IO) {
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    lines.trySend(line)
                }
            } catch (_: Exception) {
                // 关闭读端是测试结束的正常路径。
            } finally {
                lines.trySend("\u0000END")
                lines.close()
            }
        }
        try {
            val collected = mutableListOf<String>()
            val blocks = mutableListOf<String>()
            var current = mutableListOf<String>()
            withTimeout(12_000) {
                while (!stop(blocks)) {
                    val line = lines.receive()
                    if (line == "\u0000END") break
                    collected += line
                    if (line.isEmpty()) {
                        if (current.isNotEmpty()) {
                            blocks += current.joinToString("\n")
                            current = mutableListOf()
                        }
                    } else {
                        current += line
                    }
                }
            }
            collected
        } finally {
            reader.close()
            response.body().close()
            job.cancel()
        }
    }

    private fun parseEvents(lines: List<String>): List<io.kotandem.rpc.protocol.SseEvent> {
        val parser = SseCodec.parser()
        val events = mutableListOf<io.kotandem.rpc.protocol.SseEvent>()
        for (line in lines) parser.feed(line)?.let { events += it }
        return events
    }

    private fun bytesRequest(
        port: Int,
        path: String,
        body: ByteArray?,
        headers: Map<String, String>,
        method: String = "POST",
    ): HttpResponse<ByteArray> {
        val publisher = body?.let(HttpRequest.BodyPublishers::ofByteArray) ?: HttpRequest.BodyPublishers.noBody()
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).method(method, publisher)
        headers.forEach { (name, value) -> builder.header(name, value) }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    private fun batchRequest(
        port: Int,
        body: String,
        token: String?,
        traceId: String? = null,
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port${RpcBatchProtocol.PATH}"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
        if (token != null) builder.header("Authorization", "Bearer $token")
        if (traceId != null) builder.header("X-Trace-Id", traceId)
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun gzip(data: ByteArray): ByteArray = ByteArrayOutputStream().use { out ->
        GZIPOutputStream(out).use { it.write(data) }
        out.toByteArray()
    }

    private fun gunzip(data: ByteArray): ByteArray = GZIPInputStream(ByteArrayInputStream(data)).use { it.readBytes() }

    private companion object {
        val HTTP: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    }
}
