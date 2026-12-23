package io.kotandem.server.transport

import io.kotandem.contract.codec.responseJson
import io.kotandem.contract.error.ErrorBody
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.context.Principal
import io.kotandem.core.context.currentTenantOrNull
import io.kotandem.core.logging.EventSink
import io.kotandem.core.logging.RpcCompleted
import io.kotandem.file.model.FileChecksum
import io.kotandem.file.model.FileInfo
import io.kotandem.file.model.FileRange
import io.kotandem.file.store.ByteArrayFileSource
import io.kotandem.file.store.FileSource
import io.kotandem.file.store.FileStorage
import io.kotandem.file.store.FileWriteRequest
import io.kotandem.file.store.InMemoryFileStorage
import io.kotandem.file.transfer.FilePolicy
import io.kotandem.file.transfer.ResumeState
import io.kotandem.rpc.protocol.RpcHeaders
import java.io.ByteArrayInputStream
import java.io.RandomAccessFile
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private fun fileRequest(
    port: Int,
    path: String,
    method: String,
    token: String? = "good",
    headers: Map<String, String> = emptyMap(),
    body: ByteArray? = null,
): HttpResponse<ByteArray> {
    val publisher = body?.let(HttpRequest.BodyPublishers::ofByteArray) ?: HttpRequest.BodyPublishers.noBody()
    val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).method(method, publisher)
    if (token != null) builder.header("Authorization", "Bearer $token")
    headers.forEach { (name, value) -> builder.header(name, value) }
    return HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
}

private fun HttpResponse<*>.header(name: String): String? = headers().firstValue(name).orElse(null)

private fun HttpResponse<*>.errorCode(): String =
    responseJson.decodeFromString(ErrorBody.serializer(), bodyText()).code

private fun HttpResponse<*>.bodyText(): String = when (val body = body()) {
    is ByteArray -> body.decodeToString()
    is String -> body
    else -> error("Unsupported test response body")
}

private fun uploadPath(id: String, name: String, overwrite: Boolean = false): String =
    "/files/$id?name=${URLEncoder.encode(name, StandardCharsets.UTF_8)}&overwrite=$overwrite"

/** 记录关闭状态的测试文件源。 */
private class TrackingSource(
    private val delegate: FileSource,
    private val delayMillis: Long = 0,
) : FileSource {
    val closed = AtomicBoolean(false)
    private var reads = 0
    override val size: Long? get() = delegate.size

    override suspend fun read(offset: Long, limit: Int): ByteArray? {
        if (reads++ > 0 && delayMillis > 0) delay(delayMillis)
        return delegate.read(offset, limit)
    }

    override suspend fun close() {
        closed.set(true)
        delegate.close()
    }
}

/** 记录打开源与上传源的测试存储装饰器。 */
private class TrackingStorage(
    private val delegate: FileStorage,
    private val openDelayMillis: Long = 0,
) : FileStorage {
    val opened = CopyOnWriteArrayList<TrackingSource>()
    val uploads = CopyOnWriteArrayList<FileSource>()

    override suspend fun save(request: FileWriteRequest, source: FileSource): FileInfo {
        uploads += source
        return delegate.save(request, source)
    }

    override suspend fun open(id: String, range: FileRange?): FileSource? =
        delegate.open(id, range)?.let { TrackingSource(it, openDelayMillis).also(opened::add) }

    override suspend fun stat(id: String): FileInfo? = delegate.stat(id)

    override suspend fun delete(id: String): Boolean = delegate.delete(id)
}

/**
 * Project Name: KoTandem
 * Class Name: FileRoutesTest
 * Description: 用真实回环 HTTP 验证文件路由的认证、流式传输、Range、续传协议和错误映射。
 */
class FileRoutesTest {
    @Test
    fun serverDefaultDeniesFileAccessWhenNoPolicyIsProvided() = runBlocking {
        val storage = InMemoryFileStorage()
        val ready = CompletableDeferred<Int>()
        val server = launch(Dispatchers.Default) {
            kotandem(
                port = 0,
                authenticate = { token -> if (token == "good") Principal("user") else null },
                files = storage,
                onReady = { ready.complete(it) },
            ) {}
        }
        try {
            val port = withTimeout(10_000) { ready.await() }
            val response = fileRequest(
                port,
                uploadPath("default-deny", "denied.txt"),
                "PUT",
                headers = mapOf("Content-Type" to "text/plain; charset=utf-8"),
                body = "denied".encodeToByteArray(),
            )
            assertEquals(403, response.statusCode())
        } finally {
            server.cancelAndJoin()
        }
    }

