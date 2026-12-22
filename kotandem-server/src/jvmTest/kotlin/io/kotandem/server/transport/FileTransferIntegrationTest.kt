package io.kotandem.server.transport

import io.kotandem.client.transport.KoTandemClient
import io.kotandem.contract.error.RpcError
import io.kotandem.contract.error.RpcFailure
import io.kotandem.core.context.Principal
import io.kotandem.core.context.withTenant
import io.kotandem.file.model.FileInfo
import io.kotandem.file.model.FileRange
import io.kotandem.file.store.ByteArrayFileSource
import io.kotandem.file.store.FileSource
import io.kotandem.file.store.FileStorage
import io.kotandem.file.store.FileWriteRequest
import io.kotandem.file.store.InMemoryFileStorage
import io.kotandem.file.transfer.ResumeState
import io.kotandem.file.transfer.TransferProgress
import io.kotandem.file.transfer.TransferProgressListener
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private fun concat(chunks: List<ByteArray>): ByteArray {
    val result = ByteArray(chunks.sumOf { it.size })
    var offset = 0
    for (chunk in chunks) {
        chunk.copyInto(result, offset)
        offset += chunk.size
    }
    return result
}

/** 读取前按块延迟的测试文件源，用来在续传完成前制造取消窗口。 */
private class SlowFileSource(
    private val delegate: FileSource,
    private val delayMillis: Long,
) : FileSource {
    override val size: Long? get() = delegate.size

    override suspend fun read(offset: Long, limit: Int): ByteArray? {
        delay(delayMillis)
        return delegate.read(offset, limit)
    }

    override suspend fun close() {
        delegate.close()
    }
}

/** 记录服务端打开的下载源并在关闭时置位的测试文件源。 */
private class RequestTrackingSource(private val delegate: FileSource) : FileSource {
    val closed = AtomicBoolean(false)
    override val size: Long? get() = delegate.size

    override suspend fun read(offset: Long, limit: Int): ByteArray? = delegate.read(offset, limit)

    override suspend fun close() {
        closed.set(true)
        delegate.close()
    }
}

/** 暴露最近一次下载源的测试存储装饰器。 */
private class OpenTrackingStorage(private val delegate: FileStorage) : FileStorage {
    @Volatile
    var lastOpened: RequestTrackingSource? = null

    override suspend fun save(request: FileWriteRequest, source: FileSource): FileInfo =
        delegate.save(request, source)

    override suspend fun open(id: String, range: FileRange?): FileSource? =
        delegate.open(id, range)?.let { source ->
            RequestTrackingSource(source).also { lastOpened = it }
        }

    override suspend fun stat(id: String): FileInfo? = delegate.stat(id)

    override suspend fun delete(id: String): Boolean = delegate.delete(id)
}

/**
 * Project Name: KoTandem
 * Class Name: FileTransferIntegrationTest
 * Description: 在真实回环中组合 KoTandem 客户端与服务器，验证文件上传、下载、范围、续传和取消。
 */
