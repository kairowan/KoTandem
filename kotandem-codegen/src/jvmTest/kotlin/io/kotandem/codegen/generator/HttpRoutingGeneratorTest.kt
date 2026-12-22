package io.kotandem.codegen.generator

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Project Name: KoTandem
 * Class Name: HttpRoutingGeneratorTest
 * Description: 验证 HTTP 分组、无分组、嵌套路径、参数绑定与响应格式注解的生成和拒绝规则。
 */
class HttpRoutingGeneratorTest {
    private val api = "demo.contract.api.Catalog"
    private val imports = """
        import io.kotandem.contract.codec.RpcMethod
        import io.kotandem.contract.codec.ReadOnly
        import io.kotandem.contract.authorization.RequireRole
        import io.kotandem.contract.authorization.RequirePermission
        import io.kotandem.contract.route.Group
        import io.kotandem.contract.route.RpcGroup
        import io.kotandem.contract.route.Get
        import io.kotandem.contract.route.Post
        import io.kotandem.contract.route.Put
        import io.kotandem.contract.route.Path
        import io.kotandem.contract.route.Query
        import io.kotandem.contract.route.Body
        import io.kotandem.contract.response.StandardResponse
        import io.kotandem.contract.response.RawResponse
        import io.kotandem.contract.response.ResponseFormat
        import demo.codec.CustomCodec
    """.trimIndent()

    private fun source(methods: String, annotations: String = ""): String =
        "package demo.contract.api\n$imports\n\n$annotations\ninterface Catalog {\n$methods\n}\n"

    private fun generated(methods: String, annotations: String = ""): Map<String, String> =
        parseApi(api, source(methods, annotations)).generate("demo.proxy", "demo.binding")

    @Test
    fun groupPathsBecomeHttpRoutesAndKeepIndependentStableNames() {
        val model = parseApi(
            api,
            source(
                """
                @Get("/{id}")
                @ReadOnly
                suspend fun findItem(@Path id: String, @Query("q") search: String?): String

                @Post
                suspend fun create(@Body payload: String): String
                """.trimIndent(),
                "@Group(\"/user\")",
            ),
        )
        val find = model.methods.single { it.name == "findItem" }
        assertEquals("catalog.find_item", find.route)
        assertEquals("GET", find.http?.verb)
        assertEquals("/user/{id}", find.http?.path)
        assertEquals(BindingKind.PATH, find.params[0].binding)
        assertEquals(BindingKind.QUERY, find.params[1].binding)
        assertEquals("q", find.params[1].externalName)
        val create = model.methods.single { it.name == "create" }
        assertEquals("/user", create.http?.path)
        assertEquals(BindingKind.BODY, create.params.single().binding)

        val files = model.generate("demo.proxy", "demo.binding")
        val procedures = files.getValue("contract/demo/contract/api/CatalogProcedures.kt")
        assertContains(
            procedures,
            "procedure(\"catalog.find_item\", RpcMethodPolicy(readOnly = true), " +
                "httpRoute(HttpMethod.GET, \"/user/{id}\", " +
                "RouteParameter(\"id\", ParameterLocation.PATH, \"id\"), " +
                "RouteParameter(\"search\", ParameterLocation.QUERY, \"q\")))",
        )
        assertContains(
            procedures,
            "httpRoute(HttpMethod.POST, \"/user\", RouteParameter(\"payload\", ParameterLocation.BODY, \"payload\"))",
        )
        assertContains(
            files.getValue("client/demo/proxy/RemoteCatalog.kt"),
            "this.rpc.call(_findItemMethod, FindItem(id, search))",
        )
        assertContains(files.getValue("server/demo/binding/CatalogBindings.kt"), "bind(findItemMethod) { actor, input ->")
    }

    @Test
    fun ungroupedHttpAndRpcGroupComposeTheirDeclaredNames() {
        val plain = parseApi(
            api,
            source(
                """
                @Get("/ping")
                suspend fun ping(): String

                @Put("/version")
                suspend fun version(@Query version: Int): String
                """.trimIndent(),
            ),
        )
        assertEquals("/ping", plain.methods.single { it.name == "ping" }.http?.path)
        assertEquals("catalog.ping", plain.methods.single { it.name == "ping" }.route)
        assertEquals("PUT", plain.methods.single { it.name == "version" }.http?.verb)

        val grouped = parseApi(
            api,
            source(
                """
                @RpcMethod("get")
                suspend fun get(id: String): String
                """.trimIndent(),
                "@RpcGroup(\"user\")",
            ),
        )
        assertEquals("user.get", grouped.methods.single().route)
        assertNull(grouped.methods.single().http)

        val single = parseApi(
            api,
            source(
                """
                @RpcMethod("ping")
                suspend fun ping(): String
                """.trimIndent(),
            ),
        )
        assertEquals("ping", single.methods.single().route)
    }

