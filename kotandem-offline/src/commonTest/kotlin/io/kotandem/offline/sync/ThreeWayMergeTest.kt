package io.kotandem.offline.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: ThreeWayMergeTest
 * Description: 验证多设备离线编辑的三路字段自动合并与精确冲突报告。
 */
class ThreeWayMergeTest {
    /**
     * Project Name: KoTandem
     * Class Name: NoteRecord
     * Description: 模拟多端并发编辑的笔记记录。
     */
    private data class NoteRecord(
        val title: String,
        val body: String,
        val pinned: Boolean,
        val tag: String,
    )

    @Test
    fun mergesNonOverlappingEditsCleanlyAndReportsManualConflicts() {
        val base = NoteRecord(title = "Draft", body = "Hello", pinned = false, tag = "work")
        val local = NoteRecord(title = "Local Title", body = "Local Body", pinned = true, tag = "work")
        val server = NoteRecord(title = "Server Title", body = "Hello", pinned = false, tag = "urgent")

        val outcome = threeWayMerge(base, local, server) { b, l, s ->
            NoteRecord(
                title = field("title", b.title, l.title, s.title, FieldMergeStrategy.MANUAL),
                body = field("body", b.body, l.body, s.body, FieldMergeStrategy.MANUAL),
                pinned = field("pinned", b.pinned, l.pinned, s.pinned, FieldMergeStrategy.CLIENT_WINS),
                tag = field("tag", b.tag, l.tag, s.tag, FieldMergeStrategy.SERVER_WINS),
            )
        }
        assertTrue(outcome.hasConflicts)
        assertEquals(
            listOf(FieldConflict<Any?>("title", "Draft", "Local Title", "Server Title")),
            outcome.conflicts,
        )
        // body 仅本地改 -> 保留 Local Body；tag 仅服务端改 -> 采用 urgent；pinned 仅本地改 -> true。
        assertEquals("Local Body", outcome.merged.body)
        assertEquals(true, outcome.merged.pinned)
        assertEquals("urgent", outcome.merged.tag)

        // 当两端修改完全不同字段时，零冲突自动合并。
        val clean = threeWayMerge(
            base,
            base.copy(body = "Edited on phone"),
            base.copy(tag = "Edited on web"),
        ) { b, l, s ->
            NoteRecord(
                title = field("title", b.title, l.title, s.title),
                body = field("body", b.body, l.body, s.body),
                pinned = field("pinned", b.pinned, l.pinned, s.pinned),
                tag = field("tag", b.tag, l.tag, s.tag),
            )
        }
        assertFalse(clean.hasConflicts)
        assertEquals(NoteRecord("Draft", "Edited on phone", false, "Edited on web"), clean.merged)
    }
}