class FileTransferIntegrationTest {
    @Test
    fun clientUploadsDownloadsRangesAndDeletesOverLoopback() = runBlocking {
        val storage = InMemoryFileStorage()
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("alice") else null },
            files = storage,
        ) { port ->
            KoTandemClient("http://127.0.0.1:$port", timeoutMillis = 15_000) { "good" }.use { client ->
                val payload = ByteArray(300_000) { (it % 251).toByte() }
                val uploadProgress = mutableListOf<TransferProgress>()
                val uploaded = withTenant("acme-1") {
                    client.fileTransfer.uploadFile(
                        id = "integration-1",
                        name = "data.txt",
                        contentType = "text/plain",
                        source = ByteArrayFileSource(payload),
                        onProgress = TransferProgressListener { uploadProgress += it },
                    )
                }
                assertEquals(payload.size.toLong(), uploaded.size)
                assertEquals(payload.size.toLong(), uploadProgress.last().transferredBytes)
                assertEquals(uploaded, client.fileTransfer.fileInfo("integration-1"))

                val chunks = mutableListOf<ByteArray>()
                val downloadProgress = mutableListOf<TransferProgress>()
                val downloadedInfo = client.fileTransfer.downloadFile(
                    "integration-1",
                    onProgress = TransferProgressListener { downloadProgress += it },
                ) { chunk -> chunks += chunk }
                assertEquals(uploaded, downloadedInfo)
                assertContentEquals(payload, concat(chunks))
                assertEquals(payload.size.toLong(), downloadProgress.last().transferredBytes)

                val ranged = mutableListOf<ByteArray>()
                client.fileTransfer.downloadFile("integration-1", range = FileRange(100, 199)) {
                    ranged += it
                }
                assertContentEquals(payload.copyOfRange(100, 200), concat(ranged))

                val resumed = mutableListOf<ByteArray>()
                client.fileTransfer.downloadFile("integration-1", resumeFrom = 1_000) { resumed += it }
                assertContentEquals(payload.copyOfRange(1_000, payload.size), concat(resumed))

                val flowChunks = client.fileTransfer.downloadFileFlow("integration-1").toList()
                assertContentEquals(payload, concat(flowChunks))

                assertEquals(uploaded, client.fileTransfer.deleteFile("integration-1"))
                val missing = assertFailsWith<RpcFailure> { client.fileTransfer.fileInfo("integration-1") }
                assertEquals(RpcError.NOT_FOUND, missing.error)
            }
        }
    }

    @Test
    fun cancelledUploadCanBeResumedByTheSameIdentity() = runBlocking {
        val storage = InMemoryFileStorage()
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("alice") else null },
            files = storage,
        ) { port ->
            KoTandemClient("http://127.0.0.1:$port", timeoutMillis = 30_000) { "good" }.use { client ->
                val payload = ByteArray(2_000_000) { (it % 251).toByte() }
                val job = launch(Dispatchers.Default) {
                    client.fileTransfer.uploadFile(
                        id = "resumed-1",
                        name = "big.txt",
                        contentType = "text/plain",
                        source = SlowFileSource(ByteArrayFileSource(payload), 50),
                        resume = true,
                        chunkSize = 65_536,
                    )
                }
                val state: ResumeState = withTimeout(15_000) {
                    var current: ResumeState? = null
                    while (current == null || current.uploadedBytes == 0L) {
                        current = client.fileTransfer.uploadStatus("resumed-1")
                        if (current == null || current.uploadedBytes == 0L) delay(20)
                    }
                    current
                }
                job.cancelAndJoin()
                assertTrue(state.uploadedBytes > 0)

                val info = client.fileTransfer.uploadFile(
                    id = "resumed-1",
                    name = "big.txt",
                    contentType = "text/plain",
                    source = ByteArrayFileSource(payload),
                    resume = true,
                    chunkSize = 65_536,
                )
                assertEquals(payload.size.toLong(), info.size)
                val chunks = mutableListOf<ByteArray>()
                client.fileTransfer.downloadFile("resumed-1") { chunks += it }
                assertContentEquals(payload, concat(chunks))
            }
        }
    }

    @Test
    fun cancelledDownloadClosesServerSourceAndDoesNotHang() = runBlocking {
        val storage = OpenTrackingStorage(InMemoryFileStorage())
        val payload = ByteArray(1_000_000) { (it % 251).toByte() }
        storage.save(
            FileWriteRequest("slow-open", "slow.txt", "text/plain", payload.size.toLong()),
            ByteArrayFileSource(payload),
        )
        withTestServer(
            authenticate = { token -> if (token == "good") Principal("alice") else null },
            files = storage,
        ) { port ->
            KoTandemClient("http://127.0.0.1:$port", timeoutMillis = 30_000) { "good" }.use { client ->
                val started = CompletableDeferred<Unit>()
                val job = launch(Dispatchers.Default) {
                    client.fileTransfer.downloadFile("slow-open") { _ ->
                        started.complete(Unit)
                        delay(30_000)
                    }
                }
                withTimeout(10_000) { started.await() }
                job.cancelAndJoin()
                withTimeout(5_000) {
                    while (storage.lastOpened?.closed?.get() != true) delay(10)
                }
                assertTrue(storage.lastOpened?.closed?.get() == true)
            }
        }
    }
}