    @Test
    fun httpDeclarationsRejectMissingOrMismatchedBindings() {
        assertFailsWith<IllegalArgumentException> {
            parseApi(api, source("@Get(\"/items/{id}\") suspend fun find(@Query id: String): String"))
        }
        assertFailsWith<IllegalArgumentException> {
            parseApi(api, source("@Get(\"/items\") suspend fun find(id: String): String"))
        }
        assertFailsWith<IllegalArgumentException> {
            parseApi(api, source("@Get(\"/items/{id}\") suspend fun find(@Path other: String): String"))
        }
        assertFailsWith<IllegalArgumentException> {
            parseApi(
                api,
                source(
                    """
                    @Get("/one")
                    suspend fun one(): String

                    @RpcMethod("two")
                    suspend fun two(): String
                    """.trimIndent(),
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            parseApi(
                api,
                source(
                    """
                    @Get("/same")
                    suspend fun one(): String

                    @Get("/same")
                    suspend fun two(): String
                    """.trimIndent(),
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            parseApi(api, source("@Get(\"/bad path\") suspend fun one(): String"))
        }
        assertFailsWith<IllegalArgumentException> {
            parseApi(api, source("@Group(\"relative\") @Get(\"/one\") suspend fun one(): String"))
        }
    }

    @Test
    fun responseFormatFollowsMethodThenInterfaceAndCanBeCustom() {
        val files = generated(
            """
            @Get("/standard")
            suspend fun standard(): String

            @RawResponse
            @Get("/raw")
            suspend fun raw(): String

            @ResponseFormat(CustomCodec::class)
            @Get("/custom")
            suspend fun custom(): String
            """.trimIndent(),
            "@StandardResponse",
        )
        val procedures = files.getValue("contract/demo/contract/api/CatalogProcedures.kt")
        assertContains(
            procedures,
            "procedure(\"catalog.standard\", RpcMethodPolicy(responseCodec = io.kotandem.contract.response.StandardResponseCodec), " +
                "httpRoute(HttpMethod.GET, \"/standard\"))",
        )
        assertContains(
            procedures,
            "procedure(\"catalog.raw\", RpcMethodPolicy(responseCodec = io.kotandem.contract.response.RawResponseCodec), " +
                "httpRoute(HttpMethod.GET, \"/raw\"))",
        )
        assertContains(
            procedures,
            "procedure(\"catalog.custom\", RpcMethodPolicy(responseCodec = demo.codec.CustomCodec), " +
                "httpRoute(HttpMethod.GET, \"/custom\"))",
        )
    }

    @Test
    fun responseFormatRequiresAnExplicitCodecImport() {
        val failure = assertFailsWith<IllegalArgumentException> {
            parseApi(
                api,
                source(
                    """
                    @ResponseFormat(Other::class)
                    @Get("/other")
                    suspend fun other(): String
                    """.trimIndent(),
                ),
            )
        }
        assertContains(failure.message.orEmpty(), "import")
    }

    @Test
    fun interfaceRolesAndPermissionsBecomeSeparateInheritedGroups() {
        val files = generated(
            """
            @Get("/secure")
            suspend fun secure(): String

            @RequireRole("operator")
            @Get("/operator")
            suspend fun operator(): String
            """.trimIndent(),
            "@Group(\"/admin\")\n@RequireRole(\"admin\")\n@RequirePermission(\"reports:read\")",
        )
        val procedures = files.getValue("contract/demo/contract/api/CatalogProcedures.kt")
        assertContains(
            procedures,
            "procedure(\"catalog.secure\", RpcMethodPolicy(roleGroups = listOf(setOf(\"admin\")), " +
                "permissionGroups = listOf(setOf(\"reports:read\"))), " +
                "httpRoute(HttpMethod.GET, \"/admin/secure\"))",
        )
        assertContains(procedures, "roles = setOf(\"operator\")")
    }
}
