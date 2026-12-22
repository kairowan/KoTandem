package io.kotandem.file.transfer

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: TransferProgressTest
 * Description: 验证上传下载进度快照的总大小可空语义、比例、完成判断、校验、序列化与回调类型。
 */
class TransferProgressTest {
    @Test
    fun reportsFractionAndCompletionForKnownAndUnknownTotals() {
        val half = TransferProgress(TransferDirection.Upload, 5, 10)
        assertEquals(0.5, half.fraction)
        assertFalse(half.isComplete)

        val complete = TransferProgress(TransferDirection.Download, 10, 10)
        assertEquals(1.0, complete.fraction)
        assertTrue(complete.isComplete)

        val unknown = TransferProgress(TransferDirection.Upload, 5, null)
        assertNull(unknown.fraction)
        assertFalse(unknown.isComplete)
        assertNull(unknown.totalBytes)

        val emptyComplete = TransferProgress(TransferDirection.Download, 0, 0)
        assertEquals(1.0, emptyComplete.fraction)
        assertTrue(emptyComplete.isComplete)
        val emptyUnknown = TransferProgress(TransferDirection.Upload, 0, null)
        assertNull(emptyUnknown.fraction)
        assertFalse(emptyUnknown.isComplete)
    }

    @Test
    fun rejectsImpossibleProgress() {
        assertFailsWith<IllegalArgumentException> { TransferProgress(TransferDirection.Upload, -1, 10) }
        assertFailsWith<IllegalArgumentException> { TransferProgress(TransferDirection.Upload, 5, 4) }
        assertFailsWith<IllegalArgumentException> { TransferProgress(TransferDirection.Download, 0, -1) }
    }

    @Test
    fun roundTripsJsonAndInvokesListener() {
        val progress = TransferProgress(TransferDirection.Download, 2048, null)
        val encoded = Json.encodeToString(TransferProgress.serializer(), progress)
        assertEquals(progress, Json.decodeFromString(TransferProgress.serializer(), encoded))
        val known = TransferProgress(TransferDirection.Upload, 1, 2)
        assertEquals(known, Json.decodeFromString(TransferProgress.serializer(), Json.encodeToString(TransferProgress.serializer(), known)))
        var seen: TransferProgress? = null
        val listener = TransferProgressListener { seen = it }
        listener.onProgress(progress)
        assertSame(progress, seen)
    }
}
