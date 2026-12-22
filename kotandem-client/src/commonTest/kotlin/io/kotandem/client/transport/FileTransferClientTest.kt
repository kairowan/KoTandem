package io.kotandem.client.transport

import io.kotandem.client.session.ClientSession
import io.kotandem.client.session.SessionCredentials
import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.BusinessFailure
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.context.withTenant
import io.kotandem.file.model.FileChecksum
import io.kotandem.file.model.FileInfo
import io.kotandem.file.model.FileRange
import io.kotandem.file.store.ByteArrayFileSource
import io.kotandem.file.transfer.ResumeState
import io.kotandem.file.transfer.TransferProgress
import io.kotandem.file.transfer.TransferProgressListener
import io.kotandem.rpc.protocol.RpcHeaders
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val JSON_HEADERS = headersOf(HttpHeaders.ContentType, "application/json")

private fun fileInfoJson(info: FileInfo): String = responseJson.encodeToString(FileInfo.serializer(), info)

private fun resumeStateJson(state: ResumeState): String = responseJson.encodeToString(ResumeState.serializer(), state)

/**
 * Project Name: KoTandem
 * Class Name: FileTransferClientTest
 * Description: 用 MockEngine 验证文件客户端的分块上传、范围下载、进度、刷新和稳定错误映射。
 */
