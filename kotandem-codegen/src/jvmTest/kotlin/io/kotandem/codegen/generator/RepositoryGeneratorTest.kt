package io.kotandem.codegen.generator

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * Project Name: KoTandem
 * Class Name: RepositoryGeneratorTest
 * Description: 检查实体投影与方法派生，拒绝不明确的主键、越权写入和错误签名。
 */
class RepositoryGeneratorTest {
    private val entity = """
        package demo.persistence
        import io.kotandem.data.annotation.ColumnName
        import io.kotandem.data.annotation.Entity
        import io.kotandem.data.annotation.Id
        import io.kotandem.data.annotation.Writable

        @Entity(schema = "demo", table = "members")
        class Member(
            @Id val memberId: Long,
            @Writable val isActive: Boolean,
            @ColumnName("profile_image") val avatar: String?,
            val score: Int?,
        )
    """.trimIndent()
    private val api = """
        package demo.persistence
        import io.kotandem.data.annotation.Repository

        @Repository(Member::class)
        interface Members {
            suspend fun findById(memberId: Long): Member?
            suspend fun insert(memberId: Long, isActive: Boolean): Member
            suspend fun updateById(memberId: Long, isActive: Boolean): Member?
            suspend fun findByAvatar(avatar: String?, limit: Int, offset: Long): List<Member>
            suspend fun deleteById(memberId: Long): Member?
        }
    """.trimIndent()

    @Test
    fun generatesOnlyDeclaredMethodsAndExplicitWrites() {
        val sources = mapOf("Members.kt" to api, "Member.kt" to entity)
        val result = renderRepositories("demo.persistence", sources)
        assertEquals(result, renderRepositories("demo.persistence", sources.toList().reversed().toMap()))
        for (name in listOf("MemberTable", "GeneratedMembers")) {
            assertContains(result, " * Project Name: KoTandem\n * Class Name: $name\n * Description: ")
        }
        assertContains(result, """TableSchema("demo.members", "member_id", listOf(""")
        assertContains(result, """ColumnSchema("profile_image", ScalarType.STRING, true, false)""")
        assertContains(result, """ColumnSchema("is_active", ScalarType.BOOLEAN, false, true)""")
        assertContains(result, """SqlTable("demo.members", memberId, listOf(memberId, isActive, avatar, score), setOf(isActive))""")
        assertContains(result, """memberId = long("member_id")""")
        assertContains(result, """isActive = boolean("is_active")""")
        assertContains(result, """avatar = textOrNull("profile_image")""")
        assertContains(result, """score = intOrNull("score")""")
        assertContains(result, ".insert(memberId)")
        assertContains(result, "set(MemberTable.isActive, isActive)")
        assertContains(result, ".deleteById(memberId)")
        assertContains(result, ".list(limit, offset) { eq(MemberTable.avatar, avatar) }")
        assertFalse(renderRepositories("demo.persistence", mapOf("Member.kt" to entity)).contains("GeneratedMembers"))
    }

    @Test
    fun generatesPageAndBatchOnlyForDeclaredWritableColumns() {
        val paged = api.replace("import io.kotandem.data.annotation.Repository",
            "import io.kotandem.data.annotation.Repository\nimport io.kotandem.data.repository.Page")
            .replace("List<Member>", "Page<Member>")
            .replace("suspend fun insert(", "suspend fun insertAll(rows: List<Member>): Int\n    suspend fun insert(")
        fun render(source: String) = renderRepositories("demo.persistence", mapOf("Member.kt" to entity, "Members.kt" to source))
        val result = render(paged)
        assertContains(result, ".page(limit, offset) { eq(MemberTable.avatar, avatar) }")
        assertContains(result, ".insertAll(rows, { it.memberId })")
        assertContains(result, "set(MemberTable.isActive, row.isActive)")
        assertFalse(result.contains("row.avatar"))
        assertFalse(result.contains("row.score"))
        assertFailsWith<IllegalArgumentException> { render(paged.replace("rows: List<Member>", "rows: List<String>")) }
        assertFailsWith<IllegalArgumentException> { render(paged.replace("io.kotandem.data.repository.Page", "other.Page")) }
    }

