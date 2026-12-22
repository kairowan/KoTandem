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
 * Class Name: GeneratorTest
 * Description: 以独立契约验证生成结果可复现、角色隔离、非法签名拒绝及增量清理。
 */
class GeneratorTest {
    private val name = "demo.contract.api.Catalog"
    private val search = """@RpcMethod("v1.items.search") suspend fun search(filter: List<Item?>): Item?"""
    private val ping = """@RpcMethod("v1.items.ping") suspend fun ping(): String"""

    private fun source(methods: String) = """
        package demo.contract.api
        import io.kotandem.contract.codec.RpcMethod
        import io.kotandem.contract.codec.Anonymous
        import io.kotandem.contract.codec.Idempotent
        import io.kotandem.contract.codec.ReadOnly
        import io.kotandem.contract.authorization.RequireRole
        import io.kotandem.contract.authorization.RequirePermission
        import demo.contract.dto.Item
        import kotlinx.coroutines.flow.Flow

        interface Catalog {
            // @RpcMethod("v1.ignore.comment") suspend fun ignored(): String
            $methods
        }
    """.trimIndent()

    private fun render(methods: String) = parseApi(name, source(methods)).generate("demo.proxy", "demo.binding")

    @Test
    fun stableOutputIncludesTypedRequestsAndSeparateAdapters() {
        val files = render("$search\n$ping")
        assertEquals(files, render("$ping\n$search"))
        val request = files.getValue("contract/demo/contract/request/Search.kt")
        assertContains(request, " * Project Name: KoTandem\n * Class Name: Search\n * Description: ")
        assertContains(request, "val filter: List<demo.contract.dto.Item?>")
        val proxy = files.getValue("client/demo/proxy/RemoteCatalog.kt")
        assertContains(proxy, " * Project Name: KoTandem\n * Class Name: RemoteCatalog\n * Description: ")
        assertContains(proxy, "override suspend fun ping(): String")
        assertFalse("Principal" in proxy)
        val server = files.getValue("server/demo/binding/CatalogBindings.kt")
        assertContains(server, "service(actor).search(input.filter)")
        assertContains(server, "service(actor).ping()")
        assertTrue(files.filterKeys { it.startsWith("contract/") }.values.none { "io.kotandem.rpc" in it })
        assertTrue(files.values.none { "v1.ignore.comment" in it })
    }

    @Test
    fun generatesOnlyAuthenticatedColdStreams() {
        val stream = """@RpcMethod("v1.items.watch") fun watch(id: String): Flow<Item>"""
        val files = render(stream)
        assertContains(files.getValue("client/demo/proxy/RemoteCatalog.kt"), "this.rpc.observe(_watchMethod")
        assertContains(files.getValue("server/demo/binding/CatalogBindings.kt"), "this.bindStream(watchMethod, watch)")
        assertFailsWith<IllegalArgumentException> { render("$stream\n$ping") }
        assertFailsWith<IllegalArgumentException> {
            parseApi(name, source("@Anonymous\n$stream")).generate("demo.proxy", "demo.binding")
        }
    }

    @Test
    fun recordsApiLifecycleMetadataAndRejectsInvalidDeclarations() {
        fun lifecycle(methods: String) = source(methods)
            .replace(
                "import io.kotandem.contract.codec.RpcMethod",
                "import io.kotandem.contract.codec.RpcMethod\n" +
                    "import io.kotandem.contract.route.ApiVersion\n" +
                    "import io.kotandem.contract.route.DeprecatedApi",
            )
            .replace("interface Catalog {", "@ApiVersion(\"v1\")\ninterface Catalog {")

        val api = parseApi(name, lifecycle("@DeprecatedApi(since = \"1.2.0\", replacement = \"ping\")\n$search"))
        val method = api.methods.single()
        assertEquals("v1", method.apiVersion)
        assertEquals("1.2.0", method.deprecatedSince)
        assertEquals("ping", method.deprecatedReplacement)
        assertContains(method.policySource(), "apiVersion = \"v1\"")
        assertContains(method.policySource(), "deprecatedSince = \"1.2.0\"")
        assertContains(method.policySource(), "deprecatedReplacement = \"ping\"")
        assertFailsWith<IllegalArgumentException> {
            parseApi(name, source("@DeprecatedApi(since = \"1.2.0\")\n$ping"))
        }
        assertFailsWith<IllegalArgumentException> {
            parseApi(name, lifecycle("@DeprecatedApi(since = \"1.2.0\", replacement = \"bad name\")\n$ping"))
        }
        assertFailsWith<IllegalArgumentException> {
            parseApi(name, lifecycle("@ApiVersion(\"bad version\")\n$ping").replace("@ApiVersion(\"v1\")\n", ""))
        }
    }