class FileTransferClientTest {
    @Test
    fun uploadStreamsWithAuthTenantTracePluginAndProgress() = runTest {
        val payload = "hello file transfer ".repeat(200).encodeToByteArray()
        val checksum = FileChecksum.fnv1a64(payload)
        val info = FileInfo("doc_1", "报告.txt", "text/plain", payload.size.toLong(), checksum, 5L)
        var uploaded: ByteArray? = null
        var requestId: String? = null
        var traceId: String? = null
        val shared = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    assertEquals(HttpMethod.Put, request.method)
                    assertEquals("/files/doc_1", request.url.encodedPath)
                    assertEquals("报告.txt", request.url.parameters["name"])
                    assertEquals("true", request.url.parameters["overwrite"])
                    assertEquals("Bearer token-1", request.headers[HttpHeaders.Authorization])
                    assertEquals("acme", request.headers[RpcHeaders.TENANT_ID])
                    assertEquals("plugin-value", request.headers["X-Test"])
                    assertEquals("fnv1a64:${checksum.value}", request.headers["X-File-Checksum"])
                    assertEquals("text/plain", request.body.contentType?.withoutParameters()?.toString())
                    requestId = request.headers[RpcHeaders.REQUEST_ID]
                    traceId = request.headers[RpcHeaders.TRACE_ID]
                    assertNotNull(requestId)
                    assertNotNull(traceId)
                    assertNotNull(request.headers[RpcHeaders.TRACEPARENT])
                    assertNotNull(request.headers[RpcHeaders.TIMEOUT_MILLIS])
                    uploaded = request.body.toByteArray()
                    respond(fileInfoJson(info), HttpStatusCode.OK, JSON_HEADERS)
                }
            }
        }
        val progress = mutableListOf<TransferProgress>()
        shared.use {
            val plugin = ClientPlugin { request, next ->
                request.header("X-Test", "plugin-value")
                next()
            }
            KoTandemClient.create("https://example.com", shared) {
                token { "token-1" }
                plugin(plugin)
            }.use { client ->
                val result = withTenant("acme") {
                    client.fileTransfer.uploadFile(
                        id = "doc_1",
                        name = "报告.txt",
                        contentType = "text/plain",
                        source = ByteArrayFileSource(payload),
                        overwrite = true,
                        checksum = checksum,
                        onProgress = { item -> progress += item },
                    )
                }
                assertEquals(info, result)
                assertContentEquals(payload, uploaded)
                assertEquals(payload.size.toLong(), progress.last().transferredBytes)
                assertEquals(payload.size.toLong(), progress.last().totalBytes)
                assertTrue(progress.isNotEmpty())
                assertTrue(progress.zipWithNext().all { (first, second) ->
                    second.transferredBytes >= first.transferredBytes
                })
            }
        }
    }

    @Test
    fun downloadRangeAndResumeValidateContentRangeAndProgress() = runTest {
        val payload = ByteArray(64) { (it % 26 + 65).toByte() }
        val info = FileInfo("f1", "data.txt", "text/plain", payload.size.toLong(), FileChecksum.fnv1a64(payload), 0L)
        val seenRanges = mutableListOf<String?>()
        val seenIfRange = mutableListOf<String?>()
        val shared = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    when (request.url.encodedPath) {
                        "/files/f1/info" -> respond(fileInfoJson(info), HttpStatusCode.OK, JSON_HEADERS)
                        "/files/f1" -> {
                            val header = request.headers[HttpHeaders.Range]
                            seenRanges += header
                            seenIfRange += request.headers[HttpHeaders.IfRange]
                            if (header == null) {
                                respond(
                                    payload,
                                    HttpStatusCode.OK,
                                    headersOf(
                                        HttpHeaders.ContentType to listOf("text/plain"),
                                        HttpHeaders.ContentLength to listOf(payload.size.toString()),
                                    ),
                                )
                            } else {
                                val start = header.removePrefix("bytes=").substringBefore('-').toInt()
                                val end = if (header.endsWith("-")) payload.size - 1
                                else header.removePrefix("bytes=").substringAfter('-').toInt()
                                val part = payload.copyOfRange(start, end + 1)
                                respond(
                                    part,
                                    HttpStatusCode.PartialContent,
                                    headersOf(
                                        HttpHeaders.ContentType to listOf("text/plain"),
                                        HttpHeaders.ContentLength to listOf(part.size.toString()),
                                        HttpHeaders.ContentRange to listOf("bytes $start-$end/${payload.size}"),
                                    ),
                                )
                            }
                        }
                        else -> error("Unexpected path ${request.url.encodedPath}")
                    }
                }
            }
        }
        shared.use {
            KoTandemClient.create("https://example.com", shared) { token { "token" } }.use { client ->
                val full = mutableListOf<ByteArray>()
                val fullProgress = mutableListOf<TransferProgress>()
                val fullInfo = client.fileTransfer.downloadFile(
                    "f1",
                    onProgress = TransferProgressListener { fullProgress += it },
                ) { chunk -> full += chunk }
                assertEquals(info, fullInfo)
                assertContentEquals(payload, full.flatMap { it.toList() }.toByteArray())
                assertEquals(payload.size.toLong(), fullProgress.last().transferredBytes)
                assertEquals(payload.size.toLong(), fullProgress.last().totalBytes)

                val resumed = mutableListOf<ByteArray>()
                val resumeProgress = mutableListOf<TransferProgress>()
                client.fileTransfer.downloadFile(
                    "f1",
                    resumeFrom = 10,
                    onProgress = TransferProgressListener { resumeProgress += it },
                ) { chunk -> resumed += chunk }
                assertContentEquals(payload.copyOfRange(10, payload.size), resumed.flatMap { it.toList() }.toByteArray())
                assertEquals((payload.size - 10).toLong(), resumeProgress.last().transferredBytes)
                assertEquals("bytes=10-", seenRanges.last())
                assertTrue(seenIfRange.last()?.contains("fnv1a64-") == true)

                val ranged = mutableListOf<ByteArray>()
                val range = FileRange(5, 9)
                client.fileTransfer.downloadFile("f1", range = range) { chunk -> ranged += chunk }
                assertContentEquals(payload.copyOfRange(5, 10), ranged.flatMap { it.toList() }.toByteArray())
                assertEquals("bytes=5-9", seenRanges.last())

                val done = mutableListOf<ByteArray>()
                val complete = client.fileTransfer.downloadFile("f1", resumeFrom = payload.size.toLong()) {
                    done += it
                }
                assertEquals(info, complete)
                assertTrue(done.isEmpty())
                assertEquals("bytes=5-9", seenRanges.last())
            }
        }
    }

    @Test
    fun unexpectedFullResponseToRangeFailsWithStableClientError() = runTest {
        val payload = "0123456789".encodeToByteArray()
        val info = FileInfo("f1", "data.txt", "text/plain", payload.size.toLong(), null, 0L)
        val shared = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    if (request.url.encodedPath.endsWith("/info")) {
                        respond(fileInfoJson(info), HttpStatusCode.OK, JSON_HEADERS)
                    } else {
                        respond(payload, HttpStatusCode.OK)
                    }
                }
            }
        }
        shared.use {
            KoTandemClient.create("https://example.com", shared) { token { "token" } }.use { client ->
                val failure = assertFailsWith<ClientFailure> {
                    client.fileTransfer.downloadFile("f1", resumeFrom = 2) { }
                }
                assertEquals(ClientError.FILE_TRANSFER, failure.error)
            }
        }
    }

    @Test
    fun sessionRefreshOnceAndStableErrorMapping() = runTest {
        val info = FileInfo("f1", "a.txt", "text/plain", 0L, null, 0L)
        var rotations = 0
        var calls = 0
        val session = ClientSession(SessionCredentials("user", "old", "refresh-1")) {
            rotations++
            SessionCredentials("user", "new", "refresh-2")
        }
        val shared = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    calls++
                    if (request.headers[HttpHeaders.Authorization] == "Bearer old") {
                        respond("""{"code":"unauthenticated"}""", HttpStatusCode.Unauthorized)
                    } else {
                        assertEquals("Bearer new", request.headers[HttpHeaders.Authorization])
                        respond(fileInfoJson(info), HttpStatusCode.OK, JSON_HEADERS)
                    }
                }
            }
        }
        shared.use {
            KoTandemClient("https://example.com", session, httpClient = shared).use { client ->
                assertEquals(info, client.fileTransfer.fileInfo("f1"))
            }
        }
        assertEquals(1, rotations)
        assertEquals(2, calls)

        val errors = listOf(
            HttpStatusCode.Forbidden to RpcError.FORBIDDEN,
            HttpStatusCode.NotFound to RpcError.NOT_FOUND,
            HttpStatusCode.Conflict to RpcError.CONFLICT,
            HttpStatusCode.PayloadTooLarge to RpcError.TOO_LARGE,
            HttpStatusCode.UnsupportedMediaType to RpcError.UNSUPPORTED_MEDIA,
            HttpStatusCode.RequestedRangeNotSatisfiable to RpcError.INVALID_REQUEST,
            HttpStatusCode.InternalServerError to RpcError.INTERNAL,
            HttpStatusCode.ServiceUnavailable to RpcError.UNAVAILABLE,
        )
        var index = 0
        val errorEngine = HttpClient(MockEngine) {
            engine {
                addHandler {
                    val (status, error) = errors[index++]
                    respond("""{"code":"${error.code}"}""", status)
                }
            }
        }
        errorEngine.use {
            KoTandemClient.create("https://example.com", errorEngine) { token { "token" } }.use { client ->
                for ((_, expected) in errors) {
                    val failure = assertFailsWith<RpcFailure> { client.fileTransfer.fileInfo("f1") }
                    assertEquals(expected, failure.error)
                }
            }
        }

        val businessEngine = HttpClient(MockEngine) {
            engine {
                addHandler {
                    respond(
                        """{"code":"quota_exceeded","fields":[{"field":"used","code":"too_many"}]}""",
                        HttpStatusCode.Conflict,
                    )
                }
            }
        }
        businessEngine.use {
            KoTandemClient.create("https://example.com", businessEngine) { token { "token" } }.use { client ->
                val failure = assertFailsWith<BusinessFailure> { client.fileTransfer.fileInfo("f1") }
                assertEquals("quota_exceeded", failure.businessCode)
                assertEquals(409, failure.status)
                assertEquals("used", failure.fields.single().field)
            }
        }
    }

    @Test
    fun resumableUploadUsesContentRangeAndRecoversAfterNetworkFailure() = runTest {
        val payload = ByteArray(10) { it.toByte() }
        val checksum = FileChecksum.fnv1a64(payload)
        val info = FileInfo("r1", "r.bin", "application/octet-stream", 10L, checksum, 9L)
        val chunks = mutableListOf<Pair<String, ByteArray>>()
        var uploaded = 0L
        var failedOnce = false
        var initBody: String? = null
        val shared = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    val path = request.url.encodedPath
                    when {
                        path == "/files/r1/upload" && request.method == HttpMethod.Post -> {
                            assertEquals(
                                "application/json",
                                request.body.contentType?.withoutParameters()?.toString(),
                            )
                            initBody = request.body.toByteArray().decodeToString()
                            uploaded = 0
                            respond(
                                resumeStateJson(
                                    ResumeState("r1", "r.bin", "application/octet-stream", 10, 0, 4, checksum, 1),
                                ),
                                HttpStatusCode.OK,
                                JSON_HEADERS,
                            )
                        }
                        path == "/files/r1/upload" && request.method == HttpMethod.Patch -> {
                            val range = request.headers[HttpHeaders.ContentRange]
                            assertNotNull(range)
                            val body = request.body.toByteArray()
                            chunks += range to body
                            if (!failedOnce && chunks.size == 2) {
                                failedOnce = true
                                throw IOException("simulated connection failure")
                            }
                            val start = range.removePrefix("bytes ").substringBefore('-').toInt()
                            val end = range.substringAfter('-').substringBefore('/').toInt()
                            assertEquals(body.size, end - start + 1)
                            uploaded = end + 1L
                            respond(
                                resumeStateJson(
                                    ResumeState("r1", "r.bin", "application/octet-stream", 10, uploaded, 4),
                                ),
                                HttpStatusCode.OK,
                                JSON_HEADERS,
                            )
                        }
                        path == "/files/r1/upload" && request.method == HttpMethod.Get -> {
                            respond(
                                resumeStateJson(
                                    ResumeState("r1", "r.bin", "application/octet-stream", 10, uploaded, 4),
                                ),
                                HttpStatusCode.OK,
                                JSON_HEADERS,
                            )
                        }
                        path == "/files/r1/upload" && request.method == HttpMethod.Delete -> {
                            respond("", HttpStatusCode.NoContent)
                        }
                        path == "/files/r1/upload/complete" && request.method == HttpMethod.Post -> {
                            respond(fileInfoJson(info), HttpStatusCode.OK, JSON_HEADERS)
                        }
                        else -> error("Unexpected ${request.method} $path")
                    }
                }
            }
        }
        shared.use {
            KoTandemClient.create("https://example.com", shared) { token { "token" } }.use { client ->
                val progress = mutableListOf<TransferProgress>()
                val result = client.fileTransfer.uploadFile(
                    id = "r1",
                    name = "r.bin",
                    contentType = "application/octet-stream",
                    source = ByteArrayFileSource(payload),
                    resume = true,
                    chunkSize = 4,
                    checksum = checksum,
                    onProgress = TransferProgressListener { progress += it },
                )
                assertEquals(info, result)
                val parsed = Json.parseToJsonElement(assertNotNull(initBody)).jsonObject
                assertEquals(10, parsed.getValue("totalSize").jsonPrimitive.int)
                assertEquals(listOf("bytes 0-3/10", "bytes 4-7/10", "bytes 4-7/10", "bytes 8-9/10"), chunks.map { it.first })
                assertContentEquals(payload.copyOfRange(0, 4), chunks[0].second)
                assertContentEquals(payload.copyOfRange(4, 8), chunks[1].second)
                assertContentEquals(payload.copyOfRange(4, 8), chunks[2].second)
                assertContentEquals(payload.copyOfRange(8, 10), chunks[3].second)
                assertEquals(10L, progress.last().transferredBytes)
                assertTrue(progress.zipWithNext().all { (first, second) ->
                    second.transferredBytes >= first.transferredBytes
                })
            }
        }
    }

    @Test
    fun missingUploadSessionReturnsNullAndCancelReturnsFalse() = runTest {
        val shared = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    when (request.method) {
                        HttpMethod.Get -> respond("""{"code":"not_found"}""", HttpStatusCode.NotFound)
                        HttpMethod.Delete -> respond("""{"code":"not_found"}""", HttpStatusCode.NotFound)
                        else -> error("Unexpected method")
                    }
                }
            }
        }
        shared.use {
            KoTandemClient.create("https://example.com", shared) { token { "token" } }.use { client ->
                assertNull(client.fileTransfer.uploadStatus("missing"))
                assertEquals(false, client.fileTransfer.cancelUpload("missing"))
            }
        }
    }

    @Test
    fun deadlineCoversSlowTokenProviderAndExternalCancellationStaysCancellation() = runTest {
        val slowEngine = HttpClient(MockEngine) {
            engine { addHandler { error("Unexpected network request") } }
        }
        slowEngine.use {
            KoTandemClient.create("https://example.com", slowEngine) {
                timeout { request = 150.milliseconds }
                token {
                    withContext(Dispatchers.Default) { delay(10.seconds) }
                    "token"
                }
            }.use { client ->
                val start = TimeSource.Monotonic.markNow()
                val failure = assertFailsWith<ClientFailure> { client.fileTransfer.fileInfo("f1") }
                assertEquals(ClientError.REQUEST_TIMEOUT, failure.error)
                assertTrue(start.elapsedNow() < 3.seconds)
            }
        }
        val started = CompletableDeferred<Unit>()
        val cancelEngine = HttpClient(MockEngine) {
            engine { addHandler { error("Unexpected network request") } }
        }
        cancelEngine.use {
            KoTandemClient.create("https://example.com", cancelEngine) {
                timeout { request = 5.seconds }
                token {
                    started.complete(Unit)
                    awaitCancellation()
                }
            }.use { client ->
                val job = async { client.fileTransfer.fileInfo("f1") }
                started.await()
                job.cancelAndJoin()
                assertFailsWith<CancellationException> { job.await() }
            }
        }
    }
}