    @Test
    fun enforcesManagedFieldsAndExpectedVersion() {
        val versioned = entity.replace("import io.kotandem.data.annotation.Id", """
            import io.kotandem.data.annotation.Id
            import io.kotandem.data.annotation.Version
            import io.kotandem.data.annotation.SoftDelete
            import io.kotandem.data.annotation.CreatedAt
            import io.kotandem.data.annotation.UpdatedAt
        """.trimIndent()).replace("val score: Int?", """
            @Version val revision: Long,
            @SoftDelete val removed: Boolean,
            @CreatedAt val created: Long,
            @UpdatedAt val updated: Long
        """.trimIndent())
        val operations = api.replace("updateById(memberId: Long,", "updateById(memberId: Long, revision: Long,")
            .replace("deleteById(memberId: Long)", "deleteById(memberId: Long, revision: Long)")
        fun render(model: String, methods: String) = renderRepositories("demo.persistence",
            mapOf("Member.kt" to model, "Members.kt" to methods))
        val result = render(versioned, operations)
        assertContains(result, "ManagedColumns(version = revision, deleted = removed, createdAt = created, updatedAt = updated)")
        assertContains(result, ".updateById(memberId, revision)")
        assertContains(result, ".deleteById(memberId, revision)")
        assertContains(result, "MemberTable.mapping.findById(_context, memberId)")
        for (invalid in listOf(versioned.replace("@Version", "@Writable @Version"),
            versioned.replace("@UpdatedAt", "@Version"), versioned.replace("revision: Long", "revision: Long?"),
            versioned.replace("removed: Boolean", "removed: Int"), versioned.replace("@CreatedAt", "@CreatedAt @UpdatedAt"))) {
            assertFailsWith<IllegalArgumentException> { render(invalid, operations) }
        }
        assertFailsWith<IllegalArgumentException> { render(versioned, api) }
        val batch = operations.replace("suspend fun insert(", "suspend fun updateAll(rows: List<Member>): Int\n    suspend fun insert(")
        assertFailsWith<IllegalArgumentException> { render(versioned, batch) }
        val ordinary = render(entity, batch.replace(", revision: Long", ""))
        assertContains(ordinary, "updateAll(rows, { it.memberId })")
        assertContains(ordinary, "set(MemberTable.isActive, row.isActive)")
    }

    @Test
    fun rejectsAmbiguousAndUnsafeMappings() {
        for (bad in listOf(entity.replace("@Id ", ""), entity.replace("@Id", "@Id @Writable"),
            entity.replace("memberId: Long", "memberId: Long?"), entity.replace("val score", "@Id val score"),
            entity.replace("profile_image", "member_id"), entity.replace("members", "members;"),
            entity.replace("class Member(", "class Member private constructor("),
            entity.replace("val avatar", "var avatar"), entity.replace("data.annotation.Id", "other.Id"))) {
            assertFailsWith<IllegalArgumentException> { renderRepositories("demo.persistence", mapOf("Member.kt" to bad)) }
        }
    }

    @Test
    fun rejectsInvalidOperationsBeforeCompilation() {
        for (bad in listOf(api.replace("Member::", "Unknown::"), api.replace("isActive: Boolean", "avatar: String?"),
            api.replace("isActive: Boolean", "isActive: Int"), api.replace("findByAvatar", "findByUnknown"),
            api.replace("offset: Long", "offset: Int"), api.replace("deleteById", "findById"),
            api.replace("Member?", "Member"), api.replace("suspend fun", "fun"))) {
            assertFailsWith<IllegalArgumentException> {
                renderRepositories("demo.persistence", mapOf("Member.kt" to entity, "Members.kt" to bad))
            }
        }
    }

    @Test
    fun dataSourceAnnotationSelectsReadAndWriteRoutes() {
        val sourced = api
            .replace(
                "import io.kotandem.data.annotation.Repository",
                "import io.kotandem.data.annotation.Repository\nimport io.kotandem.data.annotation.DataSource",
            )
            .replace("@Repository(Member::class)", "@Repository(Member::class)\n@DataSource(\"primary\")")
            .replace("suspend fun findByAvatar", "@DataSource(\"reports\")\n    suspend fun findByAvatar")
        val result = renderRepositories("demo.persistence", mapOf("Member.kt" to entity, "Members.kt" to sourced))
        assertContains(result, "internal class GeneratedMembers(private val _sources: DataSourceRegistry) : Members")
        assertContains(result, "MemberTable.mapping.findById(_sources.forRead(\"primary\"), memberId)")
        assertContains(result, "_sources.forWrite(\"primary\").withSession {")
        assertContains(result, "_sources.forRead(\"reports\").withSession {")
        assertFalse(result.contains("_context"))
        val partial = api
            .replace(
                "import io.kotandem.data.annotation.Repository",
                "import io.kotandem.data.annotation.Repository\nimport io.kotandem.data.annotation.DataSource",
            )
            .replace("suspend fun findByAvatar", "@DataSource(\"reports\")\n    suspend fun findByAvatar")
        assertFailsWith<IllegalArgumentException> {
            renderRepositories("demo.persistence", mapOf("Member.kt" to entity, "Members.kt" to partial))
        }
    }
}