    @Test
    fun tenantAccessRejectsFileRequestsBeforeFilePolicy() = runBlocking {
        val storage = InMemoryFileStorage()
        var policyCalls = 0
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            files = storage,
            fileAccess = { _, _, _, _ ->
                policyCalls += 1
                true
            },
            tenantAccess = { _, tenant -> tenant.value == "allowed" },
        ) { port ->
            val denied = fileRequest(
                port, "/files/missing", "GET", headers = mapOf(RpcHeaders.TENANT_ID to "denied"),
            )
            assertEquals(403, denied.statusCode())
            assertEquals(0, policyCalls)
            val allowed = fileRequest(
                port, "/files/missing", "GET", headers = mapOf(RpcHeaders.TENANT_ID to "allowed"),
            )
            assertEquals(404, allowed.statusCode())
            assertEquals(1, policyCalls)
        }
    }

    @Test
    fun uploadDownloadRangeHeadInfoDeleteRoundTrip() = runBlocking {
        val storage = InMemoryFileStorage()
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            files = storage,
        ) { port ->
            val name = "报告 1.txt"
            val content = "hello file transfer".encodeToByteArray()
            val upload = fileRequest(
                port,
                uploadPath("doc-1", name),
                "PUT",
                headers = mapOf("Content-Type" to "text/plain; charset=utf-8"),
                body = content,
            )
            assertEquals(200, upload.statusCode())
            val info = responseJson.decodeFromString(FileInfo.serializer(), upload.bodyText())
            assertEquals("doc-1", info.id)
            assertEquals(name, info.name)
            assertEquals("text/plain", info.contentType)
            assertEquals(content.size.toLong(), info.size)
            assertEquals(FileChecksum.fnv1a64(content), info.checksum)
            assertNotNull(upload.header(RpcHeaders.REQUEST_ID))
            assertNotNull(upload.header(RpcHeaders.TRACE_ID))
            assertEquals("no-store", upload.header("Cache-Control"))

            val conflict = fileRequest(
                port,
                uploadPath("doc-1", name),
                "PUT",
                headers = mapOf("Content-Type" to "text/plain"),
                body = content,
            )
            assertEquals(409, conflict.statusCode())
            assertEquals("conflict", conflict.errorCode())

            val replacement = "hello file transfer v2".encodeToByteArray()
            val overwrite = fileRequest(
                port,
                uploadPath("doc-1", name, overwrite = true),
                "PUT",
                headers = mapOf("Content-Type" to "text/plain"),
                body = replacement,
            )
            assertEquals(200, overwrite.statusCode())
            val replacedInfo = responseJson.decodeFromString(FileInfo.serializer(), overwrite.bodyText())

            val infoResponse = fileRequest(port, "/files/doc-1/info", "GET")
            assertEquals(200, infoResponse.statusCode())
            assertEquals(replacedInfo, responseJson.decodeFromString(FileInfo.serializer(), infoResponse.bodyText()))

            val head = fileRequest(port, "/files/doc-1", "HEAD")
            assertEquals(200, head.statusCode())
            assertEquals(replacement.size.toString(), head.header("Content-Length"))
            assertEquals(0, head.body().size)
            assertTrue(head.header("Content-Disposition").orEmpty().startsWith("attachment; filename=\""))

            val full = fileRequest(port, "/files/doc-1", "GET")
            assertEquals(200, full.statusCode())
            assertContentEquals(replacement, full.body())
            assertEquals("text/plain", full.header("Content-Type")?.substringBefore(';'))
            assertEquals("bytes", full.header("Accept-Ranges"))
            assertEquals("nosniff", full.header("X-Content-Type-Options"))
            assertTrue(full.header("Content-Disposition").orEmpty().contains("filename*=UTF-8''"))
            assertEquals("\"fnv1a64-${replacedInfo.checksum!!.value}\"", full.header("ETag"))

            val ranged = fileRequest(port, "/files/doc-1", "GET", headers = mapOf("Range" to "bytes=2-5"))
            assertEquals(206, ranged.statusCode())
            assertContentEquals(replacement.copyOfRange(2, 6), ranged.body())
            assertEquals("bytes 2-5/${replacement.size}", ranged.header("Content-Range"))
            assertEquals("4", ranged.header("Content-Length"))

            val suffix = fileRequest(port, "/files/doc-1", "GET", headers = mapOf("Range" to "bytes=-3"))
            assertEquals(206, suffix.statusCode())
            assertContentEquals(replacement.copyOfRange(replacement.size - 3, replacement.size), suffix.body())

            val stale = fileRequest(
                port,
                "/files/doc-1",
                "GET",
                headers = mapOf("Range" to "bytes=2-5", "If-Range" to "\"stale-etag\""),
            )
            assertEquals(200, stale.statusCode())
            assertContentEquals(replacement, stale.body())

            val unsatisfiable = fileRequest(port, "/files/doc-1", "GET", headers = mapOf("Range" to "bytes=999-1000"))
            assertEquals(416, unsatisfiable.statusCode())
            assertEquals("bytes */${replacement.size}", unsatisfiable.header("Content-Range"))
            assertEquals("invalid_request", unsatisfiable.errorCode())

            val malformed = fileRequest(port, "/files/doc-1", "GET", headers = mapOf("Range" to "bytes=5-2"))
            assertEquals(400, malformed.statusCode())
            assertEquals("invalid_request", malformed.errorCode())

            val deleted = fileRequest(port, "/files/doc-1", "DELETE")
            assertEquals(200, deleted.statusCode())
            assertEquals(replacedInfo, responseJson.decodeFromString(FileInfo.serializer(), deleted.bodyText()))
            assertEquals(404, fileRequest(port, "/files/doc-1", "GET").statusCode())
            assertEquals(404, fileRequest(port, "/files/doc-1/info", "GET").statusCode())
            assertEquals(404, fileRequest(port, "/files/doc-1", "DELETE").statusCode())
        }
    }

    @Test
    fun authenticationAccessTenantAndTraceContext() = runBlocking {
        val storage = InMemoryFileStorage()
        var allowed = true
        val observedTenants = CopyOnWriteArrayList<String?>()
        val observedExisting = AtomicReference<FileInfo?>()
        val completions = CopyOnWriteArrayList<RpcCompleted>()
        val traces = CopyOnWriteArrayList<RpcTrace>()
        withTestServer(
            authenticate = { token ->
                when (token) {
                    "good" -> Principal("alice")
                    "bob" -> Principal("bob")
                    else -> null
                }
            },
            files = storage,
            fileAccess = { actor, action, id, info ->
                observedTenants += currentTenantOrNull()?.value
                if (action == FileAction.Info && info != null) observedExisting.set(info)
                allowed && actor.subject == "alice" && id != "secret"
            },
            events = EventSink { event -> if (event is RpcCompleted) completions += event },
            onTrace = { traces += it },
        ) { port ->
            val anonymous = fileRequest(port, "/files/a/info", "GET", token = null)
            assertEquals(401, anonymous.statusCode())
            assertEquals("unauthenticated", anonymous.errorCode())
            assertEquals("Bearer", anonymous.header("WWW-Authenticate"))
            assertEquals(401, fileRequest(port, "/files/a/info", "GET", token = "bad").statusCode())

            val upload = fileRequest(
                port,
                uploadPath("a", "a.txt"),
                "PUT",
                headers = mapOf(
                    "Content-Type" to "text/plain",
                    RpcHeaders.TENANT_ID to "acme-1",
                    RpcHeaders.REQUEST_ID to "req-1",
                    RpcHeaders.TRACE_ID to "trace-1",
                ),
                body = "abc".encodeToByteArray(),
            )
            assertEquals(200, upload.statusCode())
            assertEquals("req-1", upload.header(RpcHeaders.REQUEST_ID))
            assertEquals("trace-1", upload.header(RpcHeaders.TRACE_ID))
            assertEquals(listOf<String?>("acme-1"), observedTenants)

            val bob = fileRequest(port, "/files/a/info", "GET", token = "bob")
            assertEquals(403, bob.statusCode())
            assertEquals("forbidden", bob.errorCode())

            val secret = fileRequest(port, "/files/secret/info", "GET")
            assertEquals(403, secret.statusCode())
            assertNull(storage.stat("secret"))

            allowed = false
            assertEquals(403, fileRequest(port, "/files/a/info", "GET").statusCode())
            allowed = true

            val info = fileRequest(port, "/files/a/info", "GET")
            assertEquals(200, info.statusCode())
            assertNotNull(observedExisting.get())
            assertEquals("a.txt", observedExisting.get()?.name)

            val invalidTenant = fileRequest(
                port,
                "/files/a/info",
                "GET",
                headers = mapOf(RpcHeaders.TENANT_ID to "bad tenant"),
            )
            assertEquals(400, invalidTenant.statusCode())
            assertEquals("invalid_request", invalidTenant.errorCode())

            val traceId = "4bf92f3577b34da6a3ce929d0e0e4736"
            val parentId = "00f067aa0ba902b7"
            val traceparent = "00-$traceId-$parentId-01"
            val conflict = fileRequest(
                port,
                "/files/a/info",
                "GET",
                headers = mapOf(RpcHeaders.TRACEPARENT to traceparent, RpcHeaders.TRACE_ID to "another-trace"),
            )
            assertEquals(400, conflict.statusCode())
            assertEquals("invalid_request", conflict.errorCode())

            val traced = fileRequest(
                port,
                "/files/a/info",
                "GET",
                headers = mapOf(RpcHeaders.TRACEPARENT to traceparent, RpcHeaders.TENANT_ID to "acme-1"),
            )
            assertEquals(200, traced.statusCode())
            assertEquals(traceId, traced.header(RpcHeaders.TRACE_ID))
            assertTrue(completions.any { it.procedure == "files.upload" && it.status == 200 })
            assertTrue(completions.any { it.procedure == "files.info" && it.status == 401 })
            assertTrue(traces.any { it.procedure == "files.info" && it.status == 200 && it.parentSpanId == parentId })
            assertTrue(completions.none { it.toString().contains("acme-1") })
        }
    }

    @Test
    fun policyViolationsMapToStableErrors() = runBlocking {
        val storage = InMemoryFileStorage(FilePolicy(maxFileSizeBytes = 8))
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            files = storage,
        ) { port ->
            val tooLarge = fileRequest(
                port,
                uploadPath("too-large", "a.txt"),
                "PUT",
                headers = mapOf("Content-Type" to "text/plain"),
                body = ByteArray(9),
            )
            assertEquals(413, tooLarge.statusCode())
            assertEquals("payload_too_large", tooLarge.errorCode())
            assertNull(storage.stat("too-large"))

            val deniedType = fileRequest(
                port,
                uploadPath("html-type", "a.txt"),
                "PUT",
                headers = mapOf("Content-Type" to "text/html"),
                body = "x".encodeToByteArray(),
            )
            assertEquals(415, deniedType.statusCode())
            assertEquals("unsupported_media_type", deniedType.errorCode())

            val deniedExtension = fileRequest(
                port,
                uploadPath("html-ext", "a.html"),
                "PUT",
                headers = mapOf("Content-Type" to "text/plain"),
                body = "x".encodeToByteArray(),
            )
            assertEquals(415, deniedExtension.statusCode())
            assertEquals("unsupported_media_type", deniedExtension.errorCode())

            val missingName = fileRequest(
                port,
                "/files/missing-name",
                "PUT",
                headers = mapOf("Content-Type" to "text/plain"),
                body = "x".encodeToByteArray(),
            )
            assertEquals(400, missingName.statusCode())
            assertEquals("invalid_request", missingName.errorCode())

            val missingType = fileRequest(
                port,
                uploadPath("missing-type", "a.txt"),
                "PUT",
                body = "x".encodeToByteArray(),
            )
            assertEquals(415, missingType.statusCode())
            assertEquals("unsupported_media_type", missingType.errorCode())

            val badId = fileRequest(port, "/files/bad.id/info", "GET")
            assertEquals(400, badId.statusCode())
            assertEquals("invalid_request", badId.errorCode())

            val checksumFailure = fileRequest(
                port,
                uploadPath("checksum", "a.txt"),
                "PUT",
                headers = mapOf(
                    "Content-Type" to "text/plain",
                    "X-File-Checksum" to "fnv1a64:0000000000000000",
                ),
                body = "data".encodeToByteArray(),
            )
            assertEquals(400, checksumFailure.statusCode())
            assertEquals("invalid_request", checksumFailure.errorCode())
            assertNull(storage.stat("checksum"))

            val ok = fileRequest(
                port,
                uploadPath("small", "a.txt"),
                "PUT",
                headers = mapOf("Content-Type" to "text/plain"),
                body = "1234".encodeToByteArray(),
            )
            assertEquals(200, ok.statusCode())
            val duplicate = fileRequest(
                port,
                uploadPath("small", "a.txt"),
                "PUT",
                headers = mapOf("Content-Type" to "text/plain"),
                body = "1234".encodeToByteArray(),
            )
            assertEquals(409, duplicate.statusCode())
            assertEquals("conflict", duplicate.errorCode())
        }
    }

    @Test
    fun resumableUploadProtocolProbesAndContinues() = runBlocking {
        val storage = InMemoryFileStorage()
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            files = storage,
            fileResume = FileResumeLimits(maxBufferedBytes = 32),
        ) { port ->
            fun init(id: String, totalSize: Long, name: String = "resume.txt"): HttpResponse<ByteArray> =
                fileRequest(
                    port,
                    "/files/$id/upload",
                    "POST",
                    headers = mapOf("Content-Type" to "application/json"),
                    body = """{"name":"$name","contentType":"text/plain","totalSize":$totalSize}"""
                        .encodeToByteArray(),
                )

            val init = init("resume-1", 10)
            assertEquals(200, init.statusCode())
            val initial = responseJson.decodeFromString(ResumeState.serializer(), init.bodyText())
            assertEquals(0, initial.uploadedBytes)
            assertEquals(10, initial.totalSize)
            assertEquals(200, init("resume-1", 10).statusCode())
            val mismatched = init("resume-1", 11)
            assertEquals(409, mismatched.statusCode())
            assertEquals("conflict", mismatched.errorCode())

            val probeBefore = fileRequest(port, "/files/resume-1/upload", "GET")
            assertEquals(200, probeBefore.statusCode())
            assertEquals(0, responseJson.decodeFromString(ResumeState.serializer(), probeBefore.bodyText()).uploadedBytes)

            val first = fileRequest(
                port,
                "/files/resume-1/upload",
                "PATCH",
                headers = mapOf("Content-Range" to "bytes 0-3/10"),
                body = "abcd".encodeToByteArray(),
            )
            assertEquals(200, first.statusCode())
            assertEquals(
                4,
                responseJson.decodeFromString(ResumeState.serializer(), first.bodyText()).uploadedBytes,
            )

            val probe = fileRequest(port, "/files/resume-1/upload", "GET")
            assertEquals(
                4,
                responseJson.decodeFromString(ResumeState.serializer(), probe.bodyText()).uploadedBytes,
            )

            val conflict = fileRequest(
                port,
                "/files/resume-1/upload",
                "PATCH",
                headers = mapOf("Content-Range" to "bytes 0-3/10"),
                body = "abcd".encodeToByteArray(),
            )
            assertEquals(409, conflict.statusCode())
            assertEquals("conflict", conflict.errorCode())

            val mismatchedLength = fileRequest(
                port,
                "/files/resume-1/upload",
                "PATCH",
                headers = mapOf("Content-Range" to "bytes 4-9/10"),
                body = "short".encodeToByteArray(),
            )
            assertEquals(400, mismatchedLength.statusCode())

            val second = fileRequest(
                port,
                "/files/resume-1/upload",
                "PATCH",
                headers = mapOf("Content-Range" to "bytes 4-9/10"),
                body = "efghij".encodeToByteArray(),
            )
            assertEquals(200, second.statusCode())
            val complete = responseJson.decodeFromString(ResumeState.serializer(), second.bodyText())
            assertEquals(10, complete.uploadedBytes)
            assertTrue(complete.isComplete)

            val finished = fileRequest(port, "/files/resume-1/upload/complete", "POST")
            assertEquals(200, finished.statusCode())
            val info = responseJson.decodeFromString(FileInfo.serializer(), finished.bodyText())
            assertEquals(10, info.size)
            val downloaded = fileRequest(port, "/files/resume-1", "GET")
            assertEquals(200, downloaded.statusCode())
            assertContentEquals("abcdefghij".encodeToByteArray(), downloaded.body())
            assertEquals(404, fileRequest(port, "/files/resume-1/upload", "GET").statusCode())

            val emptyInit = init("resume-empty", 0)
            assertEquals(200, emptyInit.statusCode())
            assertTrue(responseJson.decodeFromString(ResumeState.serializer(), emptyInit.bodyText()).isComplete)
            val emptyComplete = fileRequest(port, "/files/resume-empty/upload/complete", "POST")
            assertEquals(200, emptyComplete.statusCode())
            assertEquals(0, responseJson.decodeFromString(FileInfo.serializer(), emptyComplete.bodyText()).size)
            val emptyDownload = fileRequest(port, "/files/resume-empty", "GET")
            assertEquals(200, emptyDownload.statusCode())
            assertEquals(0, emptyDownload.body().size)

            val cancelInit = init("resume-cancel", 4)
            assertEquals(200, cancelInit.statusCode())
            assertEquals(204, fileRequest(port, "/files/resume-cancel/upload", "DELETE").statusCode())
            assertEquals(404, fileRequest(port, "/files/resume-cancel/upload", "DELETE").statusCode())

            val oversized = init("resume-oversized", 33)
            assertEquals(413, oversized.statusCode())
            assertEquals("payload_too_large", oversized.errorCode())
        }
    }

    @Test
    fun resumableUploadSurvivesRestartFromDirectoryStore() = runBlocking {
        val storage = InMemoryFileStorage()
        val directory = Files.createTempDirectory("kotandem-upload-resume")
        try {
            withTestServer(
                authenticate = { token -> if (token == "good") Principal("user") else null },
                files = storage,
                fileResume = FileResumeLimits(maxBufferedBytes = 16),
                fileResumeDirectory = directory.toString(),
            ) { port ->
                val init = fileRequest(
                    port,
                    "/files/restart-1/upload",
                    "POST",
                    headers = mapOf("Content-Type" to "application/json"),
                    body = """{"name":"restart.txt","contentType":"text/plain","totalSize":10}""".encodeToByteArray(),
                )
                assertEquals(200, init.statusCode())
                val first = fileRequest(
                    port,
                    "/files/restart-1/upload",
                    "PATCH",
                    headers = mapOf("Content-Range" to "bytes 0-3/10"),
                    body = "abcd".encodeToByteArray(),
                )
                assertEquals(200, first.statusCode())
                assertEquals(
                    4,
                    responseJson.decodeFromString(ResumeState.serializer(), first.bodyText()).uploadedBytes,
                )
            }
            // 模拟进程在追加数据后、原子替换元数据前退出。
            checkNotNull(directory.toFile().listFiles()).single { it.extension == "data" }.appendText("xy")
            withTestServer(
                authenticate = { token -> if (token == "good") Principal("user") else null },
                files = storage,
                fileResume = FileResumeLimits(maxBufferedBytes = 16),
                fileResumeDirectory = directory.toString(),
            ) { port ->
                val probe = fileRequest(port, "/files/restart-1/upload", "GET")
                assertEquals(200, probe.statusCode())
                val restored = responseJson.decodeFromString(ResumeState.serializer(), probe.bodyText())
                assertEquals(4, restored.uploadedBytes)
                val second = fileRequest(
                    port,
                    "/files/restart-1/upload",
                    "PATCH",
                    headers = mapOf("Content-Range" to "bytes 4-9/10"),
                    body = "efghij".encodeToByteArray(),
                )
                assertEquals(200, second.statusCode())
                assertTrue(responseJson.decodeFromString(ResumeState.serializer(), second.bodyText()).isComplete)
                val finished = fileRequest(port, "/files/restart-1/upload/complete", "POST")
                assertEquals(200, finished.statusCode())
                assertEquals(10, responseJson.decodeFromString(FileInfo.serializer(), finished.bodyText()).size)
                val downloaded = fileRequest(port, "/files/restart-1", "GET")
                assertContentEquals("abcdefghij".encodeToByteArray(), downloaded.body())
            }
            Files.list(directory).use { files ->
                assertTrue(files.findAny().isEmpty, "Completed upload session files were not removed")
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun recoveryRejectsExcessiveTruncatedAndCorruptPrefixesBeforeTakingQuota(): Unit = runBlocking {
        val directory = Files.createTempDirectory("kotandem-resume-bounds").toFile()
        try {
            val store = DirectoryFileResumeStore(directory.path)
            val limits = FileResumeLimits(maxSessions = 1, maxBufferedBytes = 8)
            val sessions = FileUploadSessions(FileResumeLimits(maxBufferedBytes = 32), store)
            val key = UploadSessionKey(null, "user", "bounded")
            val init = FileUploadInit("bounded.txt", "text/plain", 8)
            sessions.create(key, init)
            sessions.append(key, 0, "abcd".encodeToByteArray())
            val data = checkNotNull(directory.listFiles()).single { it.extension == "data" }
            RandomAccessFile(data, "rw").use { it.setLength(Int.MAX_VALUE.toLong() + 1) }
            assertTrue(store.load(limits).isEmpty())
            data.writeText("abc")
            assertTrue(store.load(limits).isEmpty())
            data.writeText("abce")
            assertTrue(store.load(limits).isEmpty())
            data.writeText("abcd")
            sessions.create(key.copy(id = "too-large"), init.copy(totalSize = 9))
            val restored = FileUploadSessions(limits, store)
            restored.restore()
            assertEquals(4L, restored.state(key)?.uploadedBytes)
            restored.append(key, 4, "efgh".encodeToByteArray())
            assertEquals(8L, store.load(limits).single().bytes.size.toLong())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun legacyMetadataCannotConfirmAPartialPrefix(): Unit = runBlocking {
        val directory = Files.createTempDirectory("kotandem-resume-legacy").toFile()
        try {
            val store = DirectoryFileResumeStore(directory.path)
            val limits = FileResumeLimits(maxBufferedBytes = 8)
            val key = UploadSessionKey(null, "user", "legacy")
            val bytes = "abcdefgh".encodeToByteArray()
            val legacy = StoredResumeMeta(
                subject = key.subject, id = key.id, name = "old.txt", contentType = "text/plain",
                totalSize = 8, checksum = FileChecksum.fnv1a64(bytes), overwrite = false,
                chunkSize = 4, updatedAtMillis = System.currentTimeMillis(),
            )
            store.create(key, legacy)
            store.append(key, 0, bytes.copyOfRange(0, 4))
            assertTrue(store.load(limits).isEmpty())
            store.append(key, 4, bytes.copyOfRange(4, 8))
            assertContentEquals(bytes, store.load(limits).single().bytes)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun metadataWriteFailureRestoresLastCommitAndAllowsRetry(): Unit = runBlocking {
        val directory = Files.createTempDirectory("kotandem-resume-append").toFile()
        try {
            val store = DirectoryFileResumeStore(directory.path)
            val limits = FileResumeLimits(maxBufferedBytes = 8)
            val key = UploadSessionKey(null, "user", "append")
            val sessions = FileUploadSessions(limits, object : FileResumeStore by store {
                var fail = true

                override suspend fun update(key: UploadSessionKey, meta: StoredResumeMeta) {
                    if (fail && meta.confirmedBytes == 8L) {
                        fail = false
                        error("Metadata update interrupted")
                    }
                    store.update(key, meta)
                }
            })
            sessions.create(key, FileUploadInit("append.txt", "text/plain", 8))
            sessions.append(key, 0, "abcd".encodeToByteArray())
            assertFailsWith<IllegalStateException> { sessions.append(key, 4, "xxxx".encodeToByteArray()) }
            assertEquals(4L, sessions.state(key)?.uploadedBytes)
            sessions.append(key, 4, "efgh".encodeToByteArray())
            assertContentEquals("abcdefgh".encodeToByteArray(), store.load(limits).single().bytes)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun failedFinalSaveKeepsConfirmedBytesForRetryAfterRestart(): Unit = runBlocking {
        val directory = Files.createTempDirectory("kotandem-resume-retry").toFile()
        try {
            val store = DirectoryFileResumeStore(directory.path)
            val limits = FileResumeLimits(maxBufferedBytes = 4)
            val sessions = FileUploadSessions(limits, store)
            val key = UploadSessionKey(null, "user", "retry")
            sessions.create(key, FileUploadInit("retry.txt", "text/plain", 4))
            sessions.append(key, 0, "abcd".encodeToByteArray())
            val storage = InMemoryFileStorage()
            val failing = object : FileStorage by storage {
                override suspend fun save(request: FileWriteRequest, source: FileSource): FileInfo {
                    assertFailsWith<RpcFailure> { sessions.delete(key) }
                    error("Storage unavailable")
                }
            }
            assertFailsWith<IllegalStateException> { sessions.complete(key, failing) }
            assertEquals(4L, sessions.state(key)?.uploadedBytes)
            val restarted = FileUploadSessions(limits, store)
            restarted.restore()
            assertEquals(4L, restarted.complete(key, storage).size)
            assertTrue(store.load(limits).isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun streamingUploadAndDownloadCancellationCloseSources() = runBlocking {
        val storage = TrackingStorage(InMemoryFileStorage(), openDelayMillis = 500)
        val payload = ByteArray(600_000) { (it % 251).toByte() }
        storage.save(
            FileWriteRequest("stream", "stream.txt", "text/plain", payload.size.toLong()),
            ByteArrayFileSource(payload),
        )
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            files = storage,
        ) { port ->
            val input = ByteArray(200_000) { (it % 251).toByte() }
            val builder = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:$port${uploadPath("unknown-length", "unknown.txt")}"),
            ).header("Authorization", "Bearer good")
                .header("Content-Type", "text/plain")
                .PUT(HttpRequest.BodyPublishers.ofInputStream { ByteArrayInputStream(input) })
            val streamed = HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
            assertEquals(200, streamed.statusCode())
            assertEquals(input.size.toLong(), responseJson.decodeFromString(FileInfo.serializer(), streamed.bodyText()).size)
            val stored = fileRequest(port, "/files/unknown-length", "GET")
            assertEquals(200, stored.statusCode())
            assertContentEquals(input, stored.body())
            assertNotNull(storage.uploads.last())
            val storedSource = storage.opened.last()
            withTimeout(5_000) {
                while (!storedSource.closed.get()) delay(10)
            }

            val head = fileRequest(port, "/files/stream", "HEAD")
            assertEquals(200, head.statusCode())

            val openedBeforeSlow = storage.opened.size
            val slowBuilder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/files/stream"))
                .header("Authorization", "Bearer good")
                .header("X-Request-Timeout-Ms", "50")
                .GET()
            runCatching {
                HttpClient.newHttpClient().send(slowBuilder.build(), HttpResponse.BodyHandlers.ofByteArray())
            }
            withTimeout(5_000) {
                while (storage.opened.size == openedBeforeSlow) delay(10)
            }
            val cancelled = storage.opened.last()
            withTimeout(5_000) {
                while (!cancelled.closed.get()) delay(10)
            }
            assertTrue(cancelled.closed.get())
        }
    }

    @Test
    fun channelFileSourceIsSequentialAndCancelsOnClose() = runBlocking {
        val channel = io.ktor.utils.io.ByteReadChannel(byteArrayOf(1, 2, 3, 4))
        val source = ChannelFileSource(channel, 4)
        assertContentEquals(byteArrayOf(1, 2), source.read(0, 2))
        assertFailsWith<IllegalStateException> { source.read(0, 2) }
        source.close()
        assertFailsWith<IllegalStateException> { source.read(2, 2) }

        val second = ChannelFileSource(io.ktor.utils.io.ByteReadChannel(byteArrayOf(7, 8)), 2)
        assertContentEquals(byteArrayOf(7, 8), second.read(0, 10))
        assertNull(second.read(2, 1))
        second.close()
    }

    @Test
    fun uploadTimeoutCancelsSaveAndClosesRequestSource() = runBlocking {
        val captured = CompletableDeferred<FileSource>()
        val storage = object : FileStorage {
            override suspend fun save(request: FileWriteRequest, source: FileSource): FileInfo {
                captured.complete(source)
                source.read(0, 4)
                awaitCancellation()
            }

            override suspend fun open(id: String, range: FileRange?): FileSource? = null

            override suspend fun stat(id: String): FileInfo? = null

            override suspend fun delete(id: String): Boolean = false
        }
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("user") else null },
            files = storage,
        ) { port ->
            val response = fileRequest(
                port,
                uploadPath("timeout-upload", "timeout.txt"),
                "PUT",
                headers = mapOf("Content-Type" to "text/plain", "X-Request-Timeout-Ms" to "80"),
                body = "12345678".encodeToByteArray(),
            )
            assertEquals(504, response.statusCode())
            assertEquals("deadline_exceeded", response.errorCode())
            val source = captured.await()
            val failure = withTimeout(2_000) {
                assertFailsWith<IllegalStateException> { source.read(4, 1) }
            }
            assertEquals("File source is closed", failure.message)
        }
    }
}
