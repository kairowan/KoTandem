package io.kotandem.data.postgres.connection

import io.kotandem.data.error.ConstraintViolation
import io.kotandem.data.repository.Column
import io.kotandem.data.repository.ManagedColumns
import io.kotandem.data.repository.SqlTable
import io.kotandem.data.repository.averageOf
import io.kotandem.data.repository.countDistinct
import io.kotandem.data.repository.countOf
import io.kotandem.data.repository.maximumOf
import io.kotandem.data.repository.minimumOf
import io.kotandem.data.repository.repository
import io.kotandem.data.repository.sumOf
import io.kotandem.data.statement.SqlParameter
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: RepositoryQueryTest
 * Description: 在临时库验证同名列联表、左连接缺失行、批量写入、分页和事务传播。
 */
@OptIn(ExperimentalForeignApi::class)
class RepositoryQueryTest {
    private val info = checkNotNull(getenv("KOTANDEM_TEST_POSTGRES")?.toKString())
    private val userId = Column<String>("id", SqlParameter::text)
    private val username = Column<String>("username", SqlParameter::text)
    private val users = SqlTable("kotandem.users", userId, listOf(userId, username), emptySet()) {
        text("id") to text("username")
    }
    private val id = Column<Long>("id", SqlParameter::long)
    private val owner = Column<String>("user_id", SqlParameter::text)
    private val body = Column<String?>("body", SqlParameter::text)
    private val notes = SqlTable("notes", id, listOf(id, owner, body), setOf(owner, body)) {
        long("id") to textOrNull("body")
    }

