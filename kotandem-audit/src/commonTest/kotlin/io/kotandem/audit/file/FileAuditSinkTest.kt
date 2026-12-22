package io.kotandem.audit.file

import io.kotandem.core.audit.AuditEvent
import io.kotandem.core.audit.AuditResult
import io.kotandem.core.audit.AuditLog
import io.kotandem.core.context.Principal
import io.kotandem.core.context.RequestContext
import io.kotandem.core.context.withRequestContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.buffer

/**
 * Project Name: KoTandem
 * Class Name: FileAuditSinkTest
 * Description: 验证文件审计出口逐行追加事件、上下文补充与字段白名单。
 */
class FileAuditSinkTest {
    @Test
    fun rotatesOneBackupWhenSizeLimitIsReached() = runTest {
        val root = FileSystem.SYSTEM_TEMPORARY_DIRECTORY /
            "kotandem-audit-rotate-${Random.nextLong().toString(16)}"
        val path = root / "audit.jsonl"
        fun text(target: okio.Path): String {
            val source = FileSystem.SYSTEM.source(target).buffer()
            return try {
                source.readUtf8()
            } finally {
                source.close()
            }
        }
        try {
            val sink = FileAuditSink(path, maxFileBytes = 1)
            sink.write(AuditEvent("first.action", AuditResult.SUCCESS))
            sink.write(AuditEvent("second.action", AuditResult.SUCCESS))
            assertEquals(true, FileSystem.SYSTEM.exists(root / "audit.jsonl.1"))
            assertTrue(text(root / "audit.jsonl.1").contains("first.action"))
            assertTrue(text(path).contains("second.action"))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
        }
    }

    @Test
    fun appendsSanitizedJsonLinesWithRequestContext() = runTest {
        val root = FileSystem.SYSTEM_TEMPORARY_DIRECTORY /
            "kotandem-audit-${Random.nextLong().toString(16)}"
        val path = root / "audit.jsonl"
        try {
            val sink = FileAuditSink(path)
            val log = AuditLog(sink)
            log.record("order.approve", AuditResult.DENIED, "order", "42")
            withRequestContext(
                RequestContext("req-1", "trace-1", Principal("alice"), "order.approve"),
            ) {
                log.record("order.approve", AuditResult.SUCCESS, "order", "42")
            }
            val source = FileSystem.SYSTEM.source(path).buffer()
            val lines = try {
                generateSequence { if (source.exhausted()) null else source.readUtf8Line() }.toList()
            } finally {
                source.close()
            }
            assertEquals(2, lines.size)
            assertFalse(lines[0].contains("token"))
            assertFalse(lines[1].contains("request body"))
            assertTrue(lines[1].contains("\"actor\":\"alice\""))
            assertTrue(lines[1].contains("\"requestId\":\"req-1\""))
            assertTrue(lines[1].contains("\"result\":\"success\""))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
        }
    }
}