    @Test
    fun rejectsInvalidDeclarationsBeforeGeneratingSources() {
        for ((methods, reason) in listOf(
            "$ping\n${ping.replace("ping()", "check()")}" to "duplicate route",
            "$ping\n${ping.replace("items.ping", "items.other")}" to "overloaded",
            ping.replace("suspend ", "") to "suspend",
            ping.replace("v1.items.ping", "../ping") to "literal dotted route",
            "suspend fun ping(): String" to "@RpcMethod",
            ping.replace("()", "(id: Int = 42)") to "unsupported parameter",
            ping.replace("String", "Flow<Item>") to "Streaming RPC",
            ping.replace("String", "List<*>") to "type projection",
            ping.replace("String", "Missing") to "explicit import",
        )) {
            val failure = assertFailsWith<IllegalArgumentException> { render(methods) }
            assertContains(failure.message.orEmpty(), reason)
        }
    }

    @Test
    fun addingMethodsCannotSilentlyExpandAnonymousAccess() {
        val single = parseApi(name, source("@Anonymous\n$ping"))
        val routes = setOf("v1.items.ping")
        val publicSource = single.generate("demo.proxy", "demo.binding", routes)
            .getValue("server/demo/binding/CatalogBindings.kt")
        assertContains(publicSource, "bindPublic(pingMethod)")
        assertFalse("Principal" in publicSource)
        assertFailsWith<IllegalArgumentException> {
            parseApi(name, source("@Anonymous\n$ping\n@Anonymous\n$search"))
                .generate("demo.proxy", "demo.binding", routes)
        }
        assertFailsWith<IllegalArgumentException> {
            parseApi(name, source("@Anonymous\n$ping\n$search"))
                .generate("demo.proxy", "demo.binding", routes)
        }
    }

    @Test
    fun generatesSharedRetryAndAuthorizationMetadata() {
        val method = """
            @RpcMethod("v1.items.secure")
            @ReadOnly
            @Idempotent
            @RequireRole("admin", "operator")
            @RequirePermission("items:read")
            suspend fun secure(): String
        """.trimIndent()
        val procedures = render(method).getValue("contract/demo/contract/api/CatalogProcedures.kt")
        assertContains(procedures, "RpcMethodPolicy(readOnly = true, idempotent = true")
        assertContains(procedures, "roles = setOf(\"admin\", \"operator\")")
        assertContains(procedures, "permissions = setOf(\"items:read\")")
        assertFailsWith<IllegalArgumentException> {
            render("@Anonymous\n@ReadOnly\n$method")
        }
    }

    @Test
    fun removedMethodsRetireOnlyOwnedOutputs() {
        val root = Files.createTempDirectory("kotandem-test").toFile()
        try {
            val input = File(root, "Catalog.kt")
            val output = File(root, "generated")
            val args = arrayOf(input.path, name, "demo.proxy", "demo.binding", output.path)
            input.writeText(source("$search\n$ping"))
            main(args)
            val stale = output.resolve("contract/demo/contract/request/Search.kt")
            val unrelated = output.resolve("Other.kt").apply { writeText("// external") }
            assertTrue(stale.exists())
            input.writeText(source("$ping\n$ping"))
            assertFailsWith<IllegalArgumentException> { main(args) }
            assertTrue(stale.exists())
            input.writeText(source(ping))
            main(args)
            assertFalse(stale.exists())
            assertEquals("// external", unrelated.readText())
        } finally {
            root.deleteRecursively()
        }
    }
}