    @Test
    fun groupsThreeTablesWithoutInflatingUnmatchedCounts(): Unit = runBlocking {
        val voteId = Column<Long>("id", SqlParameter::long)
        val noteId = Column<Long>("note_id", SqlParameter::long)
        val score = Column<Int?>("score", SqlParameter::int)
        val votes = SqlTable("votes", voteId, listOf(voteId, noteId, score), emptySet()) {
            long("id") to intOrNull("score")
        }
        val db = postgres(info, capacity = 1)
        try {
            db.transaction {
                query("CREATE TEMP TABLE notes(id bigint PRIMARY KEY, user_id text NOT NULL, body text)")
                query("CREATE TEMP TABLE votes(id bigint PRIMARY KEY, note_id bigint NOT NULL, score integer)")
                query("INSERT INTO notes VALUES (1, '10001', 'first'), (2, '10001', NULL), (3, '10001', 'other')")
                query("INSERT INTO votes VALUES (1, 1, 2), (2, 1, 5), (3, 1, NULL), (4, 2, 0)")
                val joined = repository(users)
                    .innerJoin(notes, userId, owner) { le(id, 2L) }
                    .leftJoin(votes, id, noteId) { gt(score, 0) }
                val rows = joined.list { eq(userId, "10001") }
                assertEquals(3, rows.size)
                assertEquals(1L to 2, rows.first().second)
                assertEquals(2L, rows.last().first.second.first)
                assertNull(rows.last().second)
                assertEquals(3L, joined.count())
                assertEquals(2L, joined.count(voteId))
                val hits = countOf(voteId)
                val totals = joined.select(id, hits) { this[id] to this[hits] }
                val page = totals.page(size = 1) { orderBy(hits, descending = true) }
                assertEquals(1L to 2L, page.items.single())
                assertEquals(2L to 0L, totals.page(size = 1, offset = checkNotNull(page.nextOffset)) {
                    orderBy(hits, descending = true)
                }.items.single())
                val distinct = countDistinct(id)
                val sum = sumOf(score)
                val average = averageOf(score)
                val min = minimumOf(score)
                val max = maximumOf(score)
                val stats = joined.select(distinct, sum, average, min, max) {
                    listOf<Any?>(this[distinct], this[sum], this[average], this[min], this[max])
                }
                assertEquals(listOf<Any?>(2L, 7L, 3.5, 2, 5), stats.list().single())
                assertEquals(listOf<Any?>(0L, null, null, null, null), stats.list { eq(userId, "missing") }.single())
                val projected = joined.select(username, body, voteId) {
                    Triple(this[username], this[body], getOrNull(voteId))
                }
                assertEquals(Triple("Ada", null, null), projected.list { eq(id, 2L) }.single())
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun pagesMatchingNotesAndPreservesUnmatchedUsers(): Unit = runBlocking {
        val db = postgres(info, capacity = 1)
        try {
            db.transaction {
                query("CREATE TEMP TABLE notes(id bigint PRIMARY KEY, user_id text NOT NULL, body text)")
                val text = "O'Connor; --"
                val rows = listOf(3L to "other", 2L to text, 1L to null)
                val inserted = repository(notes).insertAll(rows, { it.first }) { (key, value) ->
                    if (key == 1L) set(body, value)
                    set(owner, "10001")
                    if (key != 1L) set(body, value)
                }
                assertEquals(3, inserted)
                val profiles = repository(users)
                val joined = profiles.innerJoin(notes, userId, owner) { ge(id, 1L) }
                val first = joined.page(size = 1) {
                    eq(userId, "10001")
                    or {
                        isNull(body)
                        and {
                            like(body, "O'%")
                            le(id, 2L)
                        }
                    }
                }
                assertEquals("10001" to "Ada", first.items.single().first)
                assertEquals(1L, first.items.single().second.first)
                assertNull(first.items.single().second.second)
                assertEquals(1L, first.nextOffset)
                val last = joined.page(size = 1, offset = checkNotNull(first.nextOffset)) {
                    inList(body, listOf(null, text))
                }
                assertEquals(2L to text, last.items.single().second)
                assertNull(last.nextOffset)
                val unmatched = profiles.leftJoin(notes, userId, owner) { lt(id, 1L) }
                    .list { eq(userId, "10001"); isNull(id) }.single()
                assertEquals("Ada", unmatched.first.second)
                assertNull(unmatched.second)
                assertEquals(0, joined.list { inList(id, emptyList()) }.size)
                assertEquals(listOf(3L, 2L), joined.list {
                    ne(body, null)
                    orderBy(id, descending = true)
                }.map { it.second.first })
                val updates = listOf(1L to text, 2L to null, 9L to "missing")
                val changed = repository(notes).updateAll(updates, { it.first }) { (key, value) ->
                    if (key == 1L) set(body, value)
                    set(owner, "10002")
                    if (key != 1L) set(body, value)
                }
                assertEquals(2, changed)
                assertEquals(updates.take(2), repository(notes).list { eq(owner, "10002") })
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun batchWritesInitializeManagedFieldsAndSkipDeletedKeys(): Unit = runBlocking {
        val deleted = Column<Boolean>("deleted", SqlParameter::boolean)
        val modified = Column<Long>("modified", SqlParameter::long)
        val table = SqlTable(
            "drafts", id, listOf(id, body, deleted, modified), setOf(body),
            ManagedColumns(deleted = deleted, updatedAt = modified),
        ) { long("id") to textOrNull("body") }
        val db = postgres(info, capacity = 1)
        try {
            db.transaction {
                query("CREATE TEMP TABLE drafts(id bigint PRIMARY KEY, body text, deleted boolean NOT NULL, modified bigint NOT NULL)")
                val drafts = repository(table)
                val ids = listOf(1L, 2L)
                assertEquals(2, drafts.insertAll(ids, { it }) { set(body, null) })
                val times = drafts.select(modified) { this[modified] }.list()
                assertEquals(2, times.size)
                assertTrue(times.distinct().single() > 0)
                drafts.deleteById(1L)
                query("UPDATE drafts SET modified = 0")
                assertEquals(1, drafts.updateAll(ids, { it }) { set(body, "changed") })
                assertEquals(listOf(2L to "changed"), drafts.list())
                val stored = fetch("SELECT body, modified FROM drafts ORDER BY id").many {
                    textOrNull("body") to long("modified")
                }
                assertEquals(null to 0L, stored.first())
                assertTrue(stored.last().second > 0)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun checksVersionAndHidesDeletedRowsWithoutDroppingLeftRows(): Unit = runBlocking {
        val revision = Column<Long>("revision", SqlParameter::long)
        val deleted = Column<Boolean>("deleted", SqlParameter::boolean)
        val created = Column<Long>("created", SqlParameter::long)
        val modified = Column<Long>("modified", SqlParameter::long)
        val documents = SqlTable(
            "documents", id, listOf(id, owner, body, revision, deleted, created, modified), setOf(owner, body),
            ManagedColumns(revision, deleted, created, modified),
        ) { Triple(long("revision"), boolean("deleted"), textOrNull("body")) }
        val db = postgres(info, capacity = 1)
        try {
            db.transaction {
                query(
                    "CREATE TEMP TABLE documents(id bigint PRIMARY KEY, user_id text NOT NULL, body text, " +
                        "revision bigint NOT NULL, deleted boolean NOT NULL, created bigint NOT NULL, modified bigint NOT NULL)"
                )
                val docs = repository(documents)
                val inserted = docs.insert(1L) {
                    set(owner, "10001")
                    set(body, "first")
                }
                assertEquals(Triple(0L, false, "first"), inserted)
                val times = docs.select(created, modified) { this[created] to this[modified] }.list().single()
                assertTrue(times.first > 0)
                assertEquals(times.first, times.second)
                query("UPDATE documents SET modified = 0")
                assertEquals(Triple(1L, false, "new"), docs.updateById(1L, 0L) { set(body, "new") })
                assertTrue(docs.select(modified) { this[modified] }.list().single() > 0)
                query("UPDATE documents SET modified = 0")
                assertNull(docs.updateById(1L, 0L) { set(body, "stale") })
                assertNull(docs.deleteById(1L, 0L))
                assertEquals(Triple(2L, true, "new"), docs.deleteById(1L, 1L))
                assertNull(docs.findById(1L))
                assertEquals(0L, docs.count())
                assertEquals(emptyList(), docs.list())
                assertNull(docs.updateById(1L, 2L) { set(body, "hidden") })
                assertNull(docs.deleteById(1L, 2L))
                val profiles = repository(users)
                assertNull(profiles.leftJoin(documents, userId, owner).list { eq(userId, "10001") }.single().second)
                assertEquals(0L, profiles.innerJoin(documents, userId, owner).count())
                fetch("SELECT created, modified, deleted FROM documents").one {
                    assertTrue(boolean("deleted"))
                    assertEquals(times.first, long("created"))
                    assertTrue(long("modified") > 0)
                }
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun nestedFailureAndDuplicateBatchLeaveNoRows(): Unit = runBlocking {
        val db = postgres(info, capacity = 1)
        try {
            db.transaction { query("CREATE TABLE kotandem.batch_test(id bigint PRIMARY KEY, user_id text, body text)") }
            val target = SqlTable("kotandem.batch_test", id, listOf(id, owner, body), setOf(owner, body)) { long("id") }
            assertFailsWith<IllegalStateException> {
                db.transaction {
                    db.withSession { repository(target).insert(1L) { set(owner, "one") } }
                    assertEquals(1L, repository(target).findById(1L))
                    assertFailsWith<IllegalArgumentException> { db.transaction { throw IllegalArgumentException() } }
                }
            }
            db.transaction { assertNull(repository(target).findById(1L)) }
            assertFailsWith<ConstraintViolation> {
                db.transaction { repository(target).insertAll(listOf(1L, 2L, 1L), { it }) { set(owner, "one") } }
            }
            db.transaction { assertEquals(emptyList(), repository(target).list()) }
        } finally {
            db.close()
        }
    }
}
