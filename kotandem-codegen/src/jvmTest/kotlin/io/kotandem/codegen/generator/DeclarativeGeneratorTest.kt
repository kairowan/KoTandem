package io.kotandem.codegen.generator

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: DeclarativeGeneratorTest
 * Description: 检查声明式包装类的固定调用顺序、显式导入校验、生成期拒绝规则与稳定输出。
 */
class DeclarativeGeneratorTest {
    private val goldenSource = """
        package demo.service

        import demo.dto.UserDto
        import io.kotandem.contract.authorization.RequireRole
        import io.kotandem.contract.declarative.Audit
        import io.kotandem.contract.declarative.CacheEvict
        import io.kotandem.contract.declarative.Cacheable
        import io.kotandem.contract.declarative.RateLimit
        import io.kotandem.contract.declarative.RateLimitScope
        import io.kotandem.data.annotation.Transactional
        import io.kotandem.data.transaction.Propagation

        interface Users {
            @Cacheable(name = "profile", key = "{id}", ttlSeconds = 30)
            @RateLimit(requests = 10, periodSeconds = 60, scope = RateLimitScope.USER)
            @Audit(action = "user.profile", resource = "user")
            suspend fun profile(id: String): UserDto

            @RequireRole("admin")
            @Transactional(propagation = Propagation.REQUIRES_NEW, timeoutMillis = 2_000L)
            @CacheEvict(name = "profile", key = "{id}")
            suspend fun rename(id: String, name: String): UserDto

            @Cacheable(name = "stats", key = "{since}:{limit}", ttlSeconds = 15)
            @RateLimit(requests = 3, periodSeconds = 30, scope = RateLimitScope.CUSTOM, key = "{limit}")
            suspend fun stats(since: Long?, limit: Int): Int

            @Cacheable(name = "avatar", key = "{id}", ttlSeconds = 5)
            suspend fun avatar(id: String): String?

            suspend fun ping(): String
        }
    """.trimIndent() + "\n"

    private fun render(source: String): String = renderDeclaratives(
        "demo.service",
        mapOf("Users.kt" to source),
    )

    @Test
    fun emitsTheDocumentedCallOrderAsGoldenText() {
        val text = render(goldenSource)
        assertEquals(golden, text)
        assertEquals(text, render(goldenSource))
        assertContains(text, "class DeclarativeUsers(")
        assertContains(text, "private val _cacheCodec0: CacheCodec<demo.dto.UserDto>,")
        assertContains(text, "private val _cacheCodec1: CacheCodec<Int>,")
        assertContains(text, "private val _cacheCodec2: CacheCodec<String>,")
        assertFalse("override suspend fun ping" in text)
    }

    @Test
    fun ordersAuthorizationRateLimitCacheTransactionAndAudit() {
        val text = render(goldenSource)
        val profile = text.substringAfter("override suspend fun profile").substringBefore("override suspend fun")
        val steps = listOf(
            "RateLimitScope.USER",
            "val _cacheKey",
            "_runtime.cached(",
            "_service.profile(id)",
            "_runtime.auditSuccess(\"user.profile\", \"user\")",
        )
        assertEquals(steps.map { profile.indexOf(it) }.sorted(), steps.map { profile.indexOf(it) })
        val rename = text.substringAfter("override suspend fun rename").substringBefore("override suspend fun stats")
        assertTrue(rename.indexOf("_runtime.authorize(listOf(\"admin\"), emptyList())") < rename.indexOf("_runtime.transaction("))
        assertTrue(rename.indexOf("_runtime.transaction(") < rename.indexOf("_service.rename(id, name)"))
        assertTrue(rename.indexOf("_service.rename(id, name)") < rename.indexOf("afterCommit { _runtime.evict(_evictKey) }"))
        assertContains(rename, "propagation = io.kotandem.data.transaction.Propagation.REQUIRES_NEW")
        assertContains(rename, "timeoutMillis = 2000L")
        assertContains(rename, "\n        }")
        val stats = text.substringAfter("override suspend fun stats").substringBefore("override suspend fun avatar")
        assertContains(stats, "_runtime.rateLimit(\"demo.service.Users.stats\", 3, 30, RateLimitScope.CUSTOM, limit.toString())")
        assertContains(stats, "val _cacheKey = _runtime.cacheKey(\"stats\", since?.toString(), \":\", limit.toString())")
        val avatar = text.substringAfter("override suspend fun avatar").substringBefore("override suspend fun ping")
        assertContains(avatar, "_runtime.cachedOrNull(_cacheKey, \"String\", 5, _cacheCodec2)")
    }

    @Test
    fun matchesInterfaceVisibilityAndRejectsInvalidShapes() {
        val internal = render(goldenSource.replace("interface Users", "internal interface Users"))
        assertContains(internal, "internal class DeclarativeUsers(")
        assertFalse("internal interface" in internal)

        val publicText = render(goldenSource)
        assertContains(publicText, "class DeclarativeUsers(")
        assertFalse("public class" in publicText)

        val invalid = listOf(
            goldenSource.replace("interface Users", "abstract class Users"),
            goldenSource.replace("interface Users", "sealed interface Users"),
            goldenSource.replace("interface Users", "interface Users<T>"),
            goldenSource.replace("interface Users", "interface Users : Runnable"),
            goldenSource.replace("interface Users", "private interface Users"),
            goldenSource.replace("suspend fun avatar(id: String): String?", "fun avatar(id: String): String?"),
            goldenSource.replace("suspend fun avatar(id: String): String?", "suspend fun avatar(id: String): String? = null"),
            goldenSource.replace("import io.kotandem.contract.declarative.Cacheable\n", ""),
            goldenSource.replace(
                "import io.kotandem.contract.declarative.Cacheable",
                "import demo.Cacheable",
            ),
            goldenSource.replace(
                "@Cacheable(name = \"profile\", key = \"{id}\", ttlSeconds = 30)",
                "@Cacheable(name = \"profile\", key = \"{missing}\", ttlSeconds = 30)",
            ),
            goldenSource.replace(
                "@Cacheable(name = \"profile\", key = \"{id}\", ttlSeconds = 30)",
                "@Cacheable(name = \"profile\", key = \"id\", ttlSeconds = 30)",
            ),
            goldenSource.replace("ttlSeconds = 30", "ttlSeconds = 0"),
            goldenSource.replace("ttlSeconds = 30", "ttlSeconds = -1"),
            goldenSource.replace("ttlSeconds = 30", "ttlSeconds = value()"),
            goldenSource.replace("name = \"profile\"", "name = \"Profile\""),
            goldenSource.replace("import demo.dto.UserDto\n", ""),
            goldenSource.replace(
                "@Cacheable(name = \"avatar\", key = \"{id}\", ttlSeconds = 5)",
                "@Cacheable(name = \"avatar\", key = \"{id}\", ttlSeconds = 5)\n            @Cacheable(name = \"avatar\", key = \"{id}\", ttlSeconds = 5)",
            ),
            goldenSource.replace("scope = RateLimitScope.USER", "scope = RateLimitScope.TENANT"),
            goldenSource.replace("requests = 10", "requests = 0"),
            goldenSource.replace("periodSeconds = 60", "periodSeconds = 0"),
            goldenSource.replace("scope = RateLimitScope.CUSTOM, key = \"{limit}\"", "scope = RateLimitScope.CUSTOM"),
            goldenSource.replace("scope = RateLimitScope.USER", "scope = RateLimitScope.USER, key = \"{id}\""),
            goldenSource.replace("import io.kotandem.contract.declarative.RateLimitScope\n", ""),
            goldenSource.replace("action = \"user.profile\"", "action = \"User.Profile\""),
            goldenSource.replace(", resource = \"user\"", ""),
            goldenSource.replace(
                "@CacheEvict(name = \"profile\", key = \"{id}\")",
                "@CacheEvict(name = \"profile\", key = \"{id}\", afterCommit = flag)",
            ),
            goldenSource.replace(
                "suspend fun avatar(id: String): String?",
                "suspend fun avatar(@Suppress(\"unused\") id: String): String?",
            ),
            goldenSource.replace(
                "interface Users {",
                "interface Users {\n            @Cacheable(name = \"ignored\", key = \"\", ttlSeconds = 5)\n            val ignored: String",
            ),
            goldenSource.replace("interface Users {", "@Cacheable(name = \"bad\", key = \"\", ttlSeconds = 5)\ninterface Users {"),
        )
        for (source in invalid) assertFailsWith<IllegalArgumentException> { render(source) }
        assertFailsWith<IllegalArgumentException> {
            render(
                """
                package demo.service
                import io.kotandem.contract.declarative.Cacheable
                interface Bad {
                    @Cacheable(name = "bad", key = "", ttlSeconds = 5)
                    suspend fun count(): Unit
                }
                """.trimIndent(),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            render(
                """
                package demo.service
                import io.kotandem.contract.declarative.Cacheable
                interface Users {
                    @Cacheable(name = "x", key = "", ttlSeconds = 5)
                    suspend fun load(): String
                }
                interface DeclarativeUsers
                """.trimIndent(),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            render(
                """
                package demo.service
                import demo.dto.UserDto
                import io.kotandem.contract.declarative.Cacheable
                interface Bad {
                    @Cacheable(name = "bad", key = "{id}", ttlSeconds = 5)
                    suspend fun count(id: List<String>): Int
                }
                """.trimIndent(),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            render(
                """
                package demo.service
                import io.kotandem.contract.declarative.Cacheable
                import kotlinx.coroutines.flow.Flow
                interface Bad {
                    @Cacheable(name = "bad", key = "{id}", ttlSeconds = 5)
                    suspend fun stream(id: String): Flow<String>
                }
                """.trimIndent(),
            )
        }
    }

    @Test
    fun generatesNothingWithoutDeclarativeAnnotationsAndRetiresStaleFiles() {
        assertEquals("// Generated by KoTandem declaratives.\npackage demo.service\n", render("package demo.service\n"))
        assertEquals(
            "// Generated by KoTandem declaratives.\npackage demo.service\n",
            render(
                """
                package demo.service
                import io.kotandem.contract.authorization.RequirePermission
                import io.kotandem.data.annotation.Transactional
                interface Orders {
                    @Transactional
                    suspend fun create(): String
                    @RequirePermission("orders:read")
                    suspend fun read(id: String): String
                }
                """.trimIndent(),
            ),
        )
        val directory = Files.createTempDirectory("kotandem-declaratives").toFile()
        try {
            val input = File(directory, "src").apply { mkdirs() }
            File(input, "OrderService.kt").writeText(
                """
                package demo.service
                import io.kotandem.contract.declarative.Audit
                interface Orders {
                    @Audit(action = "order.read", resource = "order")
                    suspend fun read(id: String): String
                }
                """.trimIndent(),
            )
            val output = File(directory, "out")
            generateDeclaratives(listOf("demo.service", input.path, output.path))
            val generated = File(output, "GeneratedDeclaratives.kt")
            val original = generated.readText()
            assertContains(original, "class DeclarativeOrders(")
            assertContains(original, "_runtime.auditSuccess(\"order.read\", \"order\")")
            val stale = File(output, "OldGenerated.kt").apply {
                writeText("// Generated by KoTandem declaratives.\npackage demo.service\nclass Old\n")
            }
            val handwritten = File(output, "Handwritten.kt").apply { writeText("package demo.service\nclass Handwritten\n") }
            generateDeclaratives(listOf("demo.service", input.path, output.path))
            assertEquals(original, generated.readText())
            assertFalse(stale.exists())
            assertTrue(handwritten.isFile)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun immediateEvictionAndImplicitTransactionCoverBothEvictModes() {
        val text = render(
            """
            package demo.service
            import io.kotandem.contract.declarative.CacheEvict
            import io.kotandem.contract.declarative.Cacheable
            interface Items {
                @Cacheable(name = "item", key = "{id}", ttlSeconds = 5)
                suspend fun get(id: Long): String
                @CacheEvict(name = "item", key = "{id}", afterCommit = false)
                suspend fun delete(id: Long): Unit
                @CacheEvict(name = "item", key = "{id}")
                suspend fun restore(id: Long): Unit
            }
            """.trimIndent(),
        )
        assertContains(text, "val _cacheKey = _runtime.cacheKey(\"item\", id.toString())")
        val delete = text.substringAfter("override suspend fun delete").substringBefore("override suspend fun restore")
        assertContains(delete, "val _evictKey = _runtime.cacheKey(\"item\", id.toString())")
        assertContains(delete, "val _result = _service.delete(id)")
        assertContains(delete, "_runtime.evict(_evictKey)")
        assertFalse("_runtime.transaction" in delete)
        val restore = text.substringAfter("override suspend fun restore")
        assertContains(restore, "return _runtime.transaction {")
        assertContains(restore, "afterCommit { _runtime.evict(_evictKey) }")
        assertContains(restore, "val _result = _service.restore(id)")
    }

    @Test
    fun authorizationPrecedesRateLimitAndCacheForFullyAnnotatedMethods() {
        val text = render(
            """
            package demo.service
            import io.kotandem.contract.authorization.RequireRole
            import io.kotandem.contract.declarative.Audit
            import io.kotandem.contract.declarative.Cacheable
            import io.kotandem.contract.declarative.RateLimit
            import io.kotandem.contract.declarative.RateLimitScope
            interface Secret {
                @RequireRole("admin")
                @RateLimit(requests = 2, periodSeconds = 60)
                @Cacheable(name = "secret", key = "{id}", ttlSeconds = 5)
                @Audit(action = "secret.read", resource = "secret")
                suspend fun read(id: String): String
            }
            """.trimIndent(),
        )
        val body = text.substringAfter("override suspend fun read")
        val steps = listOf(
            "_runtime.authorize(listOf(\"admin\"), emptyList())",
            "_runtime.rateLimit(\"demo.service.Secret.read\", 2, 60, RateLimitScope.USER)",
            "val _cacheKey = _runtime.cacheKey(\"secret\", id)",
            "return _runtime.cached(",
            "_service.read(id)",
            "_runtime.auditSuccess(\"secret.read\", \"secret\")",
        )
        assertEquals(steps.map { body.indexOf(it) }.sorted(), steps.map { body.indexOf(it) })
    }

    private val golden = """
        // Generated by KoTandem declaratives.
        package demo.service

        import io.kotandem.cache.codec.CacheCodec
        import io.kotandem.contract.declarative.RateLimitScope
        import io.kotandem.declarative.runtime.DeclarativeRuntime
        import kotlin.coroutines.cancellation.CancellationException

        /**
         * Project Name: KoTandem
         * Class Name: DeclarativeUsers
         * Description: 按授权、限流、缓存、事务、提交后失效与审计的固定顺序包装 Users，未标注方法直接委托。
         */
        class DeclarativeUsers(
            private val _runtime: DeclarativeRuntime,
            private val _service: Users,
            private val _cacheCodec0: CacheCodec<demo.dto.UserDto>,
            private val _cacheCodec1: CacheCodec<Int>,
            private val _cacheCodec2: CacheCodec<String>,
        ) : Users by _service {
            override suspend fun profile(id: String): demo.dto.UserDto {
                _runtime.rateLimit("demo.service.Users.profile", 10, 60, RateLimitScope.USER)
                val _cacheKey = _runtime.cacheKey("profile", id)
                return _runtime.cached(_cacheKey, "demo.dto.UserDto", 30, _cacheCodec0) {
                    val _result = try {
                        _service.profile(id)
                    } catch (_cancel: CancellationException) {
                        throw _cancel
                    } catch (_error: Throwable) {
                        try {
                            _runtime.auditFailure("user.profile", "user")
                        } catch (_auditError: Throwable) {
                            _error.addSuppressed(_auditError)
                        }
                        throw _error
                    }
                    _runtime.auditSuccess("user.profile", "user")
                    _result
                }
            }

            override suspend fun rename(id: String, name: String): demo.dto.UserDto {
                _runtime.authorize(listOf("admin"), emptyList())
                val _evictKey = _runtime.cacheKey("profile", id)
                return _runtime.transaction(propagation = io.kotandem.data.transaction.Propagation.REQUIRES_NEW, timeoutMillis = 2000L) {
                    val _result = _service.rename(id, name)
                    afterCommit { _runtime.evict(_evictKey) }
                    _result
                }
            }

            override suspend fun stats(since: Long?, limit: Int): Int {
                _runtime.rateLimit("demo.service.Users.stats", 3, 30, RateLimitScope.CUSTOM, limit.toString())
                val _cacheKey = _runtime.cacheKey("stats", since?.toString(), ":", limit.toString())
                return _runtime.cached(_cacheKey, "Int", 15, _cacheCodec1) {
                    _service.stats(since, limit)
                }
            }

            override suspend fun avatar(id: String): String? {
                val _cacheKey = _runtime.cacheKey("avatar", id)
                return _runtime.cachedOrNull(_cacheKey, "String", 5, _cacheCodec2) {
                    _service.avatar(id)
                }
            }
        }
    """.trimIndent() + "\n"
}
